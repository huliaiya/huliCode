package com.hulicode.core.net

import android.content.Context
import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.Route
import java.io.IOException
import java.net.Authenticator.RequestorType
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.URLEncoder

/**
 * 全局 HTTP 代理接入点（无状态单例，每次经 [applyGlobal] 注入的 configSource 读取最新配置，改设置即对新连接生效）。
 *
 * 接入方式：
 * - [applyGlobal] 在 Application.attachBaseContext（任何 Hilt 注入之前）调用：把动态
 *   [selector] 设为 JVM 全局默认。OkHttpClient 构建时捕获该引用、HttpURLConnection 每次
 *   打开连接都查全局 selector，二者都实时调用 select() 读最新配置，无需重建客户端。
 * - OkHttp 的代理认证走 [okHttpAuthenticator]（须在构建 OkHttpClient 时显式挂载，OkHttp
 *   默认不响应 407 质询）；HttpURLConnection 的认证走全局 java.net.Authenticator
 *   （[applyGlobal] 一并设置）。
 * - 容器内命令（curl/git/npm/pip 等）经 [proxyEnv] 注入 HTTP_PROXY/HTTPS_PROXY/ALL_PROXY
 *   环境变量，由 LinuxContainerEngine 叠加进容器进程环境。
 */
object AppProxy {

    @Volatile
    private var appContext: Context? = null

    /** 代理配置读取函数（settings 层的同步读取，由 [applyGlobal] 注入）：core 不直接依赖具体存储实现。 */
    @Volatile
    private var configSource: ((Context) -> ProxyConfig)? = null

    /** 提供商级代理注册表（DI 注入后注册）：按目标 host 分派 provider 专属代理。 */
    @Volatile
    private var providerRegistry: ProviderProxyLookup? = null

    /** 在 Application.attachBaseContext 中调用（早于 OkHttpClient 首次构建）。
     *  [configSource] 必须是不依赖 Hilt 注入的同步读取：该阶段尚无任何注入可用。 */
    fun applyGlobal(context: Context, configSource: (Context) -> ProxyConfig) {
        // attachBaseContext 阶段 getApplicationContext() 可能为 null（Application 尚未完全
        // 绑定），此时直接用传入的 base（Application 本身就是合法 Context）——否则后续
        // config() 读不到代理设置，所有请求静默直连（表现为容器内代理生效而 App 侧不生效）。
        appContext = context.applicationContext ?: context
        this.configSource = configSource
        ProxySelector.setDefault(selector)
        java.net.Authenticator.setDefault(httpUrlConnectionAuthenticator)
    }

    /** 由 DI 层在启动装配后注册（AIEditorApp.onCreate），此后 selector 按 host 分派 provider 代理。 */
    fun registerProviderProxyRegistry(registry: ProviderProxyLookup) {
        providerRegistry = registry
    }

    private fun readConfig(context: Context): ProxyConfig = configSource?.invoke(context) ?: ProxyConfig()

    private fun config(): ProxyConfig = appContext?.let { readConfig(it) } ?: ProxyConfig()

    /**
     * Git 一键授权重试是否允许绕代理直连（设置「网络代理」页开关，默认开）。
     * 关时 GitOAuth 只走代理路由，不向官方/代换域名暴露真实 IP。
     */
    fun gitOAuthDirectFallbackAllowed(): Boolean = config().gitOAuthDirectFallback

    /** 某次 select 选中的代理（provider 级优先于全局）与对应凭据。 */
    private data class SelectedProxy(
        val type: ProxyType, val host: String, val port: Int,
        val username: String, val password: String
    )

    private fun proxyOf(sel: SelectedProxy): Proxy {
        val type = when (sel.type) {
            ProxyType.HTTP -> Proxy.Type.HTTP
            ProxyType.SOCKS5 -> Proxy.Type.SOCKS
        }
        return Proxy(type, InetSocketAddress(sel.host, sel.port))
    }

