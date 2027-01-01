package com.hulicode.feature.plugin.runtime

import android.content.Context
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.execution.domain.ExecutionBackendRegistry
import com.hulicode.feature.agent.domain.tool.ToolRegistry
import com.hulicode.feature.plugin.domain.InstalledPlugin
import com.hulicode.feature.plugin.domain.PluginManager
import com.hulicode.feature.plugin.overlay.PluginOverlayManager
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 把生效插件声明的 AI 工具同步进 [ToolRegistry]。
 *
 * 插件在设备支持 JavaScriptEngine 时才注册工具；停用、撤权、卸载或内容损坏时移除对应工具。
 * 名字由 [PluginToolAdapter] 命名空间化，不会覆盖内置工具或其他插件。
 */
@Singleton
class PluginToolManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val pluginManager: PluginManager,
    private val toolRegistry: ToolRegistry,
    private val runtime: PluginRuntimeManager,
    private val terminalRunner: PluginTerminalRunner,
    private val modelService: PluginModelService,
    private val overlayManager: PluginOverlayManager,
    private val executionBackendRegistry: ExecutionBackendRegistry,
    private val workspaceRepository: WorkspaceRepository
) {
    private val started = AtomicBoolean(false)
    private val registeredLock = Any()
    private val registeredNames = mutableSetOf<String>()
    private var activePluginRevisions = emptyMap<String, InstallRevision>()

    private data class InstallRevision(
        val version: String,
        val installedAt: Long,
        val archiveSha256: String,
        val installRevision: String?
    )

    fun start(scope: CoroutineScope) {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            try {
                withContext(Dispatchers.IO) { pluginManager.ensureLoaded() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                FileLogger.e(TAG, "加载插件列表失败，继续监听插件变化", e)
            }
            pluginManager.plugins.collect { plugins ->
                runCatching { sync(plugins) }
                    .onFailure { FileLogger.e(TAG, "同步插件 AI 工具失败", it) }
            }
        }
    }

    private fun sync(plugins: List<InstalledPlugin>) {
        val activePlugins = plugins.filter { it.isActive }
        val desired = activePlugins
            .flatMap { plugin ->
                val manifest = plugin.manifest ?: return@flatMap emptyList()
                plugin.content.runtime ?: return@flatMap emptyList()
                val pluginName = manifest.name.resolve(Locale.getDefault().toLanguageTag())
                plugin.content.tools
                    .map { tool ->
                        PluginToolAdapter(
                            context = context,
                            pluginId = plugin.id,
                            pluginName = pluginName,
                            pluginVersion = plugin.record.version,
                            tool = tool,
                            runtime = runtime,
                            isStillAuthorized = { isAuthorized(plugin.id) },
                            isForegroundBinding = { binding ->
                                // 插件工具没有自己的项目参数，只在绑定的工作区/后端仍是前台上下文时执行，
                                // 否则宿主侧（tools.execute 等）会落到用户当前打开的另一个项目。
                                val backend = executionBackendRegistry.currentBackend()
                                val current = workspaceRepository.current.value
                                binding.workspace != null && binding.instanceId == backend.instanceId &&
                                    current?.ref == binding.workspace.ref
                            }
                        )
                    }
            }
            .distinctBy { it.name }

        val currentRevisions = activePlugins.associate { plugin ->
            plugin.id to InstallRevision(
                version = plugin.record.version,
                installedAt = plugin.record.installedAt,
                archiveSha256 = plugin.record.archiveSha256,
                installRevision = plugin.record.installRevision
            )
        }
        // 每插件/每步隔离：一个插件关闭失败不阻止其余插件与工具注册同步。
        fun step(pluginId: String, label: String, block: () -> Unit) {
            runCatching(block)
                .onFailure { FileLogger.w(TAG, "同步插件工具步骤失败: $pluginId/$label", it) }
        }
        (activePluginRevisions.keys - currentRevisions.keys).forEach { pluginId ->
            step(pluginId, "runtime") { runtime.closePlugin(pluginId) }
            step(pluginId, "terminal") { terminalRunner.closePlugin(pluginId) }
            step(pluginId, "model") { modelService.closePlugin(pluginId) }
            step(pluginId, "overlay") { overlayManager.closePlugin(pluginId) }
        }
        currentRevisions.forEach { (pluginId, revision) ->
            val previous = activePluginRevisions[pluginId]
            if (previous != null && previous != revision) {
                // 版本号变化时只关旧进程；同版本重装的进程 key 相同，只能整体关闭。
                if (previous.version != revision.version) {
                    step(pluginId, "runtime") { runtime.closeOtherVersions(pluginId, revision.version) }
                } else {
                    step(pluginId, "runtime") { runtime.closePlugin(pluginId) }
                }
                step(pluginId, "model") { modelService.closePlugin(pluginId) }
                step(pluginId, "overlay") { overlayManager.reloadPlugin(pluginId) }
            }
        }
        activePluginRevisions = currentRevisions

        val desiredNames = desired.map { it.name }.toSet()
        synchronized(registeredLock) {
            (registeredNames - desiredNames).forEach { name ->
                runCatching { toolRegistry.unregister(name) }
                    .onFailure { FileLogger.w(TAG, "注销插件 AI 工具失败: $name", it) }
            }
            desired.forEach { tool ->
                runCatching { toolRegistry.register(tool.name, tool) }
                    .onFailure { FileLogger.w(TAG, "注册插件 AI 工具失败: ${tool.name}", it) }
            }
            registeredNames.clear()
            registeredNames += desiredNames
        }
        if (desired.isNotEmpty()) {
            FileLogger.i(TAG, "已注册 ${desired.size} 个插件 AI 工具: ${desiredNames.joinToString()}")
        }
    }

    private fun isAuthorized(pluginId: String): Boolean = pluginManager.plugins.value.any { plugin ->
        plugin.id == pluginId && plugin.isActive
    }

    private companion object {
        const val TAG = "PluginToolManager"
    }
}
