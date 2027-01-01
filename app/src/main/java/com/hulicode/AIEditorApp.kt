package com.hulicode

import com.hulicode.core.util.AppCoroutineExceptionHandler
import com.hulicode.core.util.GlobalCoroutineHandlerGuard

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import androidx.work.Configuration
import androidx.hilt.work.HiltWorkerFactory
import com.hulicode.core.db.DatabaseBlockedException
import com.hulicode.core.net.AppProxy
import com.hulicode.core.ui.ThumbnailCache
import com.hulicode.core.util.AILogger
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.LogRedactor
import com.hulicode.core.ui.trimLatexBitmapMemoryCache
import com.hulicode.feature.editor.domain.lsp.LspCoordinator
import com.hulicode.feature.plugin.presentation.PluginWebViewCache
import com.hulicode.feature.plugin.presentation.PluginWebViewFactory
import com.hulicode.feature.settings.presentation.component.trimSponsorImageMemoryCache
import com.hulicode.feature.execution.domain.ExecutionBackendRegistry
import com.hulicode.feature.agent.presentation.run.ExecutionBackendSwitchCoordinator
import com.hulicode.feature.agent.domain.mcp.McpManager
import com.hulicode.feature.plugin.domain.PluginManager
import com.hulicode.feature.plugin.runtime.PluginExecutionBackendRegistrar
import com.hulicode.feature.plugin.runtime.PluginHookDispatcher
import com.hulicode.feature.plugin.runtime.PluginObservationEvents
import com.hulicode.feature.plugin.runtime.PluginToolManager
import com.hulicode.feature.plugin.runtime.PluginWorkflowRegistrar
import com.hulicode.feature.settings.data.repository.KeepaliveSettingsRepository
import com.hulicode.feature.settings.data.repository.LanguageSettingsRepository
import com.hulicode.feature.settings.data.repository.LogSettingsRepository
import com.hulicode.feature.settings.data.repository.ProxySettingsRepository
import com.hulicode.feature.settings.data.remote.ModelMetadataService
import com.hulicode.feature.terminal.service.TerminalKeepaliveService
import com.hulicode.init.AgentRuntimeInitStep
import com.hulicode.init.BouncyCastleInitStep
import com.hulicode.init.BuiltinAssetsInitStep
import com.hulicode.init.CrashReportInitStep
import com.hulicode.init.CrashStateResetStep
import com.hulicode.init.CredentialBridgeInitStep
import com.hulicode.init.DataMigrationInitStep
import com.hulicode.init.ExecutionBackendInitStep
import com.hulicode.init.ImBridgeInitStep
import com.hulicode.init.KeepaliveInitStep
import com.hulicode.init.LogSettingsInitStep
import com.hulicode.init.NotificationInitStep
import com.hulicode.init.PermissionRulesInitStep
import com.hulicode.init.PluginWarmupInitStep
import com.hulicode.init.ProxyInitStep
import com.hulicode.init.RemoteCatalogInitStep
import com.hulicode.init.RemoteSshInitStep
import com.hulicode.init.WorkspaceModeInitStep
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import javax.inject.Inject

@HiltAndroidApp
class AIEditorApp : Application(), Configuration.Provider {