    /**
     * 动态 ProxySelector：每次 select() 读最新配置。
     * 按目标 host 分派：命中 provider 级代理则用 provider 配置，否则用全局配置；
     * 未启用 / 配置不完整 / 命中 NO_PROXY 时返回直连。
     */
    val selector: ProxySelector = object : ProxySelector() {
        override fun select(uri: URI): List<Proxy> {
            val host = uri.host ?: return listOf(Proxy.NO_PROXY)
            // 提供商级代理优先于全局 NO_PROXY：专属代理是针对该 host 的显式配置。
            providerRegistry?.findByUrl(host, uri.path)?.takeIf { it.valid }?.let { e ->
                val proxy = proxyOf(SelectedProxy(e.type, e.host, e.port, e.username, e.password))
                // 专属代理路由失败时按全局回退开关改直连：OkHttp 会依次尝试
                // selector 返回的路由，握手失败（如节点对域名报
                // TLSV1_ALERT_UNRECOGNIZED_NAME）后自动落到直连，不绕证书校验。
                return if (config().directFallback) listOf(proxy, Proxy.NO_PROXY) else listOf(proxy)
            }
            // 本机/局域网地址恒直连（provider 专属代理是显式配置，仍优先）：
            // 手机添加的局域网 MCP / 自建服务只有手机能到达，送去全局代理
            // 必然连不通；用户自定义 NO_PROXY 漏写私有段也不能改变这一点。
            // 远程 SSH 模式下同理——连接由手机本地发起，不经远程服务器。
            if (isPrivateOrLoopbackHost(host)) return listOf(Proxy.NO_PROXY)
            val cfg = config()
            if (!cfg.enabled || !cfg.valid) return listOf(Proxy.NO_PROXY)
            if (isNoProxy(host, uri.port, cfg.noProxy)) return listOf(Proxy.NO_PROXY)
            val proxy = proxyOf(SelectedProxy(cfg.type, cfg.host, cfg.port, cfg.username, cfg.password))
            // 代理优先、直连兜底：代理节点连不上目标或对域名握手失败
            // （TLSV1_ALERT_UNRECOGNIZED_NAME 等）时 OkHttp 自动换直连路由重试，
            // 证书校验不放松；关掉回退开关则只走代理（隐私口径）。
            return if (cfg.directFallback) listOf(proxy, Proxy.NO_PROXY) else listOf(proxy)
        }

        override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
    }

    // route 实际使用的代理是否就是配置的那台：凭据只能发给配置指定的代理，
    // 407 来自其它代理（系统代理、重定向后换路、provider 代理无用户名时误落全局）一律不答。
    private fun routeMatchesProxy(route: Route?, type: ProxyType, host: String, port: Int): Boolean {
        val proxy = route?.proxy ?: return false
        val expectedType = when (type) {
            ProxyType.HTTP -> Proxy.Type.HTTP
            ProxyType.SOCKS5 -> Proxy.Type.SOCKS
        }
        if (proxy.type() != expectedType) return false
        val address = proxy.address() as? InetSocketAddress ?: return false
        val routeHost = address.hostString ?: address.address?.hostAddress ?: return false
        return routeHost.equals(host, ignoreCase = true) && address.port == port
    }

    /** 供 OkHttpClient 构建时挂载：代理返回 407 时应答 Basic 认证，按目标 host 分派凭据（provider 优先）。 */
    val okHttpAuthenticator: Authenticator = object : Authenticator {
        override fun authenticate(route: Route?, response: okhttp3.Response): okhttp3.Request? {
            if (response.code != 407) return null
            // 已重试过一次仍 407：不再带凭据重试，避免无限认证循环
            if (response.priorResponse != null) return null
            // 请求里已带 Proxy-Authorization 仍被拒：不再重复发送同一凭据
            if (response.request.header("Proxy-Authorization") != null) return null
            val url = response.request.url
            // provider 专属代理命中时只用它的凭据：它没配用户名就说明该代理不需要认证，
            // 绝不能回退把全局代理密码发给 provider 代理（两台可能是不同运营方）。
            providerRegistry?.findByUrl(url.host, url.encodedPath)?.takeIf { it.valid }?.let { e ->
                if (e.username.isBlank()) return null
                if (!routeMatchesProxy(route, e.type, e.host, e.port)) return null
                return response.request.newBuilder()
                    .header("Proxy-Authorization", Credentials.basic(e.username, e.password))
                    .build()
            }
            val cfg = config()
            if (!cfg.enabled || !cfg.valid || cfg.username.isBlank()) return null
            if (isNoProxy(url.host, url.port, cfg.noProxy)) return null
            if (!routeMatchesProxy(route, cfg.type, cfg.host, cfg.port)) return null
            return response.request.newBuilder()
                .header("Proxy-Authorization", Credentials.basic(cfg.username, cfg.password))
                .build()
        }
    }

