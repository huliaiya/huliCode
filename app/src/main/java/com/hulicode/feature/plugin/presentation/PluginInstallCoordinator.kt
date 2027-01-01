package com.hulicode.feature.plugin.presentation

import android.content.Context
import android.net.Uri
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.plugin.data.PluginDevPackageBuilder
import com.hulicode.feature.plugin.domain.PluginError
import com.hulicode.feature.plugin.domain.PluginErrorCode
import com.hulicode.feature.plugin.domain.PluginInstallOrigin
import com.hulicode.feature.plugin.domain.PluginInstallResult
import com.hulicode.feature.plugin.domain.PluginManager
import com.hulicode.feature.plugin.domain.PluginPreview
import com.hulicode.feature.plugin.domain.PluginPreviewResult
import com.hulicode.feature.plugin.overlay.PluginOverlayManager
import com.hulicode.feature.plugin.domain.pluginSourceIdentity
import com.hulicode.feature.plugin.runtime.PluginHookDispatcher
import com.hulicode.feature.plugin.runtime.PluginSecretStore
import com.hulicode.feature.plugin.runtime.PluginProviderRegistrar
import com.hulicode.feature.plugin.runtime.PluginRuntimeManager
import com.hulicode.feature.plugin.runtime.PluginTerminalRunner
import com.hulicode.feature.plugin.runtime.PluginTipManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 插件安装协调器：本地导入、在线预览、确认安装、启停与卸载，以及这些流程对运行时资源
 * （进程、终端、浮层、提示、提供商）与旧授权的收尾。
 *
 * 不持有协程作用域：所有动作经 [scope] 参数在调用方作用域执行。
 */
