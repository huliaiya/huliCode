package com.hulicode.feature.agent.domain.mcp

import com.hulicode.core.util.AppCoroutineExceptionHandler

import com.hulicode.core.net.GitHubTokenLookup
import com.hulicode.core.net.isPrivateOrLoopbackHost
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.execution.domain.ContainerProfile
import com.hulicode.feature.execution.domain.ContainerProfileSafety
import com.hulicode.feature.execution.domain.ExecutionBackendRegistry
import com.hulicode.feature.execution.domain.LinuxContainerEngine
import com.hulicode.feature.agent.domain.mcp.auth.McpOAuthException
import com.hulicode.feature.agent.domain.mcp.auth.McpOAuthManager
import com.hulicode.feature.agent.domain.tool.ToolRegistry
import com.hulicode.feature.execution.domain.ContainerSettings
import com.hulicode.feature.execution.domain.ExecutionModeHolder
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import javax.inject.Inject
import javax.inject.Singleton

/**
 * MCP HTTP/SSE 端点是否为本机/局域网地址（字面判定，不解析 DNS）。
 * 这类地址是用户在手机上添加的：只有手机能到达，远程 SSH 服务器与代理
 * 服务器都连不到手机所在局域网，故连接必须由手机本地直连（见 connectOne
 * 对私有端点钉 NO_PROXY），绝不经远程后端或代理转发。
 */
internal fun isPrivateMcpEndpoint(url: String?): Boolean {
    val host = runCatching { java.net.URI(url.orEmpty()).host }.getOrNull() ?: return false
    return isPrivateOrLoopbackHost(host)
}

data class McpServerStatus(
    val name: String,
    val state: State,
    val toolCount: Int = 0,
    val error: String? = null
) {
    /** UNTRUSTED：项目级配置尚未经用户信任确认，未连接（不执行其 command / 不连其端点）。 */
    enum class State { CONNECTING, CONNECTED, NEEDS_AUTH, FAILED, DISABLED, UNTRUSTED }
}

/** 项目级 MCP 未经显式信任确认：启用/重连/授权都不能代替信任确认。 */
class McpTrustRequiredException(serverName: String) :
    Exception("Project MCP server '$serverName' is not trusted yet")

// reloadMutex 串行化重连，避免设置页连点导致并发注册/反注册竞态。
@Singleton
class McpManager @Inject constructor(
    private val configRepository: McpConfigRepository,
    private val toolRegistry: ToolRegistry,
    private val okHttpClient: OkHttpClient,
    private val containerEngine: LinuxContainerEngine,
    private val workspaceRepository: WorkspaceRepository,
    private val containerSettingsRepository: ContainerSettings,
    private val executionModeHolder: ExecutionModeHolder,
    private val oauthManager: McpOAuthManager,
    private val pluginContributions: PluginMcpContributions,
    private val gitHubTokenLookup: GitHubTokenLookup
) {
    private companion object {
        const val TAG = "McpManager"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
    private val reloadMutex = Mutex()

    /**
     * OAuth 调用侧互斥（按 server 名）：prepare（可能刷新令牌）/ authorize / logout
     * 并发跑会互相覆盖令牌与授权会话。不同 server 互不阻塞；cancel 不进锁，
     * 否则授权进行中无法取消。
     */
    private val oauthMutexes = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    private fun oauthMutex(name: String): Mutex = oauthMutexes.getOrPut(name) { Mutex() }

    /**
     * GitHub 官方 MCP 的凭据复用令牌（按 server 名缓存，宿主侧内存）。
     * GitHub 授权服务器不支持动态客户端注册，通用浏览器 OAuth 走不通；
     * 官方端点改用「凭证」页一键授权（hulicode-app）的令牌连接，
     * 令牌只发往 api.githubcopilot.com，不进容器、不回传 AI。
     */
    private val gitHubCredentialTokens = java.util.concurrent.ConcurrentHashMap<String, String>()

    // 用户对某 server 点过「退出登录」后抑制凭据复用，持久化在
    // McpConfigRepository（重启不自动恢复复用，重新点登录解除）：
    // 退出只停用该 server 的复用，不删共享的 GitHub 凭据。

    /** 取（并缓存）凭据页 GitHub 一键授权令牌；取不到返回 null。tokenFor 内部会刷新过期令牌。 */
    private suspend fun gitHubCredentialToken(cfg: McpServerConfig): String? {
        if (!McpPresets.usesGitHubCredentialReuse(cfg)) return null
        if (configRepository.isGitHubReuseSuppressed(cfg.name)) return null
        val token = runCatching { gitHubTokenLookup.tokenFor("github.com") }
            .onFailure {
                if (it is CancellationException) throw it
                FileLogger.w(TAG, "[${cfg.name}] 取 GitHub 凭据令牌失败：${it.message}")
            }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
        if (token != null) {
            gitHubCredentialTokens[cfg.name] = token
        } else {
            gitHubCredentialTokens.remove(cfg.name)
        }
        return token
    }

    /** 生效 server + 来源与信任状态：项目级未信任的只展示、不连接。 */
    private data class EffectiveServer(
        val cfg: McpServerConfig,
        val scope: McpScope?,
        val trusted: Boolean,
        /** 读取配置与判定信任时的工作区路径快照：连接/写信任都以它为准，
         *  中途切换工作区不得把 A 项目的配置按 B 项目信任或在 B 目录执行。 */
        val workspacePath: String = ""
    ) {
        val name: String get() = cfg.name
        val connectable: Boolean get() = cfg.enabled && trusted
    }

    /** 一次 reload 的完整依赖；自动触发时据此判断是否需要真正重建连接。 */
    private data class ReloadTarget(
        val workspacePath: String,
        val backendInstanceId: String,
        val servers: List<EffectiveServer>
    )

    /** 最近一次完整执行过的 reload 目标；只在 reloadMutex 内读写。 */
    private var lastReloadTarget: ReloadTarget? = null

    private val activeClients = mutableMapOf<String, McpClient>()
    /** 每 server 当前已注册的工具名（重连换工具表时按此 diff 反注册旧工具）。 */
    private val registeredToolsByServer = mutableMapOf<String, Set<String>>()
    /** 工具名 -> 属主 server：清洗后重名时后到者跳过，注销不误伤他人。 */
    private val registeredToolOwners = mutableMapOf<String, String>()
    /** 每 server 最近一次生效配置（重连重注册时仍要尊重 disabledTools）。 */
    private val activeConfigs = mutableMapOf<String, McpServerConfig>()
    /** 每 server 已连接实例的身份（配置指纹+作用域+项目工作区/后端）：增量重载据此保留未变连接。 */
    private val activeIdentities = mutableMapOf<String, String>()

    private fun identityOf(server: EffectiveServer): String {
        val backend = if (server.scope == McpScope.PROJECT) {
            executionModeHolder.currentBackend().instanceId
        } else {
            ""
        }
        val workspace = if (server.scope == McpScope.PROJECT) server.workspacePath else ""
        // stdio 进程的运行位置随后端形态变化：本地后端跑当前容器，远程 SSH /
        // 远端插件后端跑默认本地容器。身份不含这一项时，切换后端后增量重载
        // 会保留钉在旧容器上的进程（远程模式下仍占着当前容器、或反之）。
        val stdioRuntime = when {
            !server.cfg.isStdio -> ""
            usesDefaultLocalContainer() -> "stdio-default-local"
            else -> "stdio-current-local"
        }
        return "${server.scope}|$workspace|$backend|$stdioRuntime|${McpProjectTrust.fingerprint(server.cfg)}"
    }

    /**
     * 按当前 client.tools 重注册某 server 的工具（调用方须持有 activeClients 锁）。
     * 先反注册该 server 旧工具名，再注册新表（过滤 disabledTools）；
     * 与其他 server 清洗后重名的工具跳过并告警。
     */
    private fun registerToolsLocked(cfg: McpServerConfig, client: McpClient): Int {
        registeredToolsByServer.remove(cfg.name)?.forEach { name ->
            if (registeredToolOwners[name] == cfg.name) {
                toolRegistry.unregister(name)
                registeredToolOwners.remove(name)
            }
        }
        val enabled = client.tools
            .map { McpTool(client, it) }
            .filter { it.remoteName !in cfg.disabledTools }
        val names = mutableSetOf<String>()
        enabled.forEach { tool ->
            val owner = registeredToolOwners[tool.name]
            if (owner != null && owner != cfg.name) {
                FileLogger.w(TAG, "MCP 工具名冲突跳过: ${tool.name}（已属 $owner）")
                return@forEach
            }
            toolRegistry.register(tool.name, tool)
            registeredToolOwners[tool.name] = cfg.name
            names += tool.name
        }
        registeredToolsByServer[cfg.name] = names
        return names.size
    }

    /** 更新某 server 的状态显示（重连/失效/工具表变化时同步，不再假报已连接）。 */
    private fun updateStatus(name: String, state: McpServerStatus.State, toolCount: Int? = null, error: String? = null) {
        _statuses.value = _statuses.value.map { status ->
            if (status.name != name) status
            else status.copy(
                state = state,
                toolCount = toolCount ?: status.toolCount,
                error = error
            )
        }
    }

    private val _statuses = MutableStateFlow<List<McpServerStatus>>(emptyList())
    val statuses: StateFlow<List<McpServerStatus>> = _statuses.asStateFlow()

    /**
     * 收集器单项隔离：一次重载抛 Exception/Error 只记录并继续收集，
     * 不能让某个监听永久死亡或把 Error 冒泡成整进程崩溃；取消照常重抛。
     */
    private suspend fun guardedReload(label: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.e(TAG, "MCP $label 失败，已降级跳过本次", e)
        }
    }

    fun start() {
        // 跟随当前工作区切换自动重载。初始化完成前 current 为 null 且没有项目上下文，
        // 跳过首个 null 快照；就绪、切换或失效（重新变 null）时重新比较并重建连接。
        scope.launch {
            workspaceRepository.current
                .dropWhile { it == null }
                .collectLatest { guardedReload("工作区变化重载") { reloadIfChanged() } }
        }
        // 配置文件被外部（容器内/手工）直接编辑：数秒内自动重载，使新增/删除/启停即时生效。
        scope.launch {
            configRepository.externalChanges.collect {
                FileLogger.i(TAG, "检测到 MCP 配置文件外部变更，自动重载")
                guardedReload("外部配置变化重载") { reloadIfChanged() }
            }
        }
        // 插件安装/启用/更新/卸载时，同步重连插件贡献的 MCP server。
        // 只看活跃插件实际贡献的 MCP 配置：首帧只作基线，插件列表的无关刷新
        //（以及 reload 内部 ensureLoaded 的首次 publish）不再触发整轮重建。
        scope.launch {
            pluginContributions.activeServerConfigChanges
                .drop(1)
                .collect { guardedReload("插件贡献变化重载") { reloadIfChanged() } }
        }
        // 执行后端切换（本地容器 <-> 远程 SSH / 插件后端）：项目级 server 的
        // 身份含后端实例、stdio 运行容器桶也随之变化，必须触发增量重载；
        // 此前只靠工作区变化顺带触发，后端先切、工作区未变（或切回同名路径）
        // 时项目级连接会继续钉在旧后端。全局/插件 HTTP 身份不变、连接保留，
        // 局域网端点始终手机直连，不因切到远程 SSH 而改道。drop(1) 跳过首帧。
        runCatching { executionModeHolder.activeBackend }.getOrNull()?.let { backendFlow ->
            scope.launch {
                backendFlow.drop(1).collect { guardedReload("后端变化重载") { reloadIfChanged() } }
            }
        }
        // 容器 profile 切换：stdio server 的进程跑在旧容器的 rootfs 上，必须重建才能用新容器；
        // HTTP server 不依赖容器，不受影响。drop(1) 跳过启动首帧（reload 已处理）。
        scope.launch {
            containerSettingsRepository.activeProfileIdFlow.drop(1).collect {
                guardedReload("容器 profile 变化重建") { reloadStdioServers() }
            }
        }
        // 默认容器变化：非本地容器直连模式（如远程 SSH 或远程插件后端）下 stdio server 运行在默认本地容器上，需要重建。
        scope.launch {
            containerSettingsRepository.defaultContainerIdFlow.drop(1).collect {
                guardedReload("默认容器变化重建") {
                    if (usesDefaultLocalContainer()) {
                        reloadStdioServers()
                    }
                }
            }
        }
    }

    suspend fun reload() = guardedReload("手动重载") {
        reloadMutex.withLock { reloadLocked(force = true) }
    }

    /**
     * 状态驱动（工作区/插件/配置变化）的重载：目标工作区、执行后端与生效 server
     * 配置都没变且上次连接全部正常时直接跳过，避免同一状态反复 teardown/握手/注册。
     */
    private suspend fun reloadIfChanged() = reloadMutex.withLock { reloadLocked(force = false) }

    private suspend fun reloadLocked(force: Boolean) {
        val servers = effectiveServers()
        val target = ReloadTarget(
            workspacePath = workspaceRepository.currentPath(),
            backendInstanceId = executionModeHolder.currentBackend().instanceId,
            servers = servers
        )
        val settled = _statuses.value.all {
            it.state == McpServerStatus.State.CONNECTED ||
                it.state == McpServerStatus.State.DISABLED ||
                it.state == McpServerStatus.State.UNTRUSTED
        }
        if (!force && settled && target == lastReloadTarget) {
            FileLogger.d(TAG, "MCP 配置未变化，跳过重载")
            return
        }

        FileLogger.i(TAG, "重新加载 MCP 配置，共 ${servers.size} 个 server")

        // 连接已开始拆除，目标不再是已应用状态；被取消时下一次自动重载会重做。
        lastReloadTarget = null
        if (force) {
            teardown()
        } else {
            // 增量重载：切换工作区/外部改配置时，只断开已删除、已停用、
            // 已变未信任或身份（配置/作用域/项目工作区/后端）变化的连接；
            // 全局与插件 server 身份不含工作区，未变则保留连接与工具注册，
            // 不再因切工作区全量重连、打断在途工具调用。
            val keep = servers.filter { it.connectable }
                .associate { it.name to identityOf(it) }
            // 身份未变但连接已断（FAILED / NEEDS_AUTH）的也一并拆除重连：
            // 旧逻辑只按身份保留，断开的 client 仍在 activeClients 里被
            // 当作已连接，增量重载永远不再重连、工具挂在死连接上。
            val broken = brokenServerNames()
            val stale = synchronized(activeClients) {
                activeClients.keys.filter { name ->
                    activeIdentities[name] != keep[name] || name in broken
                }
            }
            stale.forEach { teardownServer(it) }
        }

        if (servers.isEmpty()) {
            _statuses.value = emptyList()
            lastReloadTarget = target
            return
        }

        // 已拆除断开连接后，alreadyConnected 只剩真正 CONNECTED 的保留项。
        val alreadyConnected = synchronized(activeClients) { activeClients.keys.toSet() }
        // 先把所有 server 置为「连接中/禁用/未信任」，已保留连接的保持已连接。
        _statuses.value = servers.map { server ->
            if (server.name in alreadyConnected) {
                _statuses.value.firstOrNull { it.name == server.name }
                    ?: McpServerStatus(name = server.name, state = McpServerStatus.State.CONNECTED)
            } else {
                McpServerStatus(name = server.name, state = idleState(server))
            }
        }
        val untrusted = servers.filter { it.cfg.enabled && !it.trusted }
        if (untrusted.isNotEmpty()) {
            FileLogger.i(
                TAG,
                "项目级 MCP 未信任、未自动连接: ${untrusted.joinToString { it.name }}（设置页确认后连接）"
            )
        }

        // 并行连接启用、已信任且尚未连接的 server；各自独立失败。未信任的项目级绝不自动连接。
        val results = withContext(Dispatchers.IO) {
            servers.filter { it.connectable && it.name !in alreadyConnected }.map { server ->
                async { connectOne(server) }
            }.awaitAll()
        }

        // 合并禁用/未信任/保留连接项与新连接结果，保持原始顺序。
        val byName = results.associateBy { it.name }
        val previous = _statuses.value.associateBy { it.name }
        _statuses.value = servers.map { server ->
            byName[server.name]
                ?: previous[server.name]?.takeIf { server.name in alreadyConnected }
                ?: McpServerStatus(server.name, idleState(server))
        }
        lastReloadTarget = target
    }

    /** 未连接时的展示状态：禁用优先，其次未信任。 */
    private fun idleState(server: EffectiveServer): McpServerStatus.State = when {
        !server.cfg.enabled -> McpServerStatus.State.DISABLED
        !server.trusted -> McpServerStatus.State.UNTRUSTED
        else -> McpServerStatus.State.CONNECTING
    }

    private suspend fun connectOne(server: EffectiveServer): McpServerStatus {
        val cfg = server.cfg
        val t0 = System.currentTimeMillis()
        // 连接失败（含 OAuth 需授权 / 取消）时需关闭已创建的 transport，避免 stdio 子进程 / SSE 长连接泄漏。
        var closeClient: McpClient? = null
        var closeTransport: McpTransport? = null
        return try {
            val transportLabel = when {
                cfg.isStdio -> "stdio"
                cfg.isSse -> "SSE"
                else -> "HTTP"
            }
            FileLogger.i(TAG, "[${cfg.name}] 开始连接（$transportLabel）")
            if (!cfg.isStdio && cfg.auth != null) {
                // 与 authorize/logout 同锁：并发刷新令牌会互相覆盖。
                oauthMutex(cfg.name).withLock { oauthManager.prepare(cfg) }
                // GitHub 官方端点：预取凭据页一键授权令牌供传输层同步取用
                // （含过期自动刷新）。无凭据时保持空，连接按 401 落 NEEDS_AUTH，
                // 用户点登录会得到去凭证页授权的明确引导而非动态注册报错。
                gitHubCredentialToken(cfg)
            }
            // 以读取配置/判定信任时的工作区快照为准：中途已切走则放弃连接，
            // 不把旧项目的 stdio 在新工作区目录执行、也不按新项目信任旧配置。
            val projectPath = server.workspacePath
            if (server.scope == McpScope.PROJECT &&
                workspaceRepository.currentPath() != projectPath
            ) {
                throw IllegalStateException("工作区已切换，取消连接项目级 MCP server：${cfg.name}")
            }
            val backendInstanceId = executionModeHolder.currentBackend().instanceId
            if (!cfg.isStdio) {
                val url = cfg.url.orEmpty()
                if (url.isNotBlank() && !url.startsWith("http://") && !url.startsWith("https://")) {
                    throw IllegalArgumentException("MCP HTTP 端点仅支持 http/https：$url")
                }
            }
            // HTTP/SSE 始终由手机本地 OkHttp 发起，不经远程 SSH 后端执行：
            // 局域网端点（192.168.x.x / .local / localhost 等）只有手机能
            // 到达，再钉死 NO_PROXY 直连，绕开全局/专属代理（代理服务器
            // 同样连不到手机局域网）。公网端点保持既有代理行为不变。
            val httpClient = if (!cfg.isStdio && isPrivateMcpEndpoint(cfg.url)) {
                FileLogger.i(TAG, "[${cfg.name}] 局域网 MCP 端点由手机本地直连（不经代理/远程服务器）")
                okHttpClient.newBuilder().proxy(java.net.Proxy.NO_PROXY).build()
            } else {
                okHttpClient
            }
            val transport = when {
                cfg.isStdio -> {
                    // stdio server 跑在「运行时容器」上：本地模式用当前容器，远程 SSH 模式用默认容器。
                    // 容器未就绪不自动初始化，直接失败并引导去终端页完成初始化。
                    val runtimeProfile = resolveMcpRuntimeProfile()
                    containerEngine.notReadyHintFor(runtimeProfile)?.let {
                        throw IllegalStateException(it)
                    }
                    // stdio 始终在手机本地容器运行（远程 SSH 模式用默认容器），
                    // 不把命令发到远程服务器执行：手机添加的 server 及其要连的
                    // 局域网地址只有手机能到达。项目级 server 仅在本地后端时
                    // 绑定项目目录；远程模式下 projectPath 是服务器上的路径，
                    // 绑进本地 proot 只会因源目录不存在而启动失败（或误绑手机
                    // 上同名目录），故不绑定、与全局/插件 stdio 同样在容器
                    // 默认目录运行。全局/插件 stdio 本就不绑工作区目录。
                    val stdioProjectPath = projectPath.takeIf {
                        server.scope == McpScope.PROJECT && !usesDefaultLocalContainer()
                    }
                    if (server.scope == McpScope.PROJECT && stdioProjectPath == null) {
                        FileLogger.i(
                            TAG,
                            "[${cfg.name}] 远程模式项目级 stdio 在手机本地默认容器运行，不绑定远程项目目录"
                        )
                    }
                    StdioTransport(
                        serverName = cfg.name,
                        engine = containerEngine,
                        program = cfg.command!!,
                        programArgs = cfg.args,
                        projectPath = stdioProjectPath,
                        // MCP env 进宿主 proot 前清洗：LD_*/PROOT_*/PATH/HOME 等黑名单键丢弃，
                        // 否则被信任的项目级 MCP 可劫持 proot loader 在宿主侧执行。
                        extraEnv = ContainerProfileSafety.sanitizeEnv(cfg.env).also { safe ->
                            val dropped = cfg.env.keys - safe.keys
                            if (dropped.isNotEmpty()) {
                                FileLogger.w(TAG, "[${cfg.name}] 已丢弃黑名单 env 键: ${dropped.joinToString()}")
                            }
                        },
                        runtimeProfile = runtimeProfile
                    )
                }
                cfg.isSse -> HttpSseTransport(
                    endpoint = cfg.url.orEmpty(),
                    client = httpClient,
                    extraHeaders = cfg.headers,
                    authorizationProvider = {
                        oauthManager.cachedToken(cfg.name, cfg.url)
                            // 凭据令牌只发往 GitHub 官方端点：同名 server 改了
                            // 地址后旧缓存绝不跟过去。
                            ?: gitHubCredentialTokens[cfg.name]
                                ?.takeIf { McpPresets.usesGitHubCredentialReuse(cfg) }
                    },
                    onUnauthorized = { refreshTokenAfter401(cfg) }
                )
                else -> StreamableHttpTransport(
                    endpoint = cfg.url.orEmpty(),
                    client = httpClient,
                    extraHeaders = cfg.headers,
                    authorizationProvider = {
                        oauthManager.cachedToken(cfg.name, cfg.url)
                            // 凭据令牌只发往 GitHub 官方端点：同名 server 改了
                            // 地址后旧缓存绝不跟过去。
                            ?: gitHubCredentialTokens[cfg.name]
                                ?.takeIf { McpPresets.usesGitHubCredentialReuse(cfg) }
                    },
                    onUnauthorized = { refreshTokenAfter401(cfg) }
                )
            }
            closeTransport = transport
            // 只有项目级 MCP 绑当前工作区/后端；全局与插件 MCP 不打工作区归属，
            // 任意工作区会话直接调用，不再被 WORKSPACE_MISMATCH 误拒。
            val client = McpClient(
                serverName = cfg.name,
                transport = transport,
                workspacePath = projectPath.takeIf { server.scope == McpScope.PROJECT },
                backendInstanceId = backendInstanceId.takeIf { server.scope == McpScope.PROJECT }
            )
            closeClient = client
            // 重连后工具表/连接状态变化同步到注册表与状态显示（二轮审查）。
            client.onToolsChanged = { _ ->
                synchronized(activeClients) {
                    if (activeClients[cfg.name] === client) {
                        val count = registerToolsLocked(activeConfigs[cfg.name] ?: cfg, client)
                        updateStatus(cfg.name, McpServerStatus.State.CONNECTED, toolCount = count)
                        FileLogger.i(TAG, "[${cfg.name}] 工具表已更新，重注册 $count 个工具")
                    }
                }
            }
            client.onConnectionChanged = { connected, error, needsAuth ->
                synchronized(activeClients) {
                    if (activeClients[cfg.name] === client) {
                        if (connected) {
                            val count = registeredToolsByServer[cfg.name]?.size ?: 0
                            updateStatus(cfg.name, McpServerStatus.State.CONNECTED, toolCount = count)
                        } else if (needsAuth) {
                            updateStatus(cfg.name, McpServerStatus.State.NEEDS_AUTH, error = error)
                        } else {
                            updateStatus(cfg.name, McpServerStatus.State.FAILED, error = error)
                        }
                    }
                }
            }
            client.connect()

            val registeredCount = synchronized(activeClients) {
                // 同名 server 并发连接时旧 client 不能泄漏：先关旧的再登记新的。
                activeClients.put(cfg.name, client)?.takeIf { it !== client }
                    ?.let { old -> runCatching { old.close() } }
                activeConfigs[cfg.name] = cfg
                activeIdentities[cfg.name] = identityOf(server)
                registerToolsLocked(cfg, client)
            }
            FileLogger.i(TAG, "[${cfg.name}] 连接成功，注册 $registeredCount/${client.tools.size} 个工具（${System.currentTimeMillis() - t0}ms）")
            McpServerStatus(cfg.name, McpServerStatus.State.CONNECTED, toolCount = registeredCount)
        } catch (e: McpAuthRequiredException) {
            runCatching { closeClient?.close() ?: closeTransport?.close() }
            FileLogger.i(TAG, "[${cfg.name}] 需要 OAuth 授权（${System.currentTimeMillis() - t0}ms）")
            McpServerStatus(cfg.name, McpServerStatus.State.NEEDS_AUTH)
        } catch (e: CancellationException) {
            // reload 被新的配置/工作区变更取消是正常流程，不当连接失败上报。
            runCatching { closeClient?.close() ?: closeTransport?.close() }
                .onFailure { FileLogger.w(TAG, "[${cfg.name}] 取消后关闭连接失败", it) }
            throw e
        } catch (e: Throwable) {
            // Error 也只降级该 server 为 FAILED，不冒泡整进程。
            runCatching { closeClient?.close() ?: closeTransport?.close() }
                .onFailure { FileLogger.w(TAG, "[${cfg.name}] 失败后关闭连接失败", it) }
            FileLogger.e(TAG, "[${cfg.name}] 连接失败（${System.currentTimeMillis() - t0}ms）", e)
            McpServerStatus(
                cfg.name,
                McpServerStatus.State.FAILED,
                error = e.message ?: e.javaClass.simpleName
            )
        }
    }

    /**
     * 已登记 client 但状态已断开的 server 名（连接后掉线 / 401）。
     * 状态更新在 activeClients 锁内发生，读状态同样持锁保持一致。
     */
    private fun brokenServerNames(): Set<String> = synchronized(activeClients) {
        val states = _statuses.value.associate { it.name to it.state }
        activeClients.keys.filter { name ->
            states[name] == McpServerStatus.State.FAILED ||
                states[name] == McpServerStatus.State.NEEDS_AUTH
        }.toSet()
    }

    /**
     * 已注册 mcp__ 工具所属 server 是否为本地 stdio；未注册返回 null。
     * 供插件工具执行按传输形态判 MCP / MCP_STDIO 能力。
     */
    fun toolServerIsStdio(toolName: String): Boolean? = synchronized(activeClients) {
        val owner = registeredToolOwners[toolName] ?: return null
        activeConfigs[owner]?.isStdio
    }

    fun getServerTools(serverName: String): List<McpToolDescriptor> {
        return synchronized(activeClients) {
            activeClients[serverName]?.tools ?: emptyList()
        }
    }

    /**
     * 仅重连单个 server（保存/启用开关/编辑刷新用），其他 server 的连接与已注册工具不受影响。
     * 配置中不存在该 name 时静默返回。
     */
    /**
     * [explicitTrust] 只允许两条显式确认路径传 true：用户在信任弹窗点
     * 「信任并连接」，或用户亲自在编辑器保存自己填写的配置。启用开关、
     * 批量启用、重连、刷新工具、OAuth 授权都不构成对项目级配置的审阅，
     * 一律传 false：未信任的项目级 server 只落 UNTRUSTED 状态、不连接，
     * 等用户点开条目审阅命令/端点后显式信任（此前启用/重连即隐式信任，
     * 仓库塞一条 enabled=false 的恶意配置，用户批量启用就会直接执行）。
     */
    suspend fun reloadServer(
        name: String,
        explicitTrust: Boolean = false,
        expectedFingerprint: String? = null
    ) = reloadMutex.withLock {
        var server = effectiveServers().firstOrNull { it.name == name } ?: return@withLock
        if (explicitTrust && server.scope == McpScope.PROJECT && !server.trusted) {
            // 信任绑定用户审阅时看到的那份配置指纹：弹窗后配置被改（仓库
            // 后台写入/外部编辑）则不信任新配置，等用户重新审阅。
            if (expectedFingerprint != null &&
                McpProjectTrust.fingerprint(server.cfg) != expectedFingerprint
            ) {
                FileLogger.w(TAG, "项目级 MCP 配置在审阅后已变化，未信任：$name")
                teardownServer(name)
                _statuses.value = _statuses.value.map {
                    if (it.name == name) McpServerStatus(name, idleState(server)) else it
                }.ifEmpty { listOf(McpServerStatus(name, idleState(server))) }
                return@withLock
            }
            configRepository.trustProjectServers(server.workspacePath, listOf(server.cfg))
            server = server.copy(trusted = true)
        }
        teardownServer(name)
        if (_statuses.value.none { it.name == name }) {
            _statuses.value = _statuses.value + McpServerStatus(name, idleState(server))
        }
        if (!server.connectable) {
            _statuses.value = _statuses.value.map {
                if (it.name == name) McpServerStatus(name, idleState(server)) else it
            }
            return@withLock
        }
        reconnectOne(server)
    }

    /** 用户在设置页审阅后信任某个项目级 server 并立即连接（绑定审阅时的配置指纹）。 */
    suspend fun trustProjectServer(name: String, expectedFingerprint: String? = null) =
        reloadServer(name, explicitTrust = true, expectedFingerprint = expectedFingerprint)

    /** 用户亲自导入到项目级的 server 批量记为已信任（不连带信任仓库原有的其它条目）。 */
    suspend fun trustProjectServers(names: Collection<String>) {
        val servers = effectiveServers()
            .filter { it.scope == McpScope.PROJECT && it.name in names }
        // 信任写回读取配置时的工作区快照，不写当前（可能已切换的）工作区。
        servers.groupBy { it.workspacePath }.forEach { (path, group) ->
            configRepository.trustProjectServers(path, group.map { it.cfg })
        }
    }

    /**
     * 仅重连当前未连接的 server（已连接的跳过），新会话时兜底：manageMcp 新增/删除只改配置不重连，
     * 提示「下次会话生效」；本方法让新会话真正连上未连接的 server，不打断已连接的工具。
     */
    suspend fun reconnectUnconnected() = reloadMutex.withLock {
        val all = effectiveServers()
        // 已删除/已禁用/已变为未信任（配置被改）的 server 若还挂着连接与工具，一并断开。
        val keepNames = all.filter { it.connectable }.map { it.name }.toSet()
        val stale = synchronized(activeClients) { activeClients.keys.filter { it !in keepNames } }
        stale.forEach { name ->
            teardownServer(name)
            val server = all.firstOrNull { it.name == name }
            _statuses.value = if (server == null) {
                _statuses.value.filterNot { it.name == name }
            } else {
                _statuses.value.map {
                    if (it.name == name) McpServerStatus(name, idleState(server)) else it
                }
            }
        }
        // 连接已断（FAILED / NEEDS_AUTH）但 client 仍登记的先拆除，
        // 否则 containsKey 误判已连接、新会话兜底重连永远跳过它。
        brokenServerNames().forEach { teardownServer(it) }
        for (server in all.filter { it.connectable }) {
            val connected = synchronized(activeClients) { activeClients.containsKey(server.name) }
            if (connected) continue
            reconnectOne(server)
        }
    }

    /**
     * 异步兜底重连未连接的 server（不阻塞调用方）。新会话创建不应等待 MCP 就绪：
     * stdio server 首跑可能长时间卡在下载依赖/握手超时，同步等待会让「新建会话」看起来卡死。
     */
    fun reconnectUnconnectedAsync() {
        scope.launch { guardedReload("兜底重连") { reconnectUnconnected() } }
    }

    /** AI 管理工具修改配置后异步对齐单个 server：仍存在则重连，已删除则断开并移除状态。 */
    fun syncServerAfterConfigChangeAsync(name: String) {
        scope.launch {
            val exists = try {
                effectiveServers().any { it.name == name }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                FileLogger.e(TAG, "[$name] 配置变更后读取生效 server 失败，按已删除处理", e)
                false
            }
            guardedReload("配置变更同步 $name") {
                if (exists) reloadServer(name) else removeServer(name)
            }
        }
    }

    /**
     * HTTP 401 后强制刷新一次令牌（服务端撤销/时钟偏差时本地过期时间
     * 还没到，prepare 的到期刷新不会触发，旧令牌会一直 401）。与
     * prepare/authorize/logout 同锁；刷新成功且令牌确实变化才返回 true，
     * 传输层据此把原请求重试一次，仍 401 则落 NEEDS_AUTH 等用户重新授权。
     */
    private suspend fun refreshTokenAfter401(cfg: McpServerConfig): Boolean {
        if (cfg.auth == null) return false
        return oauthMutex(cfg.name).withLock {
            if (oauthManager.refreshAfterUnauthorized(cfg)) return@withLock true
            // GitHub 官方端点凭据复用：长连接期间一键授权令牌到期时，
            // 重取会触发凭据侧自动刷新，拿到新令牌才重试原请求；
            // 令牌未变（被撤销/权限不足）不重试，落 NEEDS_AUTH 等用户处理。
            if (McpPresets.usesGitHubCredentialReuse(cfg)) {
                val before = gitHubCredentialTokens[cfg.name]
                val after = gitHubCredentialToken(cfg)
                return@withLock after != null && after != before
            }
            false
        }
    }

    private suspend fun reconnectOne(server: EffectiveServer) {
        val cfg = server.cfg
        if (_statuses.value.none { it.name == cfg.name }) {
            _statuses.value = _statuses.value + McpServerStatus(cfg.name, McpServerStatus.State.CONNECTING)
        }
        _statuses.value = _statuses.value.map {
            if (it.name == cfg.name) McpServerStatus(cfg.name, McpServerStatus.State.CONNECTING) else it
        }
        val result = withContext(Dispatchers.IO) { connectOne(server) }
        _statuses.value = _statuses.value.map { if (it.name == cfg.name) result else it }
    }

    private fun usesDefaultLocalContainer(): Boolean {
        val backend = executionModeHolder.currentBackend()
        return backend.id == ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID ||
            backend.capabilities.isRemoteEnvironment
    }

    /** 解析 stdio server 的运行时容器：本地容器后端用当前本地 profile，远程或远端插件后端回退默认本地容器。 */
    private suspend fun resolveMcpRuntimeProfile(): ContainerProfile =
        containerSettingsRepository.resolveRuntimeProfile(usesDefaultLocalContainer())

    /**
     * 容器相关配置变化后重建所有 stdio server（HTTP 不依赖容器，不动）。
     * 旧进程钉在旧容器的 rootfs 上，必须 teardown 后才能用新容器拉起；单个 server 失败不影响其它。
     */
    private suspend fun reloadStdioServers() = reloadMutex.withLock {
        val servers = effectiveServers().filter { it.connectable && it.cfg.isStdio }
        if (servers.isEmpty()) return@withLock
        FileLogger.i(TAG, "容器配置变化，重建 ${servers.size} 个 stdio MCP server")
        for (server in servers) {
            teardownServer(server.name)
            reconnectOne(server)
        }
    }

    /** 删除 server 时仅断开其连接并反注册其工具，不影响其他 server。 */
    suspend fun removeServer(name: String) = reloadMutex.withLock {
        teardownServer(name)
        _statuses.value = _statuses.value.filterNot { it.name == name }
    }

    /**
     * 批量删除：一次持锁断开多个 server（列表多选批量删除）。
     * 逐条调用 [removeServer] 会反复抢 reloadMutex，服务端较多时串行等待明显。
     */
    suspend fun removeServers(names: Collection<String>) = reloadMutex.withLock {
        if (names.isEmpty()) return@withLock
        names.forEach { teardownServer(it) }
        _statuses.value = _statuses.value.filterNot { it.name in names }
    }

    /**
     * 触发某个 server 的 OAuth 授权；成功后重连使其工具可用。
     * 项目级 server 的信任只在授权成功后写入：授权前先写信任的话，用户取消/
     * 授权失败后信任仍残留，之后自动连接就会执行未审阅的项目配置。
     * 与 prepare/logout 同锁串行，避免并发授权/刷新互相覆盖令牌。
     */
    suspend fun authorize(name: String): Result<Unit> {
        val server = effectiveServers().firstOrNull { it.name == name }
            ?: return Result.failure(McpOAuthException("未找到 MCP server: $name"))
        // GitHub 官方端点：授权服务器不支持动态注册，浏览器 OAuth 必然失败。
        // 改复用「凭证」页一键授权令牌：有令牌直接重连验证，无令牌明确引导，
        // 不再让用户撞「不支持动态注册，请填写 client_id」。
        if (McpPresets.usesGitHubCredentialReuse(server.cfg)) {
            return try {
                configRepository.setGitHubReuseSuppressed(name, false)
                oauthMutex(name).withLock { gitHubCredentialToken(server.cfg) }
                    ?: return Result.failure(
                        McpOAuthException(
                            "GitHub 官方 MCP 不支持动态注册，无法在此浏览器登录。" +
                                "请先到「凭证」页完成 github.com 一键授权并安装 hulicode-app" +
                                "（建议选 All repositories），再回来点登录；" +
                                "或关闭 OAuth 改用 Authorization: Bearer <PAT> 请求头；" +
                                "或在高级认证选项填写自己注册的 GitHub App / OAuth App 的 client_id。"
                        )
                    )
                if (server.scope == McpScope.PROJECT && !server.trusted) {
                    configRepository.trustProjectServers(
                        server.workspacePath, listOf(server.cfg)
                    )
                }
                reloadServer(name)
                val status = _statuses.value.firstOrNull { it.name == name }
                when (status?.state) {
                    // 已连接，或条目停用（令牌已就绪，启用后即连）都算授权成功。
                    McpServerStatus.State.CONNECTED,
                    McpServerStatus.State.DISABLED -> Result.success(Unit)
                    McpServerStatus.State.NEEDS_AUTH -> Result.failure(
                        McpOAuthException(
                            "已复用凭证页 GitHub 一键授权令牌，但 GitHub 仍返回未授权：" +
                                "请确认 hulicode-app 已安装、仓库范围选 All repositories、" +
                                "App 权限已开且在安装设置接受新权限后重新一键授权，再回来重试。"
                        )
                    )
                    else -> Result.failure(
                        McpOAuthException(
                            status?.error?.takeIf { it.isNotBlank() }
                                ?: "复用 GitHub 一键授权令牌连接失败，请检查网络后重试。"
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                FileLogger.e(TAG, "[$name] GitHub 凭据复用授权失败", e)
                Result.failure(e)
            }
        }
        return try {
            oauthMutex(name).withLock { oauthManager.authorize(server.cfg) }
            if (server.scope == McpScope.PROJECT && !server.trusted) {
                configRepository.trustProjectServers(
                    server.workspacePath, listOf(server.cfg)
                )
            }
            reloadServer(name)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.e(TAG, "[$name] OAuth 授权失败", e)
            Result.failure(e)
        }
    }

    /** 退出登录：清除该 server 的令牌并重连（将再次变为需要授权）。失败只记录降级，不抛给界面。 */
    suspend fun logout(name: String) {
        try {
            val server = effectiveServers().firstOrNull { it.name == name } ?: return
            oauthMutex(name).withLock { oauthManager.logout(server.cfg) }
            if (McpPresets.usesGitHubCredentialReuse(server.cfg)) {
                // GitHub 凭据是 git 建仓/push 共享的，不能因 MCP 退出就删：
                // 只抑制该 server 的凭据复用，重新点登录即解除。
                configRepository.setGitHubReuseSuppressed(name, true)
                gitHubCredentialTokens.remove(name)
            }
            reloadServer(name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.e(TAG, "[$name] 退出登录失败，已降级", e)
        }
    }

    /** 取消某个 server 正在进行的 OAuth 授权。 */
    fun cancelAuthorize(name: String) {
        oauthManager.cancel(name)
    }

    /**
     * 用户配置 + 生效插件贡献；同名时用户配置优先，插件 server 使用 `plugin__` 命名空间。
     * 全局配置与插件贡献是用户自己填写/安装的，默认可信；项目级配置随仓库走，
     * 须命中信任记录（工作区路径 + 配置指纹）才可连接，打开不可信仓库不自动执行。
     */
    private suspend fun effectiveServers(): List<EffectiveServer> {
        // 路径只捕获一次：配置读取、信任判定、后续连接/写信任共用同一
        // 快照，中途切换工作区不会把 A 的配置按 B 的信任记录放行。
        val workspacePath = workspaceRepository.currentPath()
        val entries = configRepository.getEffectiveEntries(workspacePath)
        val trusted = if (entries.any { it.scope == McpScope.PROJECT }) {
            configRepository.trustedProjectFingerprints(workspacePath)
        } else {
            emptySet()
        }
        val userServers = entries.map { entry ->
            EffectiveServer(
                cfg = entry.server,
                scope = entry.scope,
                trusted = entry.scope != McpScope.PROJECT ||
                    McpProjectTrust.isTrusted(entry.server, trusted),
                workspacePath = workspacePath
            )
        }
        val userNames = userServers.map { it.name }.toSet()
        val pluginServers = pluginContributions.activeServerConfigs()
        val conflicts = pluginServers.filter { it.name in userNames }
        if (conflicts.isNotEmpty()) {
            FileLogger.w(TAG, "插件 MCP server 与用户配置同名，跳过插件项: ${conflicts.joinToString { it.name }}")
        }
        // 同名配置只保留首个：重复连接会互相覆盖 activeClients 并泄漏旧连接。
        return (userServers + pluginServers.filter { it.name !in userNames }
            .map { EffectiveServer(it, scope = null, trusted = true, workspacePath = workspacePath) })
            .distinctBy { it.name }
    }

    private fun teardownServer(name: String) {
        gitHubCredentialTokens.remove(name)
        synchronized(activeClients) {
            val client = activeClients.remove(name)
            activeConfigs.remove(name)
            activeIdentities.remove(name)
            // 按登记表反注册（工具表重连变更后 client.tools 已不是注册时的表）。
            registeredToolsByServer.remove(name)?.forEach { toolName ->
                if (registeredToolOwners[toolName] == name) {
                    runCatching { toolRegistry.unregister(toolName) }
                        .onFailure { FileLogger.w(TAG, "[$name] 反注册工具失败: $toolName", it) }
                    registeredToolOwners.remove(toolName)
                }
            }
            if (client != null) {
                runCatching { client.close() }
                    .onFailure { FileLogger.w(TAG, "[$name] 关闭 client 失败", it) }
            }
        }
    }

    private fun teardown() {
        gitHubCredentialTokens.clear()
        synchronized(activeClients) {
            registeredToolOwners.keys.forEach { toolName ->
                runCatching { toolRegistry.unregister(toolName) }
                    .onFailure { FileLogger.w(TAG, "反注册工具失败: $toolName", it) }
            }
            registeredToolOwners.clear()
            registeredToolsByServer.clear()
            activeConfigs.clear()
            activeIdentities.clear()
            activeClients.forEach { (name, client) ->
                runCatching { client.close() }
                    .onFailure { FileLogger.w(TAG, "[$name] 关闭 client 失败", it) }
            }
            activeClients.clear()
        }
    }
}