    companion object {
        const val TAG = "AIEditorApp"
        val processInstanceId: Long = System.nanoTime()
        const val LANG_PREFS = "language_prefs_sync"
        const val LANG_KEY = "language_tag"
        /** 崩溃堆栈经 Intent extra 传递，超出 Binder 上限会抛异常，需截断。 */
        const val MAX_CRASH_STACK_CHARS = 50_000
        private const val CRASH_PREFS = "crash_state"
        private const val KEY_CRASH_UI_SHOWING = "crash_ui_showing"
        private const val KEY_LAST_CRASH_TIME = "last_crash_time"
        private const val KEY_CRASH_COUNT = "crash_count"
        /** 10 秒内的连续崩溃视为密集崩溃。 */
        private const val CRASH_RESET_WINDOW_MS = 10_000L
        /** 密集崩溃达到 3 次触发硬熔断退出，杜绝死循环。 */
        private const val MAX_CONSECUTIVE_CRASHES = 3

        /** 当前导航路由（MainActivity 写入），崩溃时随报告带出，用于定位崩溃页面。 */
        @Volatile
        var currentRoute: String? = null

        /** 当前工作区模式（本地 PRoot / 远程 SSH），崩溃时随报告带出。 */
        @Volatile
        var currentWorkspaceMode: String? = null

        /**
         * 当前 RESUMED 的 Activity 数（ActivityLifecycleCallbacks 维护）。
         * 崩溃处理器据此分流：前台崩溃拉错误页；后台崩溃只落盘待展示报告、
         * 不把应用从后台拽回前台（用户退后台后被未知错误页跳回即此问题）。
         * volatile int 读取零分配，OOM 场景下也安全。
         */
        @Volatile
        var resumedActivityCount: Int = 0

        private const val KEY_PENDING_THREAD = "pending_thread"
        private const val KEY_PENDING_STACK = "pending_stack"
        private const val KEY_PENDING_SCREEN = "pending_screen"
        private const val KEY_PENDING_MODE = "pending_mode"
        private const val KEY_PENDING_MEMORY = "pending_memory"
        private const val KEY_PENDING_BLOCKED = "pending_blocked"

        /** 因果链里找数据库友好阻断（降级/备份/快照失败），返回其说明文案。 */
        internal fun blockedMessageOf(throwable: Throwable): String? {
            var current: Throwable? = throwable
            var depth = 0
            while (current != null && depth < 8) {
                if (current is DatabaseBlockedException) return current.message
                current = current.cause
                depth++
            }
            return null
        }

        /**
         * 取走后台崩溃的待展示报告并组装错误页 Intent；无待展示报告返回 null。
         * 只在用户下次主动打开应用（MainActivity.onCreate）时调用，取走即清除，
         * 避免每次启动重复弹。resetCrashState 不清 pending，防止 10 秒延时复位把报告抹掉。
         */
        fun takePendingCrashIntent(context: android.content.Context): Intent? {
            val prefs = context.getSharedPreferences(CRASH_PREFS, android.content.Context.MODE_PRIVATE)
            val stack = prefs.getString(KEY_PENDING_STACK, null) ?: return null
            val intent = Intent(context, CrashActivity::class.java).apply {
                putExtra(CrashActivity.EXTRA_THREAD_NAME, prefs.getString(KEY_PENDING_THREAD, null) ?: "unknown")
                putExtra(CrashActivity.EXTRA_STACK, stack)
                putExtra(CrashActivity.EXTRA_SCREEN, prefs.getString(KEY_PENDING_SCREEN, null))
                putExtra(CrashActivity.EXTRA_WORKSPACE_MODE, prefs.getString(KEY_PENDING_MODE, null))
                putExtra(CrashActivity.EXTRA_MEMORY, prefs.getString(KEY_PENDING_MEMORY, null))
                putExtra(CrashActivity.EXTRA_BLOCKED_MESSAGE, prefs.getString(KEY_PENDING_BLOCKED, null))
            }
            prefs.edit()
                .remove(KEY_PENDING_THREAD).remove(KEY_PENDING_STACK)
                .remove(KEY_PENDING_SCREEN).remove(KEY_PENDING_MODE)
                .remove(KEY_PENDING_MEMORY).remove(KEY_PENDING_BLOCKED)
                .commit()
            return intent
        }

        /** 重置崩溃状态（主进程健康运行或用户主动从错误页重启时调用）。 */
        fun resetCrashState(context: android.content.Context) {
            context.getSharedPreferences(CRASH_PREFS, android.content.Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_CRASH_UI_SHOWING)
                .remove(KEY_CRASH_COUNT)
                .remove(KEY_LAST_CRASH_TIME)
                .apply()
        }

        /** 向后兼容的旧别名，保留供外部调用。 */
        fun resetCrashUiFlag(context: android.content.Context) {
            resetCrashState(context)
        }

        /** 兼容获取当前进程名。 */
        fun getProcessNameCompat(context: android.content.Context): String {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                // Shizuku 的 shell 进程里 ActivityThread 不是常规初始化，这里可能为 null 或抛异常。
                runCatching { Application.getProcessName() }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { return it }
            }
            return runCatching {
                val cmdline = java.io.File("/proc/self/cmdline")
                if (cmdline.exists()) {
                    cmdline.readText().trim().trim { it <= ' ' || it == '\u0000' }
                } else null
            }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: runCatching {
                    val activityThread = Class.forName("android.app.ActivityThread")
                    val method = activityThread.getMethod("currentProcessName")
                    method.invoke(null) as? String
                }.getOrNull()
                ?: context.packageName
        }

