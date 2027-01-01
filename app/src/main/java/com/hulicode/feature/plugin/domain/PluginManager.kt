package com.hulicode.feature.plugin.domain

import android.content.Context
import com.hulicode.core.theme.ThemePackSlot
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.execution.domain.ContainerInstaller
import com.hulicode.feature.agent.domain.command.PluginSlashCommandContributions
import com.hulicode.feature.agent.domain.mcp.McpServerConfig
import com.hulicode.feature.agent.domain.mcp.PluginMcpContributions
import com.hulicode.feature.agent.domain.skill.Skill
import com.hulicode.feature.agent.domain.subagent.AgentDefinition
import com.hulicode.feature.plugin.data.PluginDependencyStore
import com.hulicode.feature.plugin.data.PluginPackageReader
import com.hulicode.feature.plugin.data.PluginRecord
import com.hulicode.feature.plugin.data.PluginRegistryStore
import com.hulicode.feature.plugin.runtime.PluginDependencyPreparer
import com.hulicode.feature.plugin.runtime.PluginDependencyResult
import com.hulicode.feature.settings.data.repository.ThemePackRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class PluginStatus {
    OK,

    /** 安装目录或清单文件丢失。 */
    MISSING,

    /** 清单摘要与安装时记录不一致，或贡献文件缺失 / 无法解析。 */
    CORRUPTED,

    /** 清单不再通过校验（例如宿主插件 API 升级后不兼容）。 */
    INVALID
}

/** 已安装插件的运行视图：宿主记录 + 从安装目录读出的清单与贡献。 */
data class InstalledPlugin(
    val record: PluginRecord,
    val status: PluginStatus,
    val manifest: PluginManifest?,
    val content: PluginContent,
    val errors: List<PluginError> = emptyList()
) {
    val id: String get() = record.id

    /** 启用且状态正常、清单可读。逐能力授权另见 [hasCapability]，高危能力不随启用自动生效。 */
    val isActive: Boolean
        get() = record.enabled && status == PluginStatus.OK && manifest != null
}

/** 已通过校验、等待使用者确认安装的暂存包。 */
data class PluginPreview(
    val token: String,
    val manifest: PluginManifest,
    val content: PluginContent,
    /** 已安装的同 ID 插件版本；非空表示这次导入会替换它。 */
    val installedVersion: String?,
    /** 被替换安装的来源信息；新装时为 null，供界面判断来源是否变化。 */
    val installedSourceId: String? = null,
    val installedRepository: String? = null,
    val installedOfficial: Boolean? = null,
    /** 被替换安装的来源身份；与新包来源身份不同表示换来源，旧 secrets/数据须先清。 */
    val installedSourceIdentity: String? = null,
    // 待装包摘要；本地包来源身份据此判定，同 ID 换包不清数据的前提是摘要一致。
    val archiveSha256: String? = null
)

sealed interface PluginPreviewResult {
    data class Ready(val preview: PluginPreview) : PluginPreviewResult
    data class Failed(val errors: List<PluginError>) : PluginPreviewResult
}

sealed interface PluginInstallResult {
    data class Installed(val pluginId: String) : PluginInstallResult
    data class Failed(val error: PluginError) : PluginInstallResult
}

/**
 * 插件的安装、启停与贡献聚合。
 *
 * 插件包与数据保存在容器内全局配置目录 `~/.hulicode/plugins`（宿主侧为 [ContainerInstaller.hulicodeDir]，
 * 由 PRoot 绑定到容器内 `/root/.hulicode`），本地容器里的命令可以直接访问插件文件与将来的依赖。
 * 安装记录留在宿主私有目录，不随包进入容器，避免容器内进程改写启停状态。SSH 模式下插件仍只在手机端。
 *
 * 本类保留门面与公共 API：安装/校验见 `PluginManagerInstall.kt`，启停/注册与存储维护见
 * `PluginManagerRegistry.kt`，贡献聚合见 `PluginManagerContributions.kt`。
 */