    /** 全局 java.net.Authenticator：java.net 层的代理认证都走这里（HttpURLConnection 的 407、
     *  以及所有经 `Socket(proxy)` 的 SOCKS5 握手——包括 OkHttp 的 SOCKS 连接）。
     *
     *  Android 的 SocksSocketImpl（与 OpenJDK 不同）不读 java.net.socks.username/password
     *  系统属性，SOCKS5 用户名/密码认证只走本回调，且调用的是不带 RequestorType 的
     *  六参 requestPasswordAuthentication 重载（getRequestorType() 为 null），因此
     *  SOCKS5 分支不能检查 requestorType，也不能依赖全局开关（testProxy 开关关着也要能测）。
     *  此刻可从 [getRequestingHost] 拿到“当前连接的代理服务器地址”，据此按 host 匹配
     *  provider/全局配置返回对应凭据；返回 null 时 Android 兑底用 user.name+空密码，
     *  对强制认证的代理必然失败。
     *  HTTP：仅应答全局配置（项目内 HttpURLConnection 已无调用者，保留防御）。
     */
    private val httpUrlConnectionAuthenticator: java.net.Authenticator =
        object : java.net.Authenticator() {
            override fun getPasswordAuthentication(): PasswordAuthentication? {
                val protocol = getRequestingProtocol()?.lowercase()
                if (protocol == "socks5") {
                    val proxyHost = getRequestingHost()
                        ?: getRequestingSite()?.hostAddress
                        ?: return null
                    val proxyPort = getRequestingPort()
                    // 同一 host 不同端口可能是不同代理：端口已知时必须一并匹配，
                    // 否则会把 A 端口代理的密码发给 B 端口的代理。
                    providerRegistry?.findByProxyHost(proxyHost, proxyPort)?.let { e ->
                        if (e.type == ProxyType.SOCKS5 && e.username.isNotBlank() &&
                            (proxyPort <= 0 || e.port == proxyPort)
                        ) {
                            return PasswordAuthentication(e.username, e.password.toCharArray())
                        }
                        // provider 条目命中 host 但类型/端口不符：不回退全局凭据
                        if (proxyPort > 0 && e.port == proxyPort) return null
                    }
                    val cfg = config()
                    if (cfg.type == ProxyType.SOCKS5 && cfg.username.isNotBlank() &&
                        cfg.host.equals(proxyHost, ignoreCase = true) &&
                        (proxyPort <= 0 || cfg.port == proxyPort)
                    ) {
                        return PasswordAuthentication(cfg.username, cfg.password.toCharArray())
                    }
                    return null
                }
                if (requestorType != RequestorType.PROXY) return null
                if (protocol != "http" && protocol != "https") return null
                val cfg = config()
                if (!cfg.enabled || !cfg.valid || cfg.type != ProxyType.HTTP || cfg.username.isBlank()) return null
                // 只答复配置指定的那台代理：任意代理（或伪装成代理的服务器）发 407 都不给密码。
                val proxyHost = getRequestingHost() ?: getRequestingSite()?.hostAddress ?: return null
                if (!cfg.host.equals(proxyHost, ignoreCase = true)) return null
                val proxyPort = getRequestingPort()
                if (proxyPort > 0 && cfg.port != proxyPort) return null
                return PasswordAuthentication(cfg.username, cfg.password.toCharArray())
            }
        }

