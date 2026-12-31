package com.hulicode.init

import com.hulicode.AIEditorApp
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.execution.domain.BuiltinDocsSync
import com.hulicode.feature.execution.domain.ExecutionBackendRegistry
import com.hulicode.feature.execution.domain.RemoteSshConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 监督内置远程 SSH 连接，并在连接后同步内置文档与 assets。 */
class RemoteSshInitStep(private val appScope: CoroutineScope) : AppInitStep {

    private val docsSnapshotMutex = Mutex()
    private var docsSnapshot: BuiltinDocsSync.Snapshot? = null
    private val docsSyncLock = Any()
    private var docsSyncJob: Job? = null
    private var docsSyncTarget: RemoteSshConnection.DocsSyncTarget? = null

    override fun execute(app: AIEditorApp) {
        // 仅内置远程 SSH 后端需要监督 SSH 连接并在连接后同步内置文档与 assets；
        // 其余后端（本地 PRoot 或插件执行后端）停掉 SSH 监督并断开残留连接。
        appScope.launch {
            BouncyCastleInitStep.awaitReady()
            combine(
                app.activeRemoteConnectionResolver.activeConfigFlow,
                app.executionBackendRegistry.activeBackend.map {
                    it.id == ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID
                }.distinctUntilChanged(),
                app.containerSettingsRepository.activeProfileIdFlow
            ) { config, isRemoteSsh, profileId -> Triple(config, isRemoteSsh, profileId) }
                // 启动期 DataStore 多路重复发射同值时不要 collectLatest 取消
                // 正在进行的建连：此前重复发射会把首次自动连接取消掉，
                // 首页停在「未连接」且无人再触发。
                .distinctUntilChanged()
                .collectLatest { (config, isRemoteSsh, profileId) ->
                    if (!isRemoteSsh) {
                        cancelDocsSync()
                        app.remoteSshConnection.stopSupervisor()
                        app.remoteTerminalSessionManager.tabs.value.map { it.id }.forEach {
                            app.remoteTerminalSessionManager.closeTab(it)
                        }
                        withContext(Dispatchers.IO) { app.remoteSshConnection.disconnect() }
                        return@collectLatest
                    }
                    // 实例身份只用持久配置 id（容器 profile id）：此前拼 host/port/
                    // 账号/远程路径，改任一连接参数身份就变，旧会话被列表过滤看似
                    // 消失。配置未就绪时也用同一 id，就绪后不换身份、不孤立会话；
                    // 旧身份会话由 SessionCoordinator 进入工作区时批量迁移。
                    val remoteIdentity = profileId
                    // 仅配置真变化才刷新实例并断开旧连接。实例 ID 不一致可能只是
                    // 激活后端切换滞后/同步中，此时断开 SSH 会把正在跑的任务打断；
                    // 下面的 updateBuiltinInstance 会把实例对齐，无需断连。
                    if (config != app.remoteSshConnection.config) {
                        if (app.remoteSshConnection.config != null) {
                            app.executionBackendSwitchCoordinator.cleanup(app.executionBackendRegistry.currentBackend())
                            app.executionBackendRegistry.refreshBuiltinInstance(
                                ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID
                            )
                        }
                        cancelDocsSync()
                        app.remoteSshConnection.stopSupervisor()
                        withContext(Dispatchers.IO) { app.remoteSshConnection.disconnect() }
                    }
                    app.executionBackendRegistry.updateBuiltinInstance(
                        ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID,
                        remoteIdentity
                    )
                    if (config == null) {
                        // 已选远程 SSH 但解析不出连接配置（通道被删/未绑定）：
                        // 明确记日志，首页卡会显示未连接可点重试/去配置。
                        FileLogger.w(AIEditorApp.TAG, "远程 SSH 未解析到连接配置，跳过自动连接 profile=$profileId")
                        cancelDocsSync()
                        return@collectLatest
                    }
                    if (!app.remoteSshConnection.isConnected()) cancelDocsSync()
                    app.remoteSshConnection.startSupervisor(appScope) {
                        if (app.executionBackendRegistry.currentBackend().id != ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID) {
                            return@startSupervisor
                        }
                        runCatching { app.workspaceRepository.refreshAvailability() }
                            .onFailure { FileLogger.w(AIEditorApp.TAG, "SSH 重连后刷新工作区失败", it) }
                        syncDocsToRemote(app)
                        releaseBuiltinAssetsToRemote(app)
                    }
                    if (config == app.remoteSshConnection.config && app.remoteSshConnection.isConnected()) {
                        syncDocsToRemote(app)
                        return@collectLatest
                    }
                    runCatching {
                        app.remoteSshConnection.connect(config)
                        // 连接成功后同步内置文档到远程 ~/.hulicode/docs/，供 AI 查阅。
                        syncDocsToRemote(app)
                        releaseBuiltinAssetsToRemote(app)
                    }.onFailure { FileLogger.e(AIEditorApp.TAG, "SSH 连接失败，将在首次命令时重试", it) }
                }
        }
    }

