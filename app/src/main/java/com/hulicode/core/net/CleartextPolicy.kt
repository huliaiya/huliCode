package com.hulicode.core.net

import java.io.IOException
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient

// 明文 HTTP 策略：局域网/私有地址允许 http（自建模型服务、NAS、本地中继
// 普遍只有 http，如 http://192.168.1.24:3000），公网地址只允许 https。
//
// 为什么不在 network_security_config.xml 里做：domain-config 只认精确
// 主机名、不支持网段通配，192.168.0.0/16 这类私有段无法枚举；而
// base-config 禁明文会连局域网一起拦（OkHttp 同样受平台策略约束，
// 模型测试报 CLEARTEXT not permitted 即此因）。故平台层放开明文，
// 公网明文改由本拦截器在应用层拒绝：挂为 network interceptor，
// 初始请求与每一跳重定向都经过，https 降级到公网 http 同样被拦。
//
// 判定只看主机名字面量、不做 DNS 解析：域名解析到私网不算局域网
// （防 DNS rebinding 借明文打内网），局域网请用私有 IP 或内网域名后缀。

/** 主机名是否为本机/局域网/私有地址（字面判定，不解析 DNS）。 */
internal fun isPrivateOrLoopbackHost(host: String): Boolean {
    val h = host.lowercase().trim().trimEnd('.').removeSurrounding("[", "]")
    if (h.isEmpty()) return false
    if (h == "localhost" || h.endsWith(".localhost") ||
        h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home.arpa") ||
        h.endsWith(".internal") || h.endsWith(".intranet") || h.endsWith(".corp")
    ) return true
    parseIpv4(h)?.let { return isPrivateIpv4(it) }
    if (h.contains(':')) return isPrivateIpv6(h)
    return false
}

/** URL 是否允许走明文：https 一律允许；http/ws 仅限私有地址。 */
internal fun isCleartextAllowed(url: HttpUrl): Boolean =
    url.scheme == "https" || url.scheme == "wss" || isPrivateOrLoopbackHost(url.host)

private fun parseIpv4(host: String): IntArray? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val octets = IntArray(4)
    for ((i, part) in parts.withIndex()) {
        if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return null
        // 前导零有八进制歧义（010.0.0.1），不按私有地址放行。
        if (part.length > 1 && part.startsWith("0")) return null
        val value = part.toInt()
        if (value > 255) return null
        octets[i] = value
    }
    return octets
}

private fun isPrivateIpv4(o: IntArray): Boolean = when {
    o[0] == 10 -> true // 10.0.0.0/8
    o[0] == 172 && o[1] in 16..31 -> true // 172.16.0.0/12
    o[0] == 192 && o[1] == 168 -> true // 192.168.0.0/16
    o[0] == 127 -> true // 回环 127.0.0.0/8
    o[0] == 169 && o[1] == 254 -> true // 链路本地
    o[0] == 100 && o[1] in 64..127 -> true // CGNAT 100.64.0.0/10（含 Tailscale）
    o[0] == 0 -> true // 0.0.0.0/8 本机
    else -> false
}

private fun isPrivateIpv6(host: String): Boolean {
    // 去掉 zone id（fe80::1%wlan0）。
    val h = host.substringBefore('%')
    if (h == "::1" || h == "::") return true
    // IPv4-mapped ::ffff:a.b.c.d 按内嵌 IPv4 判定。
    if (h.startsWith("::ffff:")) {
        parseIpv4(h.removePrefix("::ffff:"))?.let { return isPrivateIpv4(it) }
    }
    val first = h.substringBefore(':').toIntOrNull(16) ?: return false
    if ((first and 0xFE00) == 0xFC00) return true // fc00::/7 唯一本地
    if ((first and 0xFFC0) == 0xFE80) return true // fe80::/10 链路本地
    return false
}

private val cleartextPolicyInterceptor = Interceptor { chain ->
    val url = chain.request().url
    if (!isCleartextAllowed(url)) {
        throw IOException(
            "公网地址不允许明文 HTTP，请改用 https://${url.host}；" +
                "局域网/私有 IP（如 192.168.x.x）可用 http"
        )
    }
    chain.proceed(chain.request())
}

/** 给客户端挂明文策略（network 层，逐跳重定向都校验）。 */
fun OkHttpClient.Builder.addCleartextPolicy(): OkHttpClient.Builder =
    addNetworkInterceptor(cleartextPolicyInterceptor)