    // 容器内进程的代理环境变量；未启用或配置不完整时返回空 map（直连）。
    // 注意：带认证时密码以 userinfo 形式进环境变量，容器内任何进程（含 AI 执行的命令）
    // 都能经 env 或 /proc 读到——这是 curl/git 等工具认代理的通用方式，无法只对
    // 工具可见而对命令隐藏。文档已明示此暴露面，建议代理使用专用低权限凭据。
    fun proxyEnv(context: Context): Map<String, String> {
        val cfg = readConfig(context)
        if (!cfg.enabled || !cfg.valid) return emptyMap()
        // 容器内进程（stdio MCP 子进程等）出站同样恒绕开局域网：
        // 自定义 NO_PROXY 漏写私有段时，子进程连手机局域网地址会被送去代理。
        val noProxy = mergePrivateNoProxy(cfg.noProxy)
        return when (cfg.type) {
            ProxyType.HTTP -> {
                val proxyUrl = "http://${authority(cfg)}"
                mapOf(
                    "HTTP_PROXY" to proxyUrl,
                    "HTTPS_PROXY" to proxyUrl,
                    "ALL_PROXY" to proxyUrl,
                    "NO_PROXY" to noProxy
                )
            }
            ProxyType.SOCKS5 -> {
                // socks5h：域名解析也走代理（防 DNS 泄漏）。只设 ALL_PROXY 而不设
                // HTTP_PROXY/HTTPS_PROXY——否则 curl 对 http/https 目标会优先用
                // http_proxy 直连式代理协议连到 SOCKS 端口而失败。
                val proxyUrl = "socks5h://${authority(cfg)}"
                mapOf(
                    "ALL_PROXY" to proxyUrl,
                    "NO_PROXY" to noProxy
                )
            }
        }
    }

    /** 代理 URL 的 host:port 部分；有用户名时拼 userinfo（百分号编码）。 */
    private fun authority(cfg: ProxyConfig): String =
        if (cfg.username.isBlank()) {
            "${cfg.host}:${cfg.port}"
        } else {
            "${encodeUserInfo(cfg.username)}:${encodeUserInfo(cfg.password)}@${cfg.host}:${cfg.port}"
        }

    /** NO_PROXY 匹配：逗号分隔，语义与 curl（容器侧）一致——`*` 全部直连；
     *  `example.com` / `.example.com` 匹配自身及子域；`*.example.com` 仅子域；
     *  `host:port` 需端口一致；IPv4/IPv6 CIDR 网段（如 10.0.0.0/8、fd00::/8）按前缀匹配；
     *  大小写不敏感；配置为空时回退默认值（与容器注入一致）。 */
    private fun isNoProxy(host: String, port: Int, noProxy: String): Boolean {
        val list = noProxy.ifBlank { DEFAULT_NO_PROXY }
        val h = host.lowercase()
        return list.split(",").any { e ->
            val entry = e.trim().lowercase()
            when {
                entry.isEmpty() -> false
                entry == "*" -> true
                else -> {
                    val (hostPart, entryPort) = splitEntryHostPort(entry)
                    (entryPort == null || port == entryPort) && when {
                        hostPart.contains('/') -> cidrMatch(h, hostPart)
                        hostPart.startsWith("*.") -> h.endsWith("." + hostPart.removePrefix("*."))
                        else -> {
                            val hp = hostPart.removePrefix(".")
                            h == hp || h.endsWith(".$hp")
                        }
                    }
                }
            }
        }
    }

    /** 拆分 entry 的 host 与可选端口：`[::1]:1080`、`example.com:8080` 拆端口；
     *  纯 IPv6 字面量（两个以上冒号）视为无端口，避免把 `::1` 误当 host+port。 */
    private fun splitEntryHostPort(entry: String): Pair<String, Int?> {
        if (entry.startsWith("[")) {
            val close = entry.indexOf(']')
            if (close > 0) {
                val port = entry.substring(close + 1).removePrefix(":").toIntOrNull()
                return entry.substring(1, close) to port
            }
        }
        if (entry.count { it == ':' } > 1) return entry to null
        val colon = entry.indexOf(':')
        if (colon >= 0) {
            val p = entry.substring(colon + 1).toIntOrNull()
            if (p != null) return entry.substring(0, colon) to p
        }
        return entry to null
    }

    /** CIDR 前缀匹配。仅接受 IP 字面量（不做 DNS 解析——select() 在网络路径上），
     *  任意一侧非法或 v4/v6 混配返回 false。 */
    private fun cidrMatch(host: String, cidr: String): Boolean {
        val slash = cidr.indexOf('/')
        if (slash <= 0) return false
        val prefix = cidr.substring(slash + 1).toIntOrNull() ?: return false
        val hostBytes = parseLiteralIp(host) ?: return false
        val netBytes = parseLiteralIp(cidr.substring(0, slash)) ?: return false
        if (hostBytes.size != netBytes.size || prefix !in 0..hostBytes.size * 8) return false
        var i = prefix / 8
        while (i > 0) {
            i--
            if (hostBytes[i] != netBytes[i]) return false
        }
        val rem = prefix % 8
        if (rem == 0) return true
        val mask = (0xFF shl (8 - rem)) and 0xFF
        return (hostBytes[prefix / 8].toInt() and mask) == (netBytes[prefix / 8].toInt() and mask)
    }