    private fun syncDocsToRemote(app: AIEditorApp) {
        val target = app.remoteSshConnection.captureDocsSyncTarget() ?: return
        synchronized(docsSyncLock) {
            if (docsSyncJob?.isActive == true && docsSyncTarget?.sameConnection(target) == true) return
            docsSyncJob?.cancel()
            docsSyncTarget = target
            docsSyncJob = appScope.launch {
                try {
                    val snapshot = cachedDocsSnapshot(app)
                    if (app.executionBackendRegistry.currentBackend().id == ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID) {
                        app.remoteSshConnection.uploadDocs(snapshot, target)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    FileLogger.w(AIEditorApp.TAG, "同步内置文档到远程失败", error)
                }
            }
        }
    }

    private fun cancelDocsSync() {
        synchronized(docsSyncLock) {
            docsSyncJob?.cancel()
            docsSyncTarget = null
        }
    }

    private suspend fun cachedDocsSnapshot(app: AIEditorApp): BuiltinDocsSync.Snapshot = withContext(Dispatchers.IO) {
        docsSnapshotMutex.withLock {
            docsSnapshot ?: run {
                val docs = linkedMapOf<String, String>()
                collectAssetDocs(app, "docs", "", docs)
                BuiltinDocsSync.snapshot(docs).also { docsSnapshot = it }
            }
        }
    }

    /**
     * 释放内置子代理定义（Explore）与面板示例脚本到远程 `~/.hulicode/agents`、`~/.hulicode/scripts`。
     * 远程模式下全局 agents/scripts 以远端为准，内置默认需在远端存在才能开箱即用；仅补齐缺失、不覆盖用户修改。
     */
    private suspend fun releaseBuiltinAssetsToRemote(app: AIEditorApp) {
        app.remoteSshConnection.uploadBuiltinFiles("agents", collectAssetBytes(app, "agents"))
        app.remoteSshConnection.uploadBuiltinFiles("scripts", collectAssetBytes(app, "hulicode/scripts"), executable = true)
        // 内置技能（软件控制 + Google Android 官方技能）与 App 版本绑定：
        // 每次连接递归覆盖（含 references/），确保新版工具能力对 AI 可见。
        for (skill in com.hulicode.feature.execution.domain.ContainerInstaller.BUILTIN_SKILLS) {
            app.remoteSshConnection.uploadBuiltinFiles(
                "skills/$skill",
                collectAssetBytesRecursive(app, "skills/$skill"),
                overwrite = true
            )
        }
    }

    /** 收集 assets 目录下的扁平文件（name → 字节）。目录项会被跳过。 */
    private fun collectAssetBytes(app: AIEditorApp, assetDir: String): Map<String, ByteArray> {
        val out = linkedMapOf<String, ByteArray>()
        app.assets.list(assetDir)?.forEach { entry ->
            runCatching { app.assets.open("$assetDir/$entry").use { out[entry] = it.readBytes() } }
                .onFailure { FileLogger.w(AIEditorApp.TAG, "读取内置资源失败: $assetDir/$entry", it) }
        }
        return out
    }

    /** 递归收集 assets 目录下全部文件，key 为相对路径（如 references/guide.md）。 */
    private fun collectAssetBytesRecursive(
        app: AIEditorApp,
        assetDir: String,
        relativePrefix: String = ""
    ): Map<String, ByteArray> {
        val out = linkedMapOf<String, ByteArray>()
        app.assets.list(assetDir)?.forEach { entry ->
            val assetPath = "$assetDir/$entry"
            val relativePath = if (relativePrefix.isEmpty()) entry else "$relativePrefix/$entry"
            runCatching { app.assets.open(assetPath).use { out[relativePath] = it.readBytes() } }
                .onFailure { out.putAll(collectAssetBytesRecursive(app, assetPath, relativePath)) }
        }
        return out
    }

    /** 递归收集 assets 文档，key 为相对 docs/ 的路径（如 guide/terminal.md）。 */
    private fun collectAssetDocs(app: AIEditorApp, assetDir: String, relativePrefix: String, out: MutableMap<String, String>) {
        val entries = app.assets.list(assetDir) ?: return
        for (entry in entries) {
            val assetPath = "$assetDir/$entry"
            val relativePath = if (relativePrefix.isEmpty()) entry else "$relativePrefix/$entry"
            if (entry.endsWith(".md")) {
                out[relativePath] = app.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else {
                collectAssetDocs(app, assetPath, relativePath, out)
            }
        }
    }
}