        /** 判断当前进程是否为专门渲染崩溃错误页的子进程。 */
        fun isCrashProcess(context: android.content.Context): Boolean =
            getProcessNameCompat(context).endsWith(":crash")

        /** Shizuku UserService 进程名后缀，与 ShizukuManager 的 processNameSuffix 一致。 */
        private const val SHIZUKU_USER_SERVICE_SUFFIX = ":shizuku_shell"

        /** 判断当前进程是否为 Shizuku 拉起 UserService 的 shell 进程。 */
        fun isShizukuUserServiceProcess(context: Context): Boolean {
            if (getProcessNameCompat(context).endsWith(SHIZUKU_USER_SERVICE_SUFFIX)) return true
            // 该进程由 app_process 启动，进程名可能只体现在 cmdline 里。
            return runCatching { File("/proc/self/cmdline").readText() }
                .getOrDefault("")
                .contains(SHIZUKU_USER_SERVICE_SUFFIX)
        }

        /** 采集当前进程堆与 PSS 内存摘要，供崩溃上报及生命周期销毁排查复用。 */
        fun collectMemorySummary(context: Context): String = runCatching {
            val runtime = Runtime.getRuntime()
            val maxMb = runtime.maxMemory() / 1024 / 1024
            val usedMb = (runtime.totalMemory() - runtime.freeMemory()) / 1024 / 1024
            val am = context.getSystemService(ACTIVITY_SERVICE) as ActivityManager
            val pssMb = runCatching {
                am.getProcessMemoryInfo(intArrayOf(Process.myPid())).firstOrNull()?.totalPss?.toLong()?.div(1024)
            }.getOrNull()
            buildString {
                append("heap ").append(usedMb).append('/').append(maxMb).append("MB")
                if (pssMb != null) append(", PSS ").append(pssMb).append("MB")
                append(", memoryClass ").append(am.memoryClass).append("MB")
                append(", lowRam ").append(am.isLowRamDevice)
            }
        }.getOrDefault("unavailable")
    }

    override fun attachBaseContext(base: android.content.Context) {
        if (isShizukuUserServiceProcess(base)) {
            // Shizuku 的 UserService 进程（shell 侧 app_process）没有主 Looper，也写不了应用私有目录，
            // 这里任何一步初始化抛异常都会让进程直接退出，客户端只表现为「绑定 Shizuku 服务超时」。
            super.attachBaseContext(base)
            return
        }
        // 最早入口：在任何 Hilt 注入/业务初始化之前就绪日志与崩溃落盘。
        // 启动早期（如 Hilt 注入链实例化 @Singleton 工具）的崩溃若发生在 FileLogger 初始化之前
        // 会不留任何痕迹，故把日志与全局崩溃处理器提到 attachBaseContext 最前。
        FileLogger.init(base)
        AILogger.init(base)
        com.hulicode.core.util.JankLogger.init(base)
        installCrashHandler()
        // 全局协程处理器 ServiceLoader 自检：注册缺失/损坏时置缺失兜底，
        // 否则 viewModelScope 等作用域的后台异常会直达崩溃处理器杀进程。
        // :crash 进程保持轻量不自检（其崩溃一律交回系统，见 installCrashHandler）。
        if (!isCrashProcess(base)) {
            GlobalCoroutineHandlerGuard.installAndVerify()
            registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: android.app.Activity) {
                    resumedActivityCount++
                }
                override fun onActivityPaused(activity: android.app.Activity) {
                    resumedActivityCount = (resumedActivityCount - 1).coerceAtLeast(0)
                }
                override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {}
                override fun onActivityStarted(activity: android.app.Activity) {}
                override fun onActivityStopped(activity: android.app.Activity) {}
                override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
                override fun onActivityDestroyed(activity: android.app.Activity) {}
            })
        }
        // 全局代理入口：必须在任何 Hilt 注入 / OkHttpClient 构建之前设置，
        // 使 App 侧全部 HTTP 链路（对话、MCP、更新检查等）按需走全局/提供商代理。
        // 用 base 而非下文才定义的局部 context：attachBaseContext 阶段 base 即合法 Context。
        AppProxy.applyGlobal(base) { ProxySettingsRepository.readConfig(it) }
        val tag = base.getSharedPreferences(LANG_PREFS, android.content.Context.MODE_PRIVATE)
            .getString(LANG_KEY, null)
        val context = if (tag.isNullOrBlank()) {
            base
        } else {
            val config = android.content.res.Configuration(base.resources.configuration)
            config.setLocale(java.util.Locale.forLanguageTag(tag))
            base.createConfigurationContext(config)
        }
        super.attachBaseContext(context)
    }

    /** Hilt 字段注入：在 [onCreate] 的 super 调用后即可用。 */
    @Inject
    lateinit var logSettings: LogSettingsRepository

    /** 后台保活开关持久化。 */
    @Inject
    lateinit var keepaliveSettings: KeepaliveSettingsRepository

    /** WorkManager Worker 工厂：使 @HiltWorker（KeepaliveWorker）能注入依赖。 */
    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    /** MCP 生命周期总管：启动即连接已配置的远程 server。 */
    @Inject
    lateinit var mcpManager: McpManager

    /** 插件 AI 工具注册器：启动即把生效插件声明的工具同步进 ToolRegistry。 */
    @Inject
    lateinit var pluginToolManager: PluginToolManager

    /** 插件启动 hook：派发 app.started，拉起声明该事件的插件进程。 */
    @Inject
    lateinit var pluginHookDispatcher: PluginHookDispatcher

    @Inject
    lateinit var pluginObservations: PluginObservationEvents

    @Inject
    lateinit var sessionUseCase: com.hulicode.feature.agent.domain.session.SessionUseCase

    /** MCP 配置仓库：启动即监听 mcp.json 外部直接编辑，改动数秒内刷新列表并触发重连。 */
    @Inject
    lateinit var mcpConfigRepository: com.hulicode.feature.agent.domain.mcp.McpConfigRepository

    /** 工具授权规则仓库：启动即监听 permissions.json 外部直接编辑，改动数秒内刷新规则。 */
    @Inject
    lateinit var permissionRulesRepository: com.hulicode.feature.agent.domain.permission.PermissionRulesRepository

    /** 技能配置仓库：启动即监听技能目录与 skills.json 外部变更，改动数秒内刷新技能列表。 */
    @Inject
    lateinit var skillConfigRepository: com.hulicode.feature.agent.domain.skill.SkillConfigRepository

    /** 旧 Room git 凭据一次性迁移器：启动即把旧表数据写入 git-credentials 文件后删表（真源已迁到文件）。 */
    @Inject
    lateinit var legacyCredentialMigrator: com.hulicode.feature.credentials.data.LegacyCredentialMigrator

    /** 敏感字段加密迁移器：启动即把历史明文的 API Key/密码/私钥文件加密回写（幂等）。 */
    @Inject
    lateinit var secretEncryptionMigrator: com.hulicode.feature.settings.data.SecretEncryptionMigrator

    /** git 凭据仓库：启动即把旧版明文凭据文件迁移为编码格式。 */
    @Inject
    lateinit var fileCredentialRepository: com.hulicode.feature.credentials.data.repository.FileCredentialRepository

    /** GitHub 加速镜像配置：启动即把旧的两处镜像设置合并为唯一配置。 */
    @Inject
    lateinit var githubMirrorSettingsRepository: com.hulicode.feature.settings.data.repository.GitHubMirrorSettingsRepository

    /** 通用偏好仓库：启动即清理账号体系删除后 general_prefs 里的孤儿键。 */
    @Inject
    lateinit var generalSettingsRepository: com.hulicode.feature.settings.data.repository.GeneralSettingsRepository

    /** 三端 git 缺凭据的统一弹窗桥：监听容器内 credential helper 经文件 IPC 发来的未登录请求，
     *  暴露 StateFlow 供全局弹窗回填后回喂 git。必须在主线程启动（FileObserver 绑定主 Looper）。 */
    @Inject
    lateinit var credentialRequestBridge: com.hulicode.feature.credentials.data.CredentialRequestBridge

    /** 凭证审批后台通知：Git/通用凭证弹窗在后台时发系统通知。 */
    @Inject
    lateinit var credentialApprovalNotificationManager: com.hulicode.feature.credentials.presentation.notification.CredentialApprovalNotificationManager

    /** 执行模式仓库（本地 PRoot / 远程 SSH）。 */
    @Inject
    lateinit var executionModeRepository: com.hulicode.feature.execution.domain.ExecutionModeStore

    @Inject
    lateinit var containerSettingsRepository: com.hulicode.feature.execution.domain.ContainerSettings

    /** 应用语言偏好仓库：持久化用户选择的语言，供 attachBaseContext 同步读取。 */
    @Inject
    lateinit var languageSettings: LanguageSettingsRepository

    /** 执行模式同步缓存：启动时从 DataStore 读首帧注入 DI。 */
    @Inject
    lateinit var executionModeHolder: com.hulicode.feature.execution.domain.ExecutionModeHolder

    /** 全局执行后端注册表：维护内置与插件动态注册的执行后端及当前激活项。 */
    @Inject
    lateinit var executionBackendRegistry: ExecutionBackendRegistry

    /** 插件执行后端注册器：负责将已激活插件声明的执行后端同步到注册表。 */
    @Inject
    lateinit var pluginExecutionBackendRegistrar: PluginExecutionBackendRegistrar

    @Inject
    lateinit var executionBackendSwitchCoordinator: ExecutionBackendSwitchCoordinator

    /** 插件工作流注册器：负责将已激活插件声明的工作流同步到注册表。 */
    @Inject
    lateinit var pluginWorkflowRegistrar: PluginWorkflowRegistrar

    /** 插件外部会话服务：负责同步已激活插件声明的外部会话源到内存存储。 */
    @Inject
    lateinit var externalSessionService: com.hulicode.feature.plugin.runtime.ExternalSessionService

    /** 插件管理器：用于监听插件启停、安装与卸载变化并同步执行后端。 */
    @Inject
    lateinit var pluginManager: PluginManager

    /** 本地 LSP 会话编排：低内存时才解析；正常会话生命周期由编辑器持有。 */
    @Inject
    lateinit var lspCoordinator: dagger.Lazy<LspCoordinator>

    /** 远程 SSH 连接管理器：远程模式下启动即用配置建立连接。 */
    @Inject
    lateinit var remoteSshConnection: com.hulicode.feature.execution.domain.RemoteSshConnection

    /** 全局网络可用性监听：网络恢复/切换链路时驱动即时重连。 */
    @Inject
    lateinit var networkConnectivityObserver: com.hulicode.core.net.NetworkConnectivityObserver

    @Inject
    lateinit var remoteTerminalSessionManager: com.hulicode.feature.terminal.domain.RemoteTerminalSessionManager

    /** 当前激活 profile 的连接配置解析器：连接/profile/模式变化时驱动重连。 */
    @Inject
    lateinit var activeRemoteConnectionResolver: com.hulicode.feature.execution.domain.ActiveRemoteConnectionResolver

    /** 工作区仓库：SSH 重连成功后重新加载工作区。 */
    @Inject
    lateinit var workspaceRepository: com.hulicode.feature.workspace.domain.repository.WorkspaceRepository

    /** 连接与同步仓库：注入以在启动早期创建 @Singleton 实例，其内部跟随当前工作区自动连接/断开挂载。 */
    @Inject
    lateinit var remoteRepository: com.hulicode.feature.workspace.domain.repository.RemoteRepository

    /** 模型元数据服务：启动即异步从本仓库拉取模型目录（12h 缓存，失败静默，兜底内置数据）。 */
    @Inject
    lateinit var modelMetadataService: ModelMetadataService

    /** 可下载镜像目录：启动即异步从仓库 data 分支拉取最新版本清单（12h 缓存，失败静默，兜底内置 assets）。 */
    @Inject
    lateinit var containerImageCatalog: com.hulicode.feature.execution.domain.ContainerImageCatalog

    /** 提供商级代理注册表：启动即构建 provider→代理 索引，供 AppProxy 按 target host 分派。 */
    @Inject
    lateinit var providerProxyRegistry: com.hulicode.feature.settings.data.repository.ProviderProxyRegistry

    /** 进程级 AI 执行器：启动即接管运行态与订阅，Activity 被回收后任务继续。 */
    @Inject
    lateinit var agentRunManager: com.hulicode.feature.agent.presentation.run.AgentRunManager

    /** 原生 QQ / 微信桥接：启动时恢复已启用的机器人账号。 */
    @Inject
    lateinit var imBridgeManager: com.hulicode.feature.imbridge.runtime.ImBridgeManager

    /** 长驻作用域：持续把持久化的日志等级同步到 FileLogger。 */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
    private val sshKeepaliveLock = Any()
    @Volatile
    private var sshKeepaliveHeld = false

    override fun onCreate() {
        if (isCrashProcess(this)) {
            // 崩溃错误页运行在独立 :crash 进程中。
            // 坚决不执行 super.onCreate()（避免触发 Hilt 的 @Inject 字段注入与隐式业务类加载），
            // 也坚决不启动主进程业务协程、数据库访问或常驻服务，使错误页拥有纯净轻量的渲染环境。
            return
        }
        if (isShizukuUserServiceProcess(this)) {
            // Shizuku 在 shell（uid 2000）进程里实例化本 Application 后才拉起 UserService。
            // 该进程没有主 Looper、也访问不到应用私有目录，跑完整初始化会直接把 UserService 弄挂，
            // 客户端只表现为「绑定 Shizuku 服务超时」。UserService 自身只用 ProcessBuilder，不需要这些初始化。
            return
        }
        super.onCreate()
        listOf(
            AgentRuntimeInitStep(),
            CrashReportInitStep(appScope, CRASH_PREFS, KEY_LAST_CRASH_TIME, CRASH_RESET_WINDOW_MS),
            ProxyInitStep(),
            BouncyCastleInitStep(appScope),
            NotificationInitStep(),
            CredentialBridgeInitStep(),
            BuiltinAssetsInitStep(appScope),
            DataMigrationInitStep(appScope),
            RemoteCatalogInitStep(appScope),
            LogSettingsInitStep(appScope),
            ExecutionBackendInitStep(appScope),
            RemoteSshInitStep(appScope),
            KeepaliveInitStep(appScope),
            PluginWarmupInitStep(appScope),
            ImBridgeInitStep(),
            PermissionRulesInitStep(appScope),
            WorkspaceModeInitStep(appScope),
            CrashStateResetStep(appScope),
        ).forEach { step ->
            // 单步同步抛错只记日志不拖垮整个启动（避免崩溃循环靠熔断兜底）。
            try {
                step.execute(this)
            } catch (e: Exception) {
                FileLogger.e(TAG, "初始化步骤失败: ${step.javaClass.simpleName}", e)
            }
        }
        // 语言切换由 MainActivity 的 attachBaseContext + recreate() 统一管理。
        // MainActivity 继承 ComponentActivity（非 AppCompatActivity），
        // AppCompatDelegate.setApplicationLocales 的自动 recreate 不生效，
        // 且两者同时设置 locale 会竞争导致偶发语言错乱。
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (isCrashProcess(this)) return
        val lowMemoryPressure = level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level in ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW..ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        val uiHidden = level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        if (!lowMemoryPressure && !uiHidden) return

        PluginWebViewCache.trimIdle()
        PluginWebViewFactory.clearResourceCache()
        ThumbnailCache.trim(clearAll = lowMemoryPressure)
        trimLatexBitmapMemoryCache(clearAll = lowMemoryPressure)
        trimSponsorImageMemoryCache(clearAll = lowMemoryPressure)
        if (lowMemoryPressure) {
            lspCoordinator.get().onLowMemory()
            FileLogger.i(TAG, "onTrimMemory level=$level, mem=${collectMemorySummary(this)}")
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (isCrashProcess(this)) return
        PluginWebViewCache.trimIdle()
        PluginWebViewFactory.clearResourceCache()
        ThumbnailCache.trim(clearAll = true)
        trimLatexBitmapMemoryCache(clearAll = true)
        trimSponsorImageMemoryCache(clearAll = true)
        lspCoordinator.get().onLowMemory()
        FileLogger.i(TAG, "onLowMemory, mem=${collectMemorySummary(this)}")
    }

    /** 根据当前 SSH 连接态同步保活会话计数；后台重连被系统限制时保留未持有态，待回到前台补登记。 */
    internal fun syncSshKeepalive() {
        // 已配置且未显式断开就持有前台保活，包括断线重连的 CONNECTING/
        // DISCONNECTED/FAILED 期间：此前一断开就释放，退后台时监督协程的
        // 自动重连失去前台服务守护，被厂商冻结/杀进程后迟迟连不回来。
        // 显式断开（换服、切本地容器）才释放。
        val connected = remoteSshConnection.wantsKeepalive
        synchronized(sshKeepaliveLock) {
            if (connected && !sshKeepaliveHeld) {
                if (TerminalKeepaliveService.startSession(this, TerminalKeepaliveService.OWNER_SSH)) {
                    sshKeepaliveHeld = true
                }
            } else if (!connected && sshKeepaliveHeld) {
                TerminalKeepaliveService.stopSession(this, TerminalKeepaliveService.OWNER_SSH)
                sshKeepaliveHeld = false
            }
        }
    }

    /** HiltWorkerFactory：@HiltWorker 的 Worker 经此工厂创建，才能注入 Repository。 */
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    /**
     * 捕获未处理异常：落盘后拉起全屏错误页（展示崩溃详情、支持复制），
     * 随即杀掉进程让系统重启并恢复错误页。
     *
     * 必须杀进程：主线程崩溃后其 Looper 已死，不杀进程则错误页窗口虽出现
     * 但 onCreate 永不执行（白屏），最终被系统当 ANR 杀掉。杀掉后 AMS 检测到
     * 进程死在 Activity 创建途中，会自动重启进程并恢复 CrashActivity，
     * 新进程主线程健康，错误页才能正常渲染。
     *
     * 防递归：错误页自身崩溃时落盘标志仍在，直接交回系统默认处理器，避免无限重启。
     */
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val isCrash = isCrashProcess(this)
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            // Android 全局协程路径会把已被 AppCoroutineExceptionHandler 隔离的
            // 后台普通 Exception 再转发到这里；识别命中只记日志、不杀进程
            // （线程池会补新线程）。主线程/Error 不在此列，照常走崩溃页。
            // ServiceLoader 注册缺失时由 GlobalCoroutineHandlerGuard 兜底识别。
            if (GlobalCoroutineHandlerGuard.consumeIfIsolated(
                    throwable,
                    isMainThread = thread === android.os.Looper.getMainLooper()?.thread
                )
            ) {
                runCatching {
                    FileLogger.e("CRASH", "后台协程异常已隔离，不杀进程（线程 ${thread.name}）", throwable)
                }
                return@setDefaultUncaughtExceptionHandler
            }
            val processName = getProcessNameCompat(this)
            // 处理器自身 fail-safe：OOM/磁盘满时日志失败不能逃出处理器，
            // 否则 killProcess 与错误页都到不了，进程僵死无痕。
            runCatching { FileLogger.e("CRASH", "线程 ${thread.name} 未捕获异常 (进程=$processName)", throwable) }
            runCatching { FileLogger.flushSync() }

            // 1. 若 :crash 进程自身发生异常：交回系统默认处理器并彻底退出，绝不二次拉起错误页
            if (isCrash) {
                FileLogger.e(TAG, "崩溃错误页进程发生异常，强制终止进程，避免递归")
                previous?.uncaughtException(thread, throwable)
                Process.killProcess(Process.myPid())
                return@setDefaultUncaughtExceptionHandler
            }

            // 2. 主进程崩溃：检查崩溃频次与状态，防止死循环无限拉起
            val prefs = getSharedPreferences(CRASH_PREFS, MODE_PRIVATE)
            val isUiShowing = prefs.getBoolean(KEY_CRASH_UI_SHOWING, false)
            val lastCrashTime = prefs.getLong(KEY_LAST_CRASH_TIME, 0L)
            val now = System.currentTimeMillis()
            val recentCrashCount = if (now - lastCrashTime < CRASH_RESET_WINDOW_MS) {
                prefs.getInt(KEY_CRASH_COUNT, 0) + 1
            } else {
                1
            }
            // commit 同步落盘：紧接着 killProcess，apply 异步写可能根本没落盘，熔断计数不可靠。
            prefs.edit()
                .putLong(KEY_LAST_CRASH_TIME, now)
                .putInt(KEY_CRASH_COUNT, recentCrashCount)
                .commit()

            // 后台崩溃：只落盘待展示报告后退出，绝不 startActivity 把应用拽回前台。
            // 用户下次主动打开时 MainActivity 取走报告展示错误页。
            if (resumedActivityCount <= 0) {
                runCatching {
                    prefs.edit()
                        .putString(KEY_PENDING_THREAD, thread.name)
                        .putString(KEY_PENDING_STACK, stackTraceOf(throwable))
                        .putString(KEY_PENDING_SCREEN, currentRoute)
                        .putString(KEY_PENDING_MODE, currentWorkspaceMode)
                        .putString(KEY_PENDING_MEMORY, memorySummary())
                        .putString(KEY_PENDING_BLOCKED, blockedMessageOf(throwable))
                        .commit()
                }
                Process.killProcess(Process.myPid())
                return@setDefaultUncaughtExceptionHandler
            }

            // 熔断保护：错误页正在展示又发生崩溃，或短时间内连续崩溃达到阈值
            if (isUiShowing || recentCrashCount >= MAX_CONSECUTIVE_CRASHES) {
                FileLogger.e(TAG, "触发崩溃熔断保护 (isUiShowing=$isUiShowing, count=$recentCrashCount)，终止自启交由系统处理")
                previous?.uncaughtException(thread, throwable)
                Process.killProcess(Process.myPid())
                return@setDefaultUncaughtExceptionHandler
            }

            prefs.edit().putBoolean(KEY_CRASH_UI_SHOWING, true).commit()
            try {
                startActivity(
                    Intent(this, CrashActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                        putExtra(CrashActivity.EXTRA_THREAD_NAME, thread.name)
                        putExtra(CrashActivity.EXTRA_STACK, stackTraceOf(throwable))
                        putExtra(CrashActivity.EXTRA_SCREEN, currentRoute)
                        putExtra(CrashActivity.EXTRA_WORKSPACE_MODE, currentWorkspaceMode)
                        putExtra(CrashActivity.EXTRA_MEMORY, memorySummary())
                        putExtra(CrashActivity.EXTRA_BLOCKED_MESSAGE, blockedMessageOf(throwable))
                    }
                )
            } catch (t: Throwable) {
                // 错误页启动失败（如系统限制）：交回默认处理器，不让崩溃被吞掉
                FileLogger.e(TAG, "启动崩溃错误页失败", t)
                runCatching { prefs.edit().remove(KEY_CRASH_UI_SHOWING).commit() }
                runCatching { previous?.uncaughtException(thread, throwable) }
                Process.killProcess(Process.myPid())
                return@setDefaultUncaughtExceptionHandler
            }
            Process.killProcess(Process.myPid())
        }
    }

    /**
     * 崩溃进程的内存快照，随报告带出。必须在主进程采集——错误页跑在 :crash 独立进程，
     * 在那里读到的只是汇报进程的堆，对定位 OOM 无意义。
     */
    private fun memorySummary(): String = collectMemorySummary(this)

    private fun stackTraceOf(throwable: Throwable): String {
        val sw = java.io.StringWriter()
        throwable.printStackTrace(java.io.PrintWriter(sw))
        // 异常 message 可能含带密钥的 URL/参数：进 Intent/剪贴板前先脱敏（与 FileLogger 同口径）。
        val text = LogRedactor.redact(sw.toString())
        return if (text.length > MAX_CRASH_STACK_CHARS) {
            text.take(MAX_CRASH_STACK_CHARS) + "\n...[truncated]"
        } else {
            text
        }
    }
}