    private fun parseLiteralIp(s: String): ByteArray? = try {
        val isLiteral = if (s.contains(':')) {
            s.none { !it.isDigit() && it !in "abcdefABCDEF:." }
        } else {
            val parts = s.split(".")
            parts.size == 4 && parts.all { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) }
        }
        if (isLiteral) java.net.InetAddress.getByName(s)?.address else null
    } catch (e: Exception) {
        null
    }

    /** userinfo 百分号编码（RFC 3986 userinfo 允许子集），避免密码含 @ : 等字符破坏 URL 解析。 */
    private fun encodeUserInfo(value: String): String {
        val sb = StringBuilder()
        for (ch in value) {
            if (ch.isLetterOrDigit() || ch in "-._~!$&'()*+,;=") {
                sb.append(ch)
            } else {
                sb.append(URLEncoder.encode(ch.toString(), "UTF-8"))
            }
        }
        return sb.toString()
    }

    // ── 代理连通性测试 ───────────────────────────────────────────

    /** 代理测试结果。 */
    data class ProxyTestResult(val ok: Boolean, val message: String)

    /** 探针 URL：固定使用谷歌搜索引擎域名的连通性端点（返回 204，国内可直连），
     *  测试代理是否真正转发流量。不用第三方 IP 查询服务：避免隐私外发（出口 IP
     *  不出本机），且 204 响应不依赖探测服务的文本格式。 */
    private const val PROBE_URL = "https://www.google.com/generate_204"
    private const val TEST_TIMEOUT_SECONDS = 8L

    /**
     * 用给定配置发起一次探针请求（不受全局开关影响，可直接测当前表单值）。
     * [probeUrl] 为测试目标 URL，留空回退默认值；
     * HTTP 代理认证走 407 Basic；SOCKS5 认证经全局 Authenticator 按 host 分派（见上）。
     */
    suspend fun testProxy(context: Context, cfg: ProxyConfig, probeUrl: String = PROBE_URL): ProxyTestResult =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (cfg.host.isBlank() || cfg.port !in 1..65535) {
                return@withContext ProxyTestResult(false, context.getString(com.hulicode.R.string.proxy_test_invalid_config))
            }
            probe(context, SelectedProxy(cfg.type, cfg.host, cfg.port, cfg.username, cfg.password), probeUrl)
        }

    private suspend fun probe(context: Context, sel: SelectedProxy, probeUrl: String): ProxyTestResult {
        // 测试时用表单里当前填写的用户名/密码，不读已保存配置（否则带认证代理的测试结果失真）。
        val testAuthenticator = object : okhttp3.Authenticator {
            override fun authenticate(route: Route?, response: okhttp3.Response): okhttp3.Request? {
                if (response.code != 407 || response.priorResponse != null) return null
                if (sel.username.isBlank()) return null
                return response.request.newBuilder()
                    .header("Proxy-Authorization", Credentials.basic(sel.username, sel.password))
                    .build()
            }
        }
        val client = okhttp3.OkHttpClient.Builder().addCleartextPolicy()
            .connectTimeout(TEST_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(TEST_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(TEST_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
            .proxy(proxyOf(sel))
            .proxyAuthenticator(testAuthenticator)
            .build()
        return try {
            client.newCall(okhttp3.Request.Builder().url(probeUrl.ifBlank { PROBE_URL }).build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty().trim()
                if (resp.isSuccessful) {
                    ProxyTestResult(true, context.getString(com.hulicode.R.string.proxy_test_ok, resp.code))
                } else {
                    ProxyTestResult(false, context.getString(com.hulicode.R.string.proxy_test_http_error, resp.code, body.take(120)))
                }
            }
        } catch (e: Exception) {
            ProxyTestResult(false, context.getString(com.hulicode.R.string.proxy_test_connect_failed, e.message ?: ""))
        }
    }
}