class PluginInstallCoordinator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val manager: PluginManager,
    private val pluginRuntimeManager: PluginRuntimeManager,
    private val pluginHookDispatcher: PluginHookDispatcher,
    private val overlayManager: PluginOverlayManager,
    private val pluginTerminalRunner: PluginTerminalRunner,
    private val pluginProviderRegistrar: PluginProviderRegistrar,
    private val tipManager: PluginTipManager,
    private val grants: PluginGrantsState,
    private val secretStore: PluginSecretStore,
    private val devProjects: PluginDevProjectsCoordinator
) {
    private val _importState = MutableStateFlow<PluginImportState>(PluginImportState.Idle)
    val importState: StateFlow<PluginImportState> = _importState.asStateFlow()

    private suspend fun guarded(label: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.e(TAG, "插件安装任务失败: $label", e)
        }
    }

    private suspend fun step(label: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.w(TAG, "插件安装收尾步骤失败: $label", e)
        }
    }

    fun import(uri: Uri, scope: CoroutineScope) {
        if (!acceptsImport()) return
        _importState.value = PluginImportState.Reading
        scope.launch(Dispatchers.IO) {
            val result = try {
                context.contentResolver.openInputStream(uri)?.use { manager.preview(it) }
                    ?: PluginPreviewResult.Failed(listOf(PluginError(PluginErrorCode.ARCHIVE_UNREADABLE)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                FileLogger.w(TAG, "打开插件包失败", e)
                PluginPreviewResult.Failed(listOf(PluginError(PluginErrorCode.ARCHIVE_UNREADABLE)))
            }
            _importState.value = when (result) {
                is PluginPreviewResult.Ready -> PluginImportState.Preview(
                    preview = result.preview
                )
                is PluginPreviewResult.Failed -> PluginImportState.Failed(result.errors)
            }
        }
    }

    fun confirmInstall(scope: CoroutineScope) {
        val state = _importState.value as? PluginImportState.Preview ?: return
        if (state.installing) return
        _importState.value = state.copy(installing = true, error = null)
        scope.launch(Dispatchers.IO) {
            guarded("confirmInstall") {
            // 先清后落盘：同 ID 换包在新包落盘前撤销旧授权；换来源再清 secrets，
            // 数据目录由安装层在 registry 落盘前清。安装失败时旧包保留但授权已清
            // （fail-closed），绝不出现新包继承旧授权的崩溃窗口。
            val replacing = state.preview.installedVersion != null
            val newIdentity = pluginSourceIdentity(
                state.origin.kind, state.origin.sourceId, state.origin.indexUrl,
                state.origin.repository, state.origin.official,
                state.preview.manifest.repository, state.preview.archiveSha256
            )
            val sourceChanged = replacing &&
                state.preview.installedSourceIdentity != newIdentity
            val preCleared = runCatching {
                if (replacing) {
                    pluginRuntimeManager.closePlugin(state.preview.manifest.id)
                    grants.revokeAll(state.preview.manifest.id)
                    if (sourceChanged) secretStore.clearForPlugin(state.preview.manifest.id)
                } else {
                    grants.revokeChatDisplayIfGranted(state.preview.manifest.id)
                }
            }.onFailure {
                if (it is CancellationException) throw it
                FileLogger.w(TAG, "安装前清理旧授权失败，中止安装: ${state.preview.manifest.id}", it)
            }.isSuccess
            if (!preCleared) {
                _importState.update { current ->
                    (current as? PluginImportState.Preview)?.copy(
                        installing = false,
                        error = PluginError(PluginErrorCode.STORAGE_FAILED)
                    ) ?: current
                }
                return@guarded
            }
            when (val result = manager.install(state.preview.token, state.origin)) {
                is PluginInstallResult.Installed -> {
                    step("closePlugin") { pluginRuntimeManager.closePlugin(result.pluginId) }
                    step("dispatchInstalled") {
                        pluginHookDispatcher.dispatchPluginInstalled(
                            result.pluginId,
                            state.preview.installedVersion
                        )
                    }
                    state.sourceDirName?.let { dirName ->
                        guarded("devOnInstalled") { devProjects.onInstalled(result.pluginId, dirName, scope) }
                    }
                    _importState.value = PluginImportState.Idle
                }
                is PluginInstallResult.Failed -> _importState.update { current ->
                    (current as? PluginImportState.Preview)?.copy(installing = false, error = result.error) ?: current
                }
            }
            }
            // guarded 降级后若仍停在 installing，复位避免界面永久转圈。
            _importState.update { current ->
                (current as? PluginImportState.Preview)?.takeIf { it.installing }
                    ?.copy(installing = false, error = PluginError(PluginErrorCode.STORAGE_FAILED)) ?: current
            }
        }
    }

    /** 在线商店已完成下载与包校验后，把暂存包交给统一预览/安装弹层。 */
    fun showPreview(storePreview: PluginStorePreview, scope: CoroutineScope) {
        if (!acceptsImport()) return
        showPreview(
            preview = storePreview.preview,
            origin = storePreview.origin,
            expectedRepository = storePreview.expectedRepository,
            sourceLabel = storePreview.sourceLabel,
            officialSource = storePreview.officialSource,
            installImmediately = storePreview.installImmediately
        )
        if (storePreview.installImmediately) confirmInstall(scope)
    }

    fun showPreview(
        preview: PluginPreview,
        origin: PluginInstallOrigin,
        expectedRepository: String?,
        sourceLabel: String?,
        officialSource: Boolean,
        installImmediately: Boolean = false
    ) {
        if (!acceptsImport()) return
        _importState.value = PluginImportState.Preview(
            preview = preview,
            origin = origin,
            expectedRepository = expectedRepository,
            sourceLabel = sourceLabel,
            officialSource = officialSource,
            installImmediately = installImmediately
        )
    }

    /** 关闭预览 / 错误提示；预览中的暂存包同时丢弃。 */
    fun dismissImport(scope: CoroutineScope) {
        val state = _importState.value
        if (state is PluginImportState.Preview && state.installing) return
        _importState.value = PluginImportState.Idle
        if (state is PluginImportState.Preview) {
            scope.launch { guarded("discard") { manager.discard(state.preview.token) } }
        }
    }

    /** 从开发目录打 zip 后走现有预览流程，安装仍需使用者在预览里确认。 */
    fun installDevProject(project: PluginDevProject, scope: CoroutineScope) {
        if (!acceptsImport()) return
        if (project.error != null) {
            _importState.value = PluginImportState.Failed(listOf(PluginError(project.error)))
            return
        }
        _importState.value = PluginImportState.Reading
        scope.launch(Dispatchers.IO) {
            val zip = File(context.cacheDir, "plugin-dev-${project.dirName}.zip")
            val result = try {
                PluginDevPackageBuilder.zip(File(manager.devDir, project.dirName), zip)
                zip.inputStream().use { manager.preview(it, development = true) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                FileLogger.w(TAG, "打包开发插件失败: ${project.dirName}", e)
                PluginPreviewResult.Failed(listOf(PluginError(PluginErrorCode.ARCHIVE_UNREADABLE)))
            } finally {
                runCatching { zip.delete() }
                    .onFailure { FileLogger.w(TAG, "删除开发插件临时包失败: ${project.dirName}", it) }
            }
            _importState.value = when (result) {
                is PluginPreviewResult.Ready -> PluginImportState.Preview(
                    preview = result.preview,
                    sourceDirName = project.dirName
                )
                is PluginPreviewResult.Failed -> PluginImportState.Failed(result.errors)
            }
        }
    }

    fun setEnabled(
        id: String,
        enabled: Boolean,
        scope: CoroutineScope,
        capabilities: Set<com.hulicode.feature.plugin.domain.PluginCapability>? = null
    ) {
        scope.launch(Dispatchers.IO) {
            guarded("setEnabled") {
                if (!enabled) step("dispatchDisabled") { pluginHookDispatcher.dispatchPluginDisabled(id) }
                val changed = if (enabled) {
                    manager.setEnabledWithCapabilities(id, capabilities)
                } else {
                    manager.setEnabled(id, false)
                }
                if (changed) {
                    if (enabled) {
                        step("dispatchEnabled") { pluginHookDispatcher.dispatchPluginEnabled(id) }
                    } else {
                        removeProviders(id)
                    }
                }
                if (!enabled) {
                    step("terminal") { pluginTerminalRunner.closePlugin(id) }
                    step("tips") { tipManager.dismissPlugin(id) }
                    step("overlay") { overlayManager.closePlugin(id) }
                }
            }
        }
    }

    fun uninstall(id: String, scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            guarded("uninstall") {
                step("dispatchUninstalled") { pluginHookDispatcher.dispatchPluginUninstalled(id) }
                manager.uninstall(id)
                if (manager.plugins.value.none { it.id == id }) {
                    removeProviders(id)
                    guarded("revokeAll") { grants.revokeAll(id) }
                    runCatching { secretStore.clearForPlugin(id) }
                        .onFailure {
                            if (it is CancellationException) throw it
                            FileLogger.w(TAG, "卸载后清理插件密钥失败: $id", it)
                        }
                } else {
                    step("overlay") { overlayManager.closePlugin(id) }
                }
                step("terminal") { pluginTerminalRunner.closePlugin(id) }
                step("tips") { tipManager.dismissPlugin(id) }
            }
        }
    }

    /** 插件停用或卸载时移除它运行时注册的提供商。 */
    private suspend fun removeProviders(pluginId: String) {
        try {
            pluginProviderRegistrar.removeAll(pluginId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.e(TAG, "移除插件提供商失败: $pluginId", e)
        }
    }

    /** 只有空闲或上次失败时才接受新的导入 / 预览。 */
    private fun acceptsImport(): Boolean =
        _importState.value is PluginImportState.Idle || _importState.value is PluginImportState.Failed

    private companion object {
        const val TAG = "PluginInstallCoordinator"
    }
}