@Singleton
class PluginManager internal constructor(
    internal val rootDir: File,
    internal val hostApi: SemVer,
    internal val clock: () -> Long,
    internal val registryFile: File = File(rootDir, "registry.json"),
    internal val legacyRootDir: File? = null,
    internal val dependencyPreparer: PluginDependencyPreparer? = null,
    internal val themePackRepository: ThemePackRepository? = null,
    internal val stagingDir: File = File(rootDir, "staging")
) : PluginSlashCommandContributions, PluginMcpContributions {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        installer: ContainerInstaller,
        dependencyPreparer: PluginDependencyPreparer,
        themePackRepository: ThemePackRepository
    ) : this(
        File(installer.hulicodeDir, PLUGINS_DIR),
        PluginApi.VERSION,
        System::currentTimeMillis,
        File(context.filesDir, REGISTRY_FILE),
        File(context.filesDir, PLUGINS_DIR),
        dependencyPreparer,
        themePackRepository,
        File(context.filesDir, "plugin-staging")
    )

    internal val installedDir = File(rootDir, "installed")
    internal val dataRoot = File(rootDir, "data")
    internal val store = PluginRegistryStore(registryFile)
    internal val reader = PluginPackageReader()
    internal val dependencyStore = PluginDependencyStore(rootDir)

    internal val mutex = Mutex()
    internal val loadLock = Any()

    @Volatile
    internal var loaded = false

    internal val _plugins = MutableStateFlow<List<InstalledPlugin>>(emptyList())
    val plugins: StateFlow<List<InstalledPlugin>> = _plugins.asStateFlow()

    override val changes: Flow<Unit> = plugins.map { Unit }

    override val activeServerConfigChanges: Flow<List<McpServerConfig>> = plugins
        .map { list ->
            list.flatMap { plugin ->
                plugin.content.mcp.filter { server ->
                    plugin.hasCapability(
                        if (server.config.isStdio) PluginCapability.MCP_STDIO
                        else PluginCapability.MCP
                    )
                }
            }.map { it.config }
        }
        .distinctUntilChanged()

    internal val _isLoaded = MutableStateFlow(false)

    /** 安装记录是否已从磁盘读完。读完之前 [plugins] 为空不代表没有插件，界面据此避免闪一下空状态。 */
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    internal val revisionCounter = AtomicLong(0)

    /** 插件集合每变化一次递增，供提示词缓存等据此失效。 */
    val revision: Long get() = revisionCounter.get()

    internal val staged = ConcurrentHashMap<String, StagedPackage>()

    /** 门面降级：取消重抛，其余 Throwable 记录后返回 [fallback]，不整进程死。 */
    private suspend fun <T> guarded(label: String, fallback: () -> T, block: suspend () -> T): T =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.e(TAG, "插件管理操作失败: $label", e)
            fallback()
        }

    private fun <T> guardedSync(label: String, fallback: () -> T, block: () -> T): T =
        runCatching(block)
            .onFailure { FileLogger.e(TAG, "插件管理读取失败: $label", it) }
            .getOrElse { fallback() }

    /** 首次调用时从磁盘读取安装记录；会做文件 IO，调用方不要放在主线程。 */
    fun activeMcpServers(): List<PluginMcpServer> =
        guardedSync("activeMcpServers", { emptyList() }) { collectActiveMcpServers() }

    override fun activeServerConfigs(): List<McpServerConfig> =
        guardedSync("activeServerConfigs", { emptyList() }) { activeMcpServers().map { it.config } }

    fun activeHooks(): List<PluginHook> =
        guardedSync("activeHooks", { emptyList() }) { collectActiveHooks() }

    fun ensureLoaded() {
        if (loaded) return
        synchronized(loadLock) {
            if (loaded) return
            try {
                migrateLegacyRoot()
                // 进程重启后不可能存在进行中的安装，暂存目录里的都是残留
                cleanup { deleteTree(stagingDir) }
                val legacyStaging = File(rootDir, "staging")
                if (legacyStaging != stagingDir) cleanup { deleteTree(legacyStaging) }
                dependencyStore.cleanupStaging()
                val registry = loadRecords()
                val recovered = !registry.failed && recoverInterruptedInstall(registry.records)
                publish(registry.records.map { loadInstalled(it) })
                migrateLegacyDependencies()
                // registry 或事务恢复失败时保留目录，避免把待恢复的备份当成孤儿。
                if (recovered) sweepOrphans(registry.records)
            } catch (e: Throwable) {
                // 加载失败降级为空快照并标记已加载，避免每次调用重复抛错卡死界面；
                // 不扫孤儿，refresh() 仍可重新读取恢复。
                FileLogger.e(TAG, "加载插件安装记录失败，降级为空列表", e)
                runCatching { publish(emptyList()) }
                    .onFailure { FileLogger.w(TAG, "发布空插件列表失败", it) }
            }
            loaded = true
            _isLoaded.value = true
        }
    }

    /** 重新读取安装记录与清单；只更新界面快照，不重启已启用的插件运行时。 */
    suspend fun refresh() = withContext(Dispatchers.IO) {
        guarded("refresh", { Unit }) {
            mutex.withLock {
                ensureLoaded()
                val loaded = loadRecords()
                val recovered = !loaded.failed && recoverInterruptedInstall(loaded.records)
                publish(loaded.records.map { loadInstalled(it) })
                migrateLegacyDependencies()
                if (recovered) sweepOrphans(loaded.records)
            }
        }
    }

    /** 当前生效的插件技能：插件启用即可用。 */
    fun activeSkills(): List<Skill> =
        guardedSync("activeSkills", { emptyList() }) { collectActiveSkills() }

    /** 全部已读出的插件技能，不论插件是否启用。供设置页全量展示使用。 */
    fun allSkills(): List<Skill> =
        guardedSync("allSkills", { emptyList() }) { collectAllSkills() }

    /** 当前生效的插件子代理定义，条件同 [activeSkills]。 */
    fun activeAgents(): List<AgentDefinition> =
        guardedSync("activeAgents", { emptyList() }) { collectActiveAgents() }

    /**
     * 全部已读出的插件子代理定义，不论插件是否启用。已经派出去的子会话要靠它还原自己的提示词与工具集，
     * 停用只该拦住新的派发。
     */
    fun allAgents(): List<AgentDefinition> =
        guardedSync("allAgents", { emptyList() }) { collectAllAgents() }

    /** 当前生效的插件语言包；编辑器注册 TextMate 语法时使用。 */
    fun activeLanguages(): List<PluginLanguage> =
        guardedSync("activeLanguages", { emptyList() }) { collectActiveLanguages() }

    /** 当前生效的插件补全词表；编辑器打开文件时按扩展名 / 文件名筛选。 */
    fun activeCompletions(): List<PluginCompletion> =
        guardedSync("activeCompletions", { emptyList() }) { collectActiveCompletions() }

    /** 当前生效的插件工作区工具：插件启用即可用。 */
    fun activeWorkspaceTools(): List<PluginWorkspaceTool> =
        guardedSync("activeWorkspaceTools", { emptyList() }) { collectActiveWorkspaceTools() }

    /** 全部插件声明的工作区工具，供全部工具库展示添加。 */
    fun allWorkspaceTools(): List<PluginWorkspaceTool> =
        guardedSync("allWorkspaceTools", { emptyList() }) { collectAllWorkspaceTools() }

    /** 插件专属数据目录，对应桥里的 `data://` 根。 */
    fun dataDirFor(pluginId: String): File = File(dataRoot, pluginId)

    /** 开发者侧载目录，容器内对应 `~/.hulicode/plugin-dev`。 */
    val devDir: File
        get() = File(rootDir.parentFile ?: rootDir, DEV_DIR).apply { mkdirs() }

    /**
     * 在本地容器、插件安装目录里准备依赖；长操作不持锁，失败时保留未准备状态。
     * 没有运行时的纯声明式插件与没有依赖声明的运行时直接视为无需准备。
     */
    suspend fun prepareDependencies(id: String): PluginDependencyResult =
        guarded("prepareDependencies", { PluginDependencyResult.Failed("dependency preparation failed") }) {
            preparePluginDependencies(id)
        }

    /** 读取并校验 [input] 中的插件包，通过后暂存等待 [install]。同一时刻只保留一个待确认的暂存包。 */
    suspend fun preview(input: InputStream, development: Boolean = false): PluginPreviewResult =
        guarded(
            "preview",
            { PluginPreviewResult.Failed(listOf(PluginError(PluginErrorCode.STORAGE_FAILED, "preview failed"))) }
        ) { stagePreview(input, development) }

    /** 放弃一个待确认的暂存包。 */
    suspend fun discard(token: String): Boolean =
        guarded("discard", { false }) { discardStaged(token) }

    /**
     * 安装暂存包。插件清单里的贡献随启用生效，安装不再逐项授权。
     * 新装插件默认停用；同 ID、同类型的更新保留启用状态。来源记录为本次安装的来源。
     */
    suspend fun install(
        token: String,
        origin: PluginInstallOrigin = PluginInstallOrigin()
    ): PluginInstallResult = guarded(
        "install",
        { PluginInstallResult.Failed(PluginError(PluginErrorCode.STORAGE_FAILED, "install failed")) }
    ) { commitStagedInstall(token, origin) }

    suspend fun uninstall(id: String): Boolean =
        guarded("uninstall", { false }) { removeInstalled(id) }

    suspend fun setEnabled(id: String, enabled: Boolean): Boolean =
        guarded("setEnabled", { false }) { setPluginEnabled(id, enabled) }

    /**
     * 启用并写入逐能力授权（启用确认清单的结果，与 enabled 同一次 registry 落盘）。
     * [capabilities] 为 null 时只授低危能力，高危一律默认关。
     */
    suspend fun setEnabledWithCapabilities(
        id: String,
        capabilities: Set<PluginCapability>?
    ): Boolean = guarded("setEnabledWithCapabilities", { false }) {
        setPluginEnabled(id, true, capabilities)
    }

    /** 单独开关一项已声明能力（插件详情）；授权绑定当前包摘要与安装代际。 */
    suspend fun setCapabilityGranted(
        id: String,
        capability: PluginCapability,
        granted: Boolean
    ): Boolean = guarded("setCapabilityGranted", { false }) {
        setPluginCapabilityGranted(id, capability, granted)
    }

    suspend fun applyTheme(theme: PluginTheme, slots: Set<ThemePackSlot>): Boolean =
        guarded("applyTheme", { false }) { applyPluginTheme(theme, slots) }

    /** 把已安装的同 ID 插件绑定到开发目录；代码修改后由 [reloadDevelopment] 直接重读该目录。 */
    suspend fun bindDevelopment(id: String, dirName: String): Boolean =
        guarded("bindDevelopment", { false }) { bindDevDirectory(id, dirName) }

    /** 开发目录保存后直接重读清单与贡献，不重新打包或触碰正式安装目录。 */
    suspend fun reloadDevelopment(dirName: String): Boolean =
        guarded("reloadDevelopment", { false }) { reloadDevDirectory(dirName) }

    internal fun publish(next: List<InstalledPlugin>) {
        _plugins.value = next.sortedBy { it.id }
        revisionCounter.incrementAndGet()
    }

    companion object {
        internal const val TAG = "PluginManager"
        internal const val REPLACED_SUFFIX = ".replaced"
        private const val PLUGINS_DIR = "plugins"
        private const val DEV_DIR = "plugin-dev"
        private const val REGISTRY_FILE = "plugin-registry.json"
    }
}
