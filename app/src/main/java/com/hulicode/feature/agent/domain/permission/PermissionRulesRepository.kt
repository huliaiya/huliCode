package com.hulicode.feature.agent.domain.permission

import com.hulicode.core.util.AppCoroutineExceptionHandler

import android.content.Context
import com.hulicode.core.security.HostPrivateDir
import com.hulicode.core.security.TrustFileHmac
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.workspace.watch.FileChangeBatch
import com.hulicode.feature.workspace.watch.FileChangeHub
import kotlinx.coroutines.ExperimentalCoroutinesApi
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
import com.hulicode.feature.execution.domain.ProjectHuliCodeRoot
import com.hulicode.feature.execution.domain.WorkspacePathMapper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 工具授权规则的持久化。全局规则存宿主私有目录（filesDir/host-private/permissions.json，
 * 不绑定进容器；旧绑定目录文件首次访问迁入并删除），
 * 项目级规则存工作区目录 (`.hulicode/permissions.json`)，方便团队通过 git 共享。
 *
 * 文件格式为紧凑的 `Tool(pattern)` 风格，示例：
 * ```json
 * {
 *   "permissions": {
 *     "allow": ["Bash(git pull)", "writeFile"],
 *     "deny": ["Bash(rm -rf /)"]
 *   }
 * }
 * ```
 *
 * 安全要点：全局规则存在 app 私有目录，AI 无法篡改；项目级规则存在工作区内，
 * 随仓库分发即不可信——项目 ALLOW 规则只有在用户于 App 内确认信任（信任记录存
 * app 私有目录，按授权文件规范路径 + ALLOW 集合哈希绑定，文件被改即失效）后才生效，
 * 项目 DENY 规则始终生效。任一权限文件损坏时评估 fail-closed（见 [EffectiveRules.loadFailed]）。
 *
 * 并发模式参考 [McpConfigRepository]：Mutex 保护文件 IO + MutableStateFlow 缓存。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class PermissionRulesRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val workspaceRepository: WorkspaceRepository,
    private val projectHuliCodeRoot: ProjectHuliCodeRoot,
    private val fileChangeHub: FileChangeHub,
    private val pathMapper: WorkspacePathMapper
) {
    private companion object {
        const val TAG = "PermissionRules"
        const val PERMISSIONS_FILE = "permissions.json"
        /** 项目级配置目录名，容器内即 `~/workspace/.hulicode`。 */
        const val HULICODE_DIR_NAME = ".hulicode"
        val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    }

    /** 全局权限文件：宿主私有目录，容器内进程读不到也改不了。 */
    private val globalFile: File
        get() = HostPrivateDir.migrateFile(File(context.filesDir, "hulicode"), PERMISSIONS_FILE)

    /** 当前工作区的项目级权限文件：`workspacePath/.hulicode/permissions.json`。 */
    private fun projectFileForPath(workspacePath: String): File =
        File(projectHuliCodeRoot.forPath(workspacePath), PERMISSIONS_FILE)

    // ── 内存缓存与响应式流 ──────────────────────────────────────

    private val globalState = MutableStateFlow<List<PermissionRule>?>(null)
    private val projectStates = ConcurrentHashMap<String, MutableStateFlow<List<PermissionRule>?>>()
    private val mutex = Mutex()

    /** 权限文件存在但解析失败（损坏）：评估必须 fail-closed，不能把 DENY 规则当不存在。 */
    @Volatile
    private var globalLoadFailed = false
    private val projectLoadFailed = ConcurrentHashMap<String, Boolean>()

    /** 项目规则信任记录：app 私有目录，仓库内容无法伪造。 */
    private val trustFile: File
        get() = HostPrivateDir.migrateFile(File(context.filesDir, "hulicode"), "permission-trust.json")

    @Serializable
    private data class TrustFile(val trusted: Map<String, String> = emptyMap())

    /**
     * 评估用有效规则集。
     * @param rules 已生效规则（未信任的项目 ALLOW 已剔除，DENY 全部保留）。
     * @param untrustedProjectAllow 因未信任被剔除的项目 ALLOW 规则（供弹窗说明与信任确认）。
     * @param loadFailed 任一权限文件损坏；为 true 时调用方必须拒绝执行（fail-closed）。
     */
    data class EffectiveRules(
        val rules: List<PermissionRule>,
        val untrustedProjectAllow: List<PermissionRule> = emptyList(),
        val loadFailed: Boolean = false
    )

    // ── 外部修改监听：容器内/手工直接编辑 permissions.json 后刷新缓存，UI 与评估即时生效 ──

    private val watchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
    private val watchStarted = AtomicBoolean(false)

    /**
     * 启动配置文件监听：外部修改后按磁盘现状刷新缓存。App 启动调用一次（幂等）。
     * 订阅驱动：[FileChangeHub] 监听两个权限文件所在目录并合并成批上报，不再自建轮询。
     * 保持常驻订阅是因为 AI 权限评估随时要读到最新规则（不像纯 UI 列表可以暂停刷新）。
     */
    fun startWatching() {
        if (!watchStarted.compareAndSet(false, true)) return
        watchScope.launch {
            merge(
                fileChangeHub.watchHuliCode(),
                fileChangeHub.watchWorkspace("${FileChangeHub.CONTAINER_ROOT}/$HULICODE_DIR_NAME")
            ).collect { batch -> refreshFromDisk(batch) }
        }
    }

    /** 只处理命中的文件；内容确实变化才更新缓存（touch 不算）。 */
    private suspend fun refreshFromDisk(batch: FileChangeBatch) {
        val globalPath = globalFile.absolutePath
        if (batch.changes.any { it.hostPath == globalPath }) {
            // 只读刷新：解析失败按空列表展示并标记损坏（评估 fail-closed），不写回文件。
            val loaded = loadFromFile(globalFile)
            globalLoadFailed = loaded == null
            val rules = loaded ?: emptyList()
            if (rules != (globalState.value ?: emptyList<PermissionRule>()) || loaded == null) {
                globalState.value = rules
                FileLogger.i(TAG, "检测到全局权限配置变化，已刷新")
            }
        }
        val path = workspaceRepository.currentPath()
        if (batch.changes.any { it.hostPath == projectFileForPath(path).absolutePath }) {
            val state = getProjectState(path)
            // 缓存尚未加载时不处理：首次加载由 [ensureProjectLoaded] 完成，工作区切换不算外部变更。
            if (state.value != null) {
                val loaded = loadFromFile(projectFileForPath(path))
                projectLoadFailed[captureProject(path).file.absolutePath] = loaded == null
                val rules = loaded ?: emptyList()
                if (rules != state.value || loaded == null) {
                    state.value = rules
                    FileLogger.i(TAG, "检测到项目权限配置变化，已刷新")
                }
            }
        }
    }

    private fun getProjectState(workspacePath: String): MutableStateFlow<List<PermissionRule>?> =
        getProjectState(captureProject(workspacePath))

    private fun getProjectState(project: ProjectContext): MutableStateFlow<List<PermissionRule>?> =
        projectStates.computeIfAbsent(project.file.absolutePath) { MutableStateFlow<List<PermissionRule>?>(null) }

    // ── 懒加载 ──────────────────────────────────────────────────

    /** 解析失败时缓存保持 null（下次调用重试）并标记损坏，评估据此 fail-closed。 */
    private suspend fun ensureGlobalLoaded() {
        if (globalState.value != null && !globalLoadFailed) return
        mutex.withLock {
            if (globalState.value != null && !globalLoadFailed) return@withLock
            val rules = loadFromFile(globalFile)
            globalLoadFailed = rules == null
            if (rules != null) globalState.value = rules
        }
    }

    private suspend fun ensureProjectLoaded(workspacePath: String) =
        ensureProjectLoaded(captureProject(workspacePath))

    private suspend fun ensureProjectLoaded(project: ProjectContext) {
        val state = getProjectState(project)
        val key = project.file.absolutePath
        if (state.value != null && projectLoadFailed[key] != true) return
        mutex.withLock {
            if (state.value != null && projectLoadFailed[key] != true) return@withLock
            val rules = loadFromResolvedFile(project.file)
            projectLoadFailed[key] = rules == null
            if (rules != null) state.value = rules
        }
    }

    private suspend fun loadFromFile(file: File): List<PermissionRule>? =
        withContext(Dispatchers.IO) {
            loadFromResolvedFile(pathMapper.resolveHostFile(file))
        }

    /** 文件不存在视为空列表；解析失败返回 null，调用方必须据此拒绝写回，否则会把旧规则覆盖掉。 */
    private suspend fun loadFromResolvedFile(file: File): List<PermissionRule>? =
        withContext(Dispatchers.IO) {
            if (!file.isFile) return@withContext emptyList()
            runCatching {
                JSON.decodeFromString<PermissionFile>(file.readText()).toRuleList()
            }.onFailure {
                FileLogger.w(TAG, "读取 ${file.path} 失败: ${it.message}")
            }.getOrNull()
        }

    private fun writeToFile(file: File, rules: List<PermissionRule>) =
        writeToResolvedFile(pathMapper.resolveHostFile(file), rules)

    private fun writeToResolvedFile(file: File, rules: List<PermissionRule>) {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Cannot create permissions directory: ${parent.absolutePath}")
        }
        // 原子写：同目录随机名临时文件（排他创建）+ 原子替换，避免中途崩溃/
        // 并发编辑留下半截 JSON（读回失败会丢 DENY 规则）；固定临时名可被
        // 预埋符号链接，writeText 会跟随覆盖链接目标、move 后权限文件本身
        // 也变成链接。
        val tmp = File(parent, "${file.name}.tmp-${java.util.UUID.randomUUID()}")
        check(tmp.createNewFile()) { "临时文件创建失败: ${tmp.absolutePath}" }
        tmp.writeText(JSON.encodeToString(PermissionFile.serializer(), rules.toPermissionFile()))
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (e2: Exception) {
                tmp.delete()
                throw IOException("写入权限文件失败: ${file.absolutePath}", e2)
            }
        }
    }

    // ── 评估读缓存（性能）：每次 evaluate 都直读+解析全局/项目/信任三文件，
    // 一批工具逐个授权即重复读 N 次。按 (mtime 纳秒, 大小, fileKey) 戳缓存
    // 解析结果：外部编辑/git pull/原子替换都会改戳并失效重读；只有刻意
    // 恢复 mtime 且同大小同 inode 的原地改写才会命中旧缓存（AI 写授权文件
    // 本就被守卫拦截，外部能这样改的人已有文件系统写权）。
    private data class FileStamp(val modifiedNanos: Long, val size: Long, val fileKey: String?)

    private val rulesStampCache =
        ConcurrentHashMap<String, Pair<FileStamp, List<PermissionRule>?>>()
    private val trustStampCache =
        ConcurrentHashMap<String, Pair<FileStamp, Map<String, String>>>()

    private fun stampOf(file: File): FileStamp? {
        if (!file.exists()) return FileStamp(-1L, -1L, null)
        return runCatching {
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            FileStamp(
                attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS),
                attrs.size(),
                attrs.fileKey()?.toString()
            )
        }.getOrNull()
    }

    private suspend fun loadFromResolvedFileCached(file: File): List<PermissionRule>? {
        val key = file.absolutePath
        val stamp = stampOf(file)
        if (stamp != null) {
            rulesStampCache[key]?.let { (cachedStamp, rules) ->
                if (cachedStamp == stamp) return rules
            }
        }
        val rules = loadFromResolvedFile(file)
        // 读期间文件又被改则不缓存，避免把中间态钉住。
        if (stamp != null && stamp == stampOf(file)) {
            rulesStampCache[key] = stamp to rules
        } else {
            rulesStampCache.remove(key)
        }
        return rules
    }

    /** 工作区 canonical 路径缓存（canonicalOutsideOrSensitive 逐 token 调用）。 */
    private val workspaceCanonicalCache = ConcurrentHashMap<String, String>()

    private fun workspaceCanonical(workspacePath: String): String =
        workspaceCanonicalCache.computeIfAbsent(workspacePath) {
            runCatching { File(it).canonicalPath }.getOrDefault(it)
        }

    // ── 公共 API ────────────────────────────────────────────────

    class ProjectContext internal constructor(internal val file: File)

    /** 在挂起前固定模式、服务器与工作区映射后的宿主文件，后续 IO 不再读取当前项目。 */
    fun captureProject(workspacePath: String): ProjectContext =
        ProjectContext(pathMapper.resolveHostFile(projectFileForPath(workspacePath)))

    /**
     * 目标路径按执行同款解析（[WorkspacePathMapper.resolveFile]，容器视角
     * 符号链接语义）后是否就是项目/全局授权文件。解析失败按命中处理
     * （fail closed）：判定与执行解析不一致正是符号链接绕过的来源，
     * 不能在解析不了时放行。
     */
    fun isPermissionFileTarget(rawPath: String): Boolean {
        val trimmed = rawPath.trim().trim('"', '\'')
        if (trimmed.isEmpty()) return false
        return runCatching {
            val target = pathMapper.resolveFile(trimmed).canonicalFile
            val project = captureProject(workspaceRepository.currentPath()).file.canonicalFile
            target == project || target == globalFile.canonicalFile ||
                target == trustFile.canonicalFile
        }.getOrElse { isPathLike(trimmed) }
    }

    private fun isPathLike(token: String): Boolean =
        token.contains('/') || token.contains('\\') || token.startsWith("~") ||
            token.startsWith(".") || token.contains(".env") || token.contains("permissions")

    /**
     * 只读目标按执行同款解析后是否落到工作区外或敏感目录：符号链接目标
     * 按容器视角解析（与文件工具/LocalFileAccess 一致），不再用宿主
     * canonical 猜测。路径状 token 解析失败一律按敏感处理（fail closed，
     * 走逐次确认）；非路径 token（搜索词等）解析失败不误判。
     */
    fun canonicalOutsideOrSensitive(rawPath: String): Boolean {
        val trimmed = rawPath.trim().trim('"', '\'')
        if (trimmed.isEmpty() || trimmed.startsWith("-")) return false
        return runCatching {
            val resolved = pathMapper.resolveFile(trimmed)
            val target = resolved.canonicalFile
            val workspace = File(workspaceCanonical(workspaceRepository.currentPath()))
            val hostPath = target.path.replace('\\', '/')
            val containerPath = pathMapper.toContainerPath(hostPath).lowercase()
            val lower = hostPath.lowercase()
            val sensitive = listOf(
                "/.ssh/", "/.gnupg/", "/.aws/", "/.env", "id_rsa", "id_ed25519",
                "/credentials", "credentials-private", "host-private",
                "permissions.json", "permission-trust.json", "mcp-project-trust.json",
                ".pem", ".key", "keystore", "/.netrc", "git-credentials",
                "credential-env", "mcp-oauth", "generic-credentials"
            ).any { lower.contains(it) || containerPath.contains(it) } &&
                !lower.endsWith(".env.example") && !lower.endsWith(".env.sample") &&
                !lower.endsWith(".env.template")
            if (sensitive) return@runCatching true
            // 解析后确实存在（符号链接已按容器语义展开）且不在工作区内：
            // 工作区外读取逐次确认。不存在的相对 token 多为搜索词，不误判；
            // 但解析路径本身含符号链接组件时即使目标不存在也按敏感处理，
            // 避免竞态下目标被换成敏感文件。
            val outside = !target.path.startsWith(workspace.path + File.separator) &&
                target != workspace
            outside && (target.exists() || hasSymlinkComponent(resolved))
        }.getOrElse { isPathLike(trimmed) }
    }

    /** 路径任一已存在组件是符号链接（从文件系统根逐级查，深度有界）。 */
    private fun hasSymlinkComponent(file: File): Boolean {
        var current: File? = file.absoluteFile
        var depth = 0
        while (current != null && depth < 64) {
            if (Files.isSymbolicLink(current.toPath())) return true
            current = current.parentFile
            depth++
        }
        return false
    }

    suspend fun loadEffectiveForProject(project: ProjectContext): List<PermissionRule> {
        ensureGlobalLoaded()
        val global = globalState.value ?: emptyList()
        ensureProjectLoaded(project)
        val rules = getProjectState(project).value ?: emptyList()
        return rules + global
    }

    /**
     * 评估用：剔除未信任的项目 ALLOW，并报告权限文件损坏（fail-closed）。
     * 评估时按文件戳校验磁盘现状而非只信内存缓存：外部编辑（git pull、手工改
     * 文件、容器内写入）改戳即重读并回填缓存，文件监听漏报也不会让旧
     * ALLOW/DENY 继续生效；戳未变才复用解析结果（见 stamp 缓存）。
     */
    suspend fun loadEffectiveRulesForProject(project: ProjectContext): EffectiveRules {
        val globalLoaded = loadFromResolvedFileCached(pathMapper.resolveHostFile(globalFile))
        globalLoadFailed = globalLoaded == null
        if (globalLoaded != null) globalState.value = globalLoaded
        val global = globalLoaded ?: globalState.value ?: emptyList()
        val projectLoaded = loadFromResolvedFileCached(project.file)
        projectLoadFailed[project.file.absolutePath] = projectLoaded == null
        if (projectLoaded != null) getProjectState(project).value = projectLoaded
        val projectRules = projectLoaded ?: getProjectState(project).value ?: emptyList()
        val failed = globalLoadFailed || projectLoadFailed[project.file.absolutePath] == true
        val allow = projectRules.filter { it.decision == PermissionDecision.ALLOW }
        if (allow.isEmpty()) {
            return EffectiveRules(projectRules + global, loadFailed = failed)
        }
        // 逐条信任：只有用户确认过的 ALLOW 条目生效。一次「始终允许」只信任被批准的
        // 那条规则，不再连带信任项目文件里预置的全部 ALLOW（信任整项目）。
        val trusted = trustedAllowRules(project.file, projectRules)
        val untrusted = allow.filter { it !in trusted }
        if (untrusted.isEmpty()) {
            return EffectiveRules(projectRules + global, loadFailed = failed)
        }
        return EffectiveRules(
            rules = projectRules.filter { it.decision == PermissionDecision.DENY } + trusted + global,
            untrustedProjectAllow = untrusted,
            loadFailed = failed
        )
    }

    suspend fun loadEffectiveRulesForCurrentProject(): EffectiveRules =
        loadEffectiveRulesForProject(captureProject(workspaceRepository.currentPath()))

    /** 当前项目 ALLOW 规则是否已获用户信任（无 ALLOW 规则视为可信）。 */
    suspend fun isCurrentProjectTrusted(): Boolean {
        val project = captureProject(workspaceRepository.currentPath())
        ensureProjectLoaded(project)
        val rules = getProjectState(project).value ?: return projectLoadFailed[project.file.absolutePath] != true
        if (rules.none { it.decision == PermissionDecision.ALLOW }) return true
        return isProjectTrusted(project.file, rules)
    }

    /** 用户在设置中确认信任当前项目的 ALLOW 规则（绑定当前文件内容哈希）。 */
    suspend fun trustCurrentProject() {
        val project = captureProject(workspaceRepository.currentPath())
        mutex.withLock {
            val rules = loadFromResolvedFile(project.file) ?: return@withLock
            getProjectState(project).value = rules
            projectLoadFailed[project.file.absolutePath] = false
            markProjectTrusted(project.file, rules)
        }
        FileLogger.i(TAG, "用户已确认信任当前项目授权规则")
    }

    private fun allowHash(rules: List<PermissionRule>): String {
        val canonical = rules.filter { it.decision == PermissionDecision.ALLOW }
            .map { it.toCompact() }.sorted().joinToString("\n")
        return MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun trustKey(file: File): String =
        runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    private suspend fun readTrustFile(): Map<String, String> {
        val file = trustFile
        val stamp = stampOf(file)
        if (stamp != null) {
            trustStampCache[file.absolutePath]?.let { (cachedStamp, trusted) ->
                if (cachedStamp == stamp) return trusted
            }
        }
        val trusted = withContext(Dispatchers.IO) {
            if (!file.isFile) return@withContext emptyMap()
            // 信任记录损坏按未信任处理（fail-closed），不猜测。
            // 无签名（含迁移进来的旧信任）/验签失败一律作废，按未信任处理。
            runCatching {
                val payload = TrustFileHmac.unwrap(file.readText())
                    ?: return@runCatching emptyMap()
                JSON.decodeFromString<TrustFile>(payload).trusted
            }.getOrDefault(emptyMap())
        }
        if (stamp != null && stamp == stampOf(file)) {
            trustStampCache[file.absolutePath] = stamp to trusted
        } else {
            trustStampCache.remove(file.absolutePath)
        }
        return trusted
    }

    private suspend fun isProjectTrusted(file: File, rules: List<PermissionRule>): Boolean {
        val allow = rules.filter { it.decision == PermissionDecision.ALLOW }
        return allow.isEmpty() || trustedAllowRules(file, rules).size == allow.size
    }

    /**
     * 已信任的项目 ALLOW 条目（逐条）。信任记录新格式为 compact 规则 JSON 数组；
     * 旧格式为整集哈希（用户曾在设置中显式信任整项目），哈希仍匹配时视为全信任，
     * 文件一改即失效。记录损坏按未信任处理。
     */
    private suspend fun trustedAllowRules(file: File, rules: List<PermissionRule>): List<PermissionRule> {
        val allow = rules.filter { it.decision == PermissionDecision.ALLOW }
        if (allow.isEmpty()) return emptyList()
        val stored = readTrustFile()[trustKey(file)] ?: return emptyList()
        if (stored == allowHash(rules)) return allow
        val compacts = runCatching {
            JSON.decodeFromString<List<String>>(stored).toSet()
        }.getOrDefault(emptySet())
        return allow.filter { it.toCompact() in compacts }
    }

    /** 调用方须持有 [mutex]。显式信任整项目（设置页确认）时记录全部 ALLOW 条目。 */
    private suspend fun markProjectTrusted(file: File, rules: List<PermissionRule>) {
        val compacts = rules.filter { it.decision == PermissionDecision.ALLOW }
            .map { it.toCompact() }.distinct().sorted()
        writeTrustRecord(file, compacts)
    }

    /** 调用方须持有 [mutex]。只追加信任指定条目（「始终允许」批准的那条），不信任整项目。 */
    private suspend fun markRulesTrusted(file: File, currentRules: List<PermissionRule>, added: List<PermissionRule>) {
        val existing = trustedAllowRules(file, currentRules).map { it.toCompact() }
        // 信任记录只存 compact 字符串、不含方向：DENY 条目绝不能进信任集，
        // 否则文件里同名条目日后被改成 ALLOW 时会凭旧记录直接生效。
        val compacts = (existing + added
            .filter { it.decision == PermissionDecision.ALLOW }
            .map { it.toCompact() }).distinct().sorted()
        writeTrustRecord(file, compacts)
    }

    /** 调用方须持有 [mutex]。编辑后只保留仍存在的已信任条目，不新增信任。 */
    private suspend fun pruneTrustRecord(file: File, currentRules: List<PermissionRule>) {
        val compacts = trustedAllowRules(file, currentRules).map { it.toCompact() }.distinct().sorted()
        writeTrustRecord(file, compacts)
    }

    private suspend fun writeTrustRecord(file: File, compacts: List<String>) {
        val encoded = JSON.encodeToString(compacts)
        val updated = readTrustFile() + (trustKey(file) to encoded)
        withContext(Dispatchers.IO) {
            val parent = trustFile.parentFile
            if (parent != null && !parent.isDirectory) parent.mkdirs()
            // 信任记录 HMAC 签名后落盘；签名不可用时不写无签名文件（fail-closed）。
            val payload = JSON.encodeToString(TrustFile.serializer(), TrustFile(updated))
            val signed = TrustFileHmac.wrap(payload)
            if (signed == null) {
                FileLogger.w(TAG, "权限信任记录签名失败，未落盘")
                return@withContext
            }
            val tmp = File(parent, "${trustFile.name}.tmp-${java.util.UUID.randomUUID()}")
            check(tmp.createNewFile()) { "临时文件创建失败: ${tmp.absolutePath}" }
            tmp.writeText(signed)
            try {
                Files.move(tmp.toPath(), trustFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: Exception) {
                Files.move(tmp.toPath(), trustFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    suspend fun addToProject(project: ProjectContext, rule: PermissionRule) {
        mutex.withLock {
            val state = getProjectState(project)
            // 以磁盘现状为基底；读不出来时中止，不把空列表写回去。
            val current = loadFromResolvedFile(project.file)
            if (current == null) {
                FileLogger.w(TAG, "项目权限配置读取失败，已拒绝写入 ${project.file.path}")
                return@withLock
            }
            val rules = current.toMutableList()
            if (rule !in rules) rules.add(rule)
            withContext(Dispatchers.IO) { writeToResolvedFile(project.file, rules) }
            state.value = rules
            projectLoadFailed[project.file.absolutePath] = false
            // 「始终允许」只信任被批准的这一条规则：项目文件里预置的其他 ALLOW
            // （可能随仓库分发）仍未信任，不得借一次批准连带生效。
            markRulesTrusted(project.file, rules, listOf(rule))
        }
        FileLogger.i(TAG, "记忆授权规则[PROJECT]: ${rule.toolName} ${rule.pattern}")
    }

    /** 当前选中的项目名；无选中时为 null（此时项目级规则不可用，仅全局生效）。 */
    fun currentProjectName(): String? = workspaceRepository.current.value?.name

    /** 当前项目名流，跟随工作区切换自动更新，供 UI 订阅。 */
    val currentProjectNameFlow: Flow<String?> = workspaceRepository.current.map { it?.name }

    /**
     * 当前项目规则流：跟随 [workspaceRepository.current] 切换自动重新加载对应项目规则；
     * 无选中工作区时发空列表。供 UI 订阅，避免一次性快照在初始化未完成时读到 null。
     */
    val currentProjectRulesFlow: Flow<List<PermissionRule>> =
        workspaceRepository.current.flatMapLatest { ws ->
            if (ws == null) flowOf(emptyList()) else projectRulesFlow(ws.name)
        }

    /** 全局规则流，供管理界面观察。 */
    val globalRulesFlow: Flow<List<PermissionRule>> = flow {
        ensureGlobalLoaded()
        if (globalLoadFailed && globalState.value == null) emitAll(flowOf(emptyList()))
        else emitAll(globalState.filterNotNull())
    }

    /** 一次性读取全部全局规则（备份用）。 */
    suspend fun getGlobalRulesOnce(): List<PermissionRule> {
        ensureGlobalLoaded()
        return globalState.value ?: emptyList()
    }

    /** 全量替换全局规则（备份导入用），原子写文件并更新缓存。 */
    suspend fun setGlobalRules(rules: List<PermissionRule>) {
        mutex.withLock {
            withContext(Dispatchers.IO) { writeToFile(globalFile, rules) }
            globalState.value = rules
        }
    }

    /** 指定项目的规则流，供管理界面观察。 */
    fun projectRulesFlow(projectName: String): Flow<List<PermissionRule>> {
        val workspacePath = workspacePathForProject(projectName)
        val state = getProjectState(workspacePath)
        return flow {
            ensureProjectLoaded(workspacePath)
            if (state.value == null) emitAll(flowOf(emptyList()))
            else emitAll(state.filterNotNull())
        }
    }

    /**
     * 评估用：当前项目规则 + 全局规则合并（项目在前）。一次性读取快照。
     */
    suspend fun loadEffectiveForCurrentProject(): List<PermissionRule> {
        ensureGlobalLoaded()
        val global = globalState.value ?: emptyList()
        val workspacePath = workspaceRepository.currentPath()
        ensureProjectLoaded(workspacePath)
        val project = getProjectState(workspacePath).value ?: emptyList()
        return project + global
    }

    /** 按 scope 新增规则。PROJECT 写入当前项目；无当前项目则忽略并告警。 */
    suspend fun add(scope: PermissionScope, rule: PermissionRule) {
        when (scope) {
            PermissionScope.GLOBAL -> editGlobal { if (rule !in it) it.add(rule) }
            PermissionScope.PROJECT -> {
                val workspacePath = workspaceRepository.currentPath()
                // 「始终允许」/设置页显式新增的这一条必须同时记为已信任，否则规则虽写进
                // 项目文件、评估时却因未信任被剔除，下次仍弹窗（始终允许失效）。
                // 只信任这一条，文件里预置的其他 ALLOW 仍未信任。
                editProject(workspacePath, trustAdded = listOf(rule)) {
                    if (rule !in it) it.add(rule)
                }
            }
        }
        FileLogger.i(TAG, "记忆授权规则[$scope]: ${rule.toolName} ${rule.pattern}")
    }

    suspend fun removeGlobalRule(rule: PermissionRule) = editGlobal { it.remove(rule) }

    suspend fun removeProjectRule(projectName: String, rule: PermissionRule) {
        val workspacePath = workspacePathForProject(projectName)
        editProject(workspacePath) { it.remove(rule) }
    }

    /** 把一条项目规则提升为全局：项目删、全局加。 */
    suspend fun promoteToGlobal(projectName: String, rule: PermissionRule) {
        val workspacePath = workspacePathForProject(projectName)
        editProject(workspacePath) { it.remove(rule) }
        editGlobal { if (rule !in it) it.add(rule) }
        FileLogger.i(TAG, "提升为全局: ${rule.toolName} ${rule.pattern}")
    }

    /** 按项目名解析工作区路径；找不到时回退当前工作区。 */
    private fun workspacePathForProject(projectName: String): String =
        workspaceRepository.workspaces.value.firstOrNull { it.name == projectName }?.path
            ?: workspaceRepository.currentPath()

    // ── 内部写入 ────────────────────────────────────────────────

    /** 以磁盘现状为基底；读不出来时中止，不把缓存或空列表写回去。 */
    private suspend fun editGlobal(mutate: (MutableList<PermissionRule>) -> Unit) {
        mutex.withLock {
            val current = loadFromFile(globalFile)
            if (current == null) {
                FileLogger.w(TAG, "全局权限配置读取失败，已拒绝写入 ${globalFile.path}")
                return@withLock
            }
            val list = current.toMutableList()
            mutate(list)
            withContext(Dispatchers.IO) { writeToFile(globalFile, list) }
            globalState.value = list
            globalLoadFailed = false
        }
    }

    private suspend fun editProject(
        workspacePath: String,
        trustAdded: List<PermissionRule> = emptyList(),
        mutate: (MutableList<PermissionRule>) -> Unit
    ) {
        mutex.withLock {
            val state = getProjectState(workspacePath)
            val file = projectFileForPath(workspacePath)
            val current = loadFromFile(file)
            if (current == null) {
                FileLogger.w(TAG, "项目权限配置读取失败，已拒绝写入 ${file.path}")
                return@withLock
            }
            val list = current.toMutableList()
            mutate(list)
            withContext(Dispatchers.IO) { writeToFile(file, list) }
            state.value = list
            val resolved = pathMapper.resolveHostFile(file)
            projectLoadFailed[resolved.absolutePath] = false
            // 设置页增删/提升只保留仍存在的已信任条目：删除一条规则不能连带
            // 信任文件里其余未审阅的 ALLOW；整项目信任须走 trustCurrentProject 显式确认。
            // 例外是本次显式新增的条目（「始终允许」批准的那条）：只追加信任它本身。
            if (trustAdded.isEmpty()) {
                pruneTrustRecord(resolved, list)
            } else {
                markRulesTrusted(resolved, list, trustAdded.filter { it in list })
            }
        }
    }
}
