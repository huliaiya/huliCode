package com.hulicode.feature.agent.domain.mcp

import com.hulicode.core.util.AppCoroutineExceptionHandler

import com.hulicode.core.security.HostPrivateDir
import com.hulicode.core.security.KeystoreCipher
import com.hulicode.core.security.TrustFileHmac
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.workspace.watch.FileChangeHub
import com.hulicode.feature.execution.domain.ContainerInstaller
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
import com.hulicode.feature.execution.domain.ProjectHuliCodeRoot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** MCP server 的配置作用域：全局（跨项目共享）或项目级（仅当前工作区生效）。 */
enum class McpScope { GLOBAL, PROJECT }

/** 一个生效的 MCP 条目：配置 + 其来源作用域，供 UI 标注「全局/项目」。 */
data class McpServerEntry(
    val server: McpServerConfig,
    val scope: McpScope
)

/**
 * MCP 配置持久化，支持全局 + 项目级两级：
 * - 全局：宿主私有目录 host-private/mcp.json（不绑定进容器，旧绑定目录
 *   文件首次访问迁入并删除；env/headers 值经 Keystore 加密落盘）；
 * - 项目级：`workspacePath/.hulicode/mcp.json`（随工作区走，可 git 追踪）。
 *
 * 生效配置 = 全局 + 项目合并，**项目级优先**，同名时项目项覆盖全局项。
 * 并发模式：Mutex 保护文件 IO + MutableStateFlow 缓存，项目级按工作区路径各自缓存。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class McpConfigRepository @Inject constructor(
    private val containerInstaller: ContainerInstaller,
    private val workspaceRepository: WorkspaceRepository,
    private val projectHuliCodeRoot: ProjectHuliCodeRoot,
    private val fileChangeHub: FileChangeHub
) {
    private companion object {
        const val TAG = "McpConfigRepository"
        const val CONFIG_FILE = "mcp.json"
        const val MAX_CONFIG_FILE_BYTES = 4L * 1024 * 1024
        const val DEFAULT_JSON = """{"mcpServers":{}}"""
        /** 项目级配置目录名，容器内即 `~/workspace/.hulicode`。 */
        const val HULICODE_DIR_NAME = ".hulicode"
        /** 项目级 MCP 信任记录（工作区路径 → 已信任配置指纹），存全局目录、不随仓库走。 */
        const val TRUST_FILE = "mcp-project-trust.json"
        /** GitHub 官方 MCP 退出后抑制凭据复用的 server 名单（宿主私有、HMAC 签名）。 */
        const val GITHUB_REUSE_SUPPRESSED_FILE = "mcp-github-reuse-suppressed.json"
        const val MAX_TRUST_FILE_BYTES = 1024L * 1024
        const val MAX_TRUSTED_WORKSPACES = 128
        const val MAX_TRUSTED_PER_WORKSPACE = 256
        val PRETTY_JSON = Json { prettyPrint = true }
        val TRUST_JSON = Json { ignoreUnknownKeys = true }
    }

    @Serializable
    private data class TrustFile(val trusted: Map<String, List<String>> = emptyMap())

    @Serializable
    private data class SuppressedFile(val names: List<String> = emptyList())

    /** 全局配置文件：宿主私有目录，容器内进程读不到 env/headers 凭据。 */
    private val globalFile: File
        get() = HostPrivateDir.migrateFile(containerInstaller.hulicodeDir, CONFIG_FILE)

    /** 当前工作区的项目级配置文件：`workspacePath/.hulicode/mcp.json`。 */
    private fun projectFileForPath(workspacePath: String): File =
        File(projectHuliCodeRoot.forPath(workspacePath), CONFIG_FILE)

    private val globalState = MutableStateFlow<String?>(null)
    private val projectStates = ConcurrentHashMap<String, MutableStateFlow<String?>>()
    private val mutex = Mutex()

    // ── 外部修改监听：容器内/手工直接编辑配置文件后，刷新缓存并广播给 McpManager 重连 ──

    private val watchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())

    /**
     * 配置被外部修改（内容与缓存不一致）时广播一次。订阅驱动：只在有订阅者（McpManager）期间
     * 才由 [FileChangeHub] 监听两个配置文件所在目录，无人订阅时零开销。
     */
    val externalChanges: SharedFlow<Unit> = merge(
        fileChangeHub.watchHuliCode(),
        fileChangeHub.watchWorkspace("${FileChangeHub.CONTAINER_ROOT}/$HULICODE_DIR_NAME")
    ).mapNotNull { batch ->
        val globalPath = globalFile.absolutePath
        val projectPath = projectFileForPath(workspaceRepository.currentPath()).absolutePath
        val touched = batch.changes.any { it.hostPath == globalPath || it.hostPath == projectPath }
        // 同目录下其它文件的变更（如 skills.json）不触发重连；内容没真变（如 touch）也不触发。
        // 单批重读失败只记录并丢弃本批，不能让 externalChanges 流永久死亡。
        if (!touched) {
            null
        } else {
            try {
                if (reloadFromDisk()) Unit else null
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                FileLogger.e(TAG, "外部 MCP 配置变更重读失败，已跳过本批", e)
                null
            }
        }
    }.shareIn(watchScope, SharingStarted.WhileSubscribed(), replay = 0)

    /**
     * 外部变更后按磁盘现状刷新缓存，内容确实变化时返回 true。项目级只处理当前工作区；
     * 其缓存尚未加载时不广播——首次加载由 [ensureProjectLoaded] 完成，工作区切换不算外部变更。
     */
    private suspend fun reloadFromDisk(): Boolean {
        var changed = false
        val globalContent = loadGlobal()
        if (globalContent != (globalState.value ?: DEFAULT_JSON)) {
            globalState.value = globalContent
            changed = true
            FileLogger.i(TAG, "检测到全局 MCP 配置变化，已刷新")
        }
        val path = workspaceRepository.currentPath()
        val state = getProjectState(path)
        if (state.value != null) {
            val content = load(projectFileForPath(path))
            if (content != state.value) {
                state.value = content
                changed = true
                FileLogger.i(TAG, "检测到项目 MCP 配置变化，已刷新")
            }
        }
        return changed
    }

    private fun getProjectState(workspacePath: String): MutableStateFlow<String?> =
        projectStates.getOrPut(workspacePath) { MutableStateFlow(null) }

    private suspend fun ensureGlobalLoaded() {
        if (globalState.value != null) return
        mutex.withLock {
            if (globalState.value != null) return
            globalState.value = loadGlobal()
        }
    }

    /**
     * 读取全局配置并把存量明文 env/headers 就地加密回写：迁移后文件虽在
     * 私有目录，明文凭据仍不应长期落盘。加密失败保留原文不丢配置。
     */
    private suspend fun loadGlobal(): String {
        val raw = load(globalFile)
        val servers = McpConfigParser.parseOrNull(raw, TAG) ?: return raw
        val hasPlainSecret = servers.any { server ->
            (server.env.values + server.headers.values).any {
                it.isNotBlank() && !KeystoreCipher.isEncryptedString(it)
            }
        }
        if (!hasPlainSecret) return raw
        val encrypted = runCatching { serialize(servers, encryptSecrets = true) }
            .onFailure { FileLogger.w(TAG, "全局 MCP 存量凭据加密失败，保留原文", it) }
            .getOrNull() ?: return raw
        val written = withContext(Dispatchers.IO) {
            runCatching { writeFile(globalFile, encrypted) }
                .onFailure { FileLogger.w(TAG, "全局 MCP 加密回写失败，保留原文", it) }
                .isSuccess
        }
        if (written) FileLogger.i(TAG, "全局 MCP env/headers 已加密落盘")
        return if (written) encrypted else raw
    }

    private suspend fun ensureProjectLoaded(workspacePath: String) {
        val state = getProjectState(workspacePath)
        if (state.value != null) return
        mutex.withLock {
            if (state.value != null) return
            state.value = load(projectFileForPath(workspacePath))
        }
    }

    private suspend fun load(file: File): String = withContext(Dispatchers.IO) {
        // 只读加载：文件不存在时返回默认配置，不主动创建目录/文件，
        // 避免在 projectsRoot 下误建 .hulicode 目录被工作区扫描器当成工作区。
        if (file.isFile) {
            // 项目级配置来自仓库：超大文件不能整包读进内存撑爆堆，按不可解析处理。
            if (file.length() > MAX_CONFIG_FILE_BYTES) {
                FileLogger.w(TAG, "${file.name} 超过 ${MAX_CONFIG_FILE_BYTES / 1024}KB 上限，已忽略")
                return@withContext DEFAULT_JSON
            }
            return@withContext runCatching { file.readText() }.getOrElse {
                FileLogger.w(TAG, "读取 ${file.name} 失败，回退默认配置: ${it.message}")
                DEFAULT_JSON
            }
        }
        DEFAULT_JSON
    }

    /**
     * 原子写：临时文件写满+fsync 后 rename 覆盖。此前 writeText 直接截断
     * 原文件，进程被杀/断电/磁盘满会留下半截 JSON，下次加载解析失败
     * 回退空配置，全部 server（含 headers/env 凭据）静默丢失；外部监听
     * 还可能读到写一半的内容触发误重连。rename 失败抛错，绝不退回
     * 截断写把好文件毁掉。
     */
    private fun writeFile(file: File, json: String) {
        val dir = file.parentFile ?: throw java.io.IOException("MCP 配置路径无父目录: $file")
        dir.mkdirs()
        val tmp = File(dir, "${file.name}.tmp-${java.util.UUID.randomUUID()}")
        try {
            java.io.FileOutputStream(tmp).use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            runCatching {
                java.nio.file.Files.move(
                    tmp.toPath(), file.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING
                )
            }.getOrElse {
                java.nio.file.Files.move(
                    tmp.toPath(), file.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING
                )
            }
        } finally {
            runCatching { tmp.delete() }
        }
    }

    /** 全局 MCP 配置流。 */
    val globalServersFlow: Flow<List<McpServerConfig>> = flow {
        ensureGlobalLoaded()
        emitAll(globalState.filterNotNull().map { parse(it, decryptSecrets = true) })
    }

    /**
     * 当前项目生效的 MCP 条目流（全局 + 项目合并，项目优先覆盖同名），
     * 跟随当前工作区切换自动重载对应项目配置。
     */
    val effectiveEntriesFlow: Flow<List<McpServerEntry>> =
        workspaceRepository.current.flatMapLatest {
            val path = workspaceRepository.currentPath()
            ensureGlobalLoaded()
            ensureProjectLoaded(path)
            combine(globalState, getProjectState(path)) { g, p ->
                merge(parse(g ?: DEFAULT_JSON, decryptSecrets = true), parse(p ?: DEFAULT_JSON))
            }
        }

    suspend fun getGlobalServers(): List<McpServerConfig> {
        ensureGlobalLoaded()
        return parse(globalState.value ?: DEFAULT_JSON, decryptSecrets = true)
    }

    suspend fun getProjectServers(): List<McpServerConfig> =
        getProjectServers(workspaceRepository.currentPath())

    /** 按指定工作区路径读项目级配置：调用方先捕获路径再读，防切换工作区后读到另一项目。 */
    suspend fun getProjectServers(workspacePath: String): List<McpServerConfig> {
        ensureProjectLoaded(workspacePath)
        return parse(getProjectState(workspacePath).value ?: DEFAULT_JSON)
    }

    /**
     * 全量写入全局 MCP 配置；返回是否真的落盘。现有配置无法解析时拒绝写入
     * 并返回 false——调用方必须据此报错，不得静默报保存成功。
     */
    suspend fun setGlobalServers(servers: List<McpServerConfig>): Boolean {
        ensureGlobalLoaded()
        val json = try {
            serialize(servers, encryptSecrets = true)
        } catch (e: Throwable) {
            FileLogger.w(TAG, "全局 MCP 凭据加密失败，已拒绝明文落盘", e)
            return false
        }
        // 可写检查与落盘同锁：检查后、写入前外部编辑把文件改坏时，
        // 不能仍按旧缓存判断把磁盘上的其他 server 覆盖掉。
        return mutex.withLock {
            if (!isWritable(globalState.value)) {
                FileLogger.w(TAG, "全局 MCP 配置无法解析，已拒绝写入以免覆盖磁盘上的其他 server")
                return@withLock false
            }
            val written = withContext(Dispatchers.IO) {
                try {
                    writeFile(globalFile, json)
                    true
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    FileLogger.w(TAG, "写入全局 MCP 配置失败，原文件保留", e)
                    false
                }
            }
            if (written) globalState.value = json
            written
        }
    }

    /** 全量写入项目级 MCP 配置；语义同 [setGlobalServers]。 */
    suspend fun setProjectServers(servers: List<McpServerConfig>): Boolean {
        val path = workspaceRepository.currentPath()
        ensureProjectLoaded(path)
        val state = getProjectState(path)
        val json = serialize(servers)
        return mutex.withLock {
            if (!isWritable(state.value)) {
                FileLogger.w(TAG, "项目 MCP 配置无法解析，已拒绝写入以免覆盖磁盘上的其他 server")
                return@withLock false
            }
            val written = withContext(Dispatchers.IO) {
                try {
                    writeFile(projectFileForPath(path), json)
                    true
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    FileLogger.w(TAG, "写入项目 MCP 配置失败，原文件保留", e)
                    false
                }
            }
            if (written) state.value = json
            written
        }
    }

    /**
     * 当前缓存内容能否解析。设置页与 ManageMcpTool 都以「读出来的列表」为基底拼新全量再整体写回，
     * 读不出来时那个基底是空的，放行会把磁盘上其余 server 全部覆盖掉。
     */
    private fun isWritable(raw: String?): Boolean =
        McpConfigParser.parseOrNull(raw ?: DEFAULT_JSON, TAG) != null

    /** 当前项目生效的合并配置（项目优先覆盖同名），供 [McpManager] 连接使用。 */
    suspend fun getEffectiveServers(): List<McpServerConfig> =
        getEffectiveEntries().map { it.server }

    /** 当前项目生效的合并条目（含来源作用域），供设置页列表标注使用。 */
    suspend fun getEffectiveEntries(): List<McpServerEntry> =
        getEffectiveEntries(workspaceRepository.currentPath())

    /** 按指定工作区路径读生效条目：与信任判定共用同一路径快照，防竞态串项目。 */
    suspend fun getEffectiveEntries(workspacePath: String): List<McpServerEntry> {
        ensureGlobalLoaded()
        ensureProjectLoaded(workspacePath)
        return merge(
            parse(globalState.value ?: DEFAULT_JSON, decryptSecrets = true),
            parse(getProjectState(workspacePath).value ?: DEFAULT_JSON)
        )
    }

    // ── 项目级 MCP 信任 ──
    // 项目配置随仓库走，打开不可信仓库不得自动执行其中 stdio command / 连接其 HTTP 端点。
    // 信任记录存全局目录（不随仓库走，仓库无法伪造自己的信任），按工作区路径 + 配置指纹
    // （见 McpProjectTrust）记录；配置改动指纹即失效。读取失败一律 fail closed（视为未信任）。

    private val trustFile: File
        get() = HostPrivateDir.migrateFile(containerInstaller.hulicodeDir, TRUST_FILE)

    /** [workspacePath] 下已信任的项目级 MCP 配置指纹集合。 */
    suspend fun trustedProjectFingerprints(workspacePath: String): Set<String> =
        readTrustFile()[workspacePath]?.toSet().orEmpty()

    /** 把 [servers] 在 [workspacePath] 下记为已信任（用户在设置页确认/亲自保存时调用）。 */
    suspend fun trustProjectServers(workspacePath: String, servers: List<McpServerConfig>) {
        if (servers.isEmpty()) return
        mutex.withLock {
            val current = readTrustFile()
            val merged = (current[workspacePath].orEmpty() +
                servers.map { McpProjectTrust.fingerprint(it) })
                .distinct().takeLast(MAX_TRUSTED_PER_WORKSPACE)
            val updated = (current + (workspacePath to merged))
                .entries.toList().takeLast(MAX_TRUSTED_WORKSPACES)
                .associate { it.key to it.value }
            withContext(Dispatchers.IO) {
                // 信任记录 HMAC 签名后落盘；签名不可用时不写无签名文件（fail-closed）。
                val payload = TRUST_JSON.encodeToString(TrustFile.serializer(), TrustFile(updated))
                TrustFileHmac.wrap(payload)?.let { writeFile(trustFile, it) }
                    ?: FileLogger.w(TAG, "MCP 信任记录签名失败，未落盘")
            }
        }
    }

    private suspend fun readTrustFile(): Map<String, List<String>> = withContext(Dispatchers.IO) {
        val file = trustFile
        if (!file.isFile || file.length() > MAX_TRUST_FILE_BYTES) return@withContext emptyMap()
        runCatching {
            // 无签名（含迁移进来的旧信任）/验签失败一律作废，按未信任处理。
            val payload = TrustFileHmac.unwrap(file.readText())
                ?: return@withContext emptyMap()
            TRUST_JSON.decodeFromString(TrustFile.serializer(), payload).trusted
        }.getOrElse {
            FileLogger.w(TAG, "读取 MCP 信任记录失败，项目级 server 按未信任处理: ${it.message}")
            emptyMap()
        }
    }

    // ── GitHub 官方 MCP 凭据复用抑制（退出登录后持久化，重启不自动恢复复用）──

    private val githubReuseSuppressedFile: File
        get() = HostPrivateDir.migrateFile(containerInstaller.hulicodeDir, GITHUB_REUSE_SUPPRESSED_FILE)

    /** 该 server 是否被用户退出抑制复用。文件存在但读/验签失败 fail-closed 按已抑制。 */
    suspend fun isGitHubReuseSuppressed(name: String): Boolean {
        val names = readSuppressedFile() ?: return true
        return name in names
    }

    /** 登记/解除抑制（退出登录登记、重新登录解除），HMAC 签名落盘。 */
    suspend fun setGitHubReuseSuppressed(name: String, suppressed: Boolean) {
        mutex.withLock {
            val current = readSuppressedFile().orEmpty().toMutableSet()
            if (suppressed) current += name else current -= name
            withContext(Dispatchers.IO) {
                val payload = TRUST_JSON.encodeToString(
                    SuppressedFile.serializer(), SuppressedFile(current.sorted())
                )
                TrustFileHmac.wrap(payload)?.let { writeFile(githubReuseSuppressedFile, it) }
                    ?: FileLogger.w(TAG, "GitHub 复用抑制记录签名失败，未落盘")
            }
        }
    }

    /** null=文件存在但不可读/验签失败（调用方 fail-closed）；无文件返回空集。 */
    private suspend fun readSuppressedFile(): Set<String>? = withContext(Dispatchers.IO) {
        val file = githubReuseSuppressedFile
        if (!file.isFile) return@withContext emptySet()
        if (file.length() > MAX_TRUST_FILE_BYTES) return@withContext null
        runCatching {
            val payload = TrustFileHmac.unwrap(file.readText())
                ?: return@withContext null
            TRUST_JSON.decodeFromString(SuppressedFile.serializer(), payload).names.toSet()
        }.getOrElse {
            FileLogger.w(TAG, "读取 GitHub 复用抑制记录失败，按已抑制处理: ${it.message}")
            null
        }
    }

    /**
     * 序列化配置。[encryptSecrets] 为 true 时 env/headers 值经 Keystore
     * 严格加密（全局配置落盘用，加密不可用抛错拒绝明文）；项目级配置
     * 随仓库走保持明文格式，由信任门控保护。
     */
    fun serialize(servers: List<McpServerConfig>, encryptSecrets: Boolean = false): String {
        fun secret(value: String): String =
            if (encryptSecrets) KeystoreCipher.encryptStringStrict(value) else value
        val serversObj = buildJsonObject {
            servers.forEach { server ->
                putJsonObject(server.name) {
                    if (server.isStdio) {
                        put("command", server.command)
                        if (server.args.isNotEmpty()) {
                            putJsonArray("args") { server.args.forEach { add(it) } }
                        }
                        if (server.env.isNotEmpty()) {
                            putJsonObject("env") {
                                server.env.forEach { (key, value) -> put(key, secret(value)) }
                            }
                        }
                    } else {
                        put("url", server.url ?: "")
                        if (server.type == McpTransportType.SSE) put("type", "sse")
                        if (server.headers.isNotEmpty()) {
                            putJsonObject("headers") {
                                server.headers.forEach { (key, value) -> put(key, secret(value)) }
                            }
                        }
                        server.auth?.let { auth ->
                            putJsonObject("auth") {
                                put("type", auth.type)
                                auth.clientId?.takeIf { it.isNotBlank() }?.let { put("clientId", it) }
                                auth.authServer?.takeIf { it.isNotBlank() }?.let { put("authServer", it) }
                                auth.scopes?.takeIf { it.isNotEmpty() }?.let { scopes ->
                                    putJsonArray("scopes") { scopes.forEach { add(it) } }
                                }
                            }
                        }
                    }
                    put("enabled", server.enabled)
                    if (server.disabledTools.isNotEmpty()) {
                        putJsonArray("disabledTools") { server.disabledTools.forEach { add(it) } }
                    }
                }
            }
        }
        val root = buildJsonObject { put("mcpServers", serversObj) }
        return PRETTY_JSON.encodeToString(JsonObject.serializer(), root)
    }

    /**
     * 解析配置。[decryptSecrets] 为 true 时解密 env/headers 的加密值
     * （全局配置）；解密失败的值置空，不把密文当凭据发出去。
     */
    fun parse(raw: String, decryptSecrets: Boolean = false): List<McpServerConfig> {
        val servers = McpConfigParser.parse(raw, TAG)
        if (!decryptSecrets) return servers
        fun plain(value: String): String =
            if (KeystoreCipher.isEncryptedString(value)) {
                runCatching { KeystoreCipher.decryptStringStrict(value) }.getOrDefault("")
            } else {
                value
            }
        return servers.map { server ->
            server.copy(
                env = server.env.mapValues { plain(it.value) },
                headers = server.headers.mapValues { plain(it.value) }
            )
        }
    }

    /** 合并全局与项目配置：全局按序在前，项目项覆盖同名，顺序 = 全局序 + 项目新增项。 */
    private fun merge(
        global: List<McpServerConfig>,
        project: List<McpServerConfig>
    ): List<McpServerEntry> {
        val byName = LinkedHashMap<String, McpServerEntry>()
        global.forEach { byName[it.name] = McpServerEntry(it, McpScope.GLOBAL) }
        project.forEach { byName[it.name] = McpServerEntry(it, McpScope.PROJECT) }
        return byName.values.toList()
    }
}