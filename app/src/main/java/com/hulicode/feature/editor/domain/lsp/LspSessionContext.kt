package com.hulicode.feature.editor.domain.lsp

import com.hulicode.feature.execution.domain.BackendExecutionBinding
import com.hulicode.feature.execution.domain.ContainerProfile
import com.hulicode.feature.execution.domain.ExecutionBackendRegistry
import com.hulicode.feature.editor.data.EditorSettingsRepository
import com.hulicode.feature.editor.data.lsp.LspChoiceRepository
import com.hulicode.feature.editor.data.lsp.LspLocalRuntime
import com.hulicode.feature.plugin.domain.LspPluginRegistry
import com.hulicode.feature.plugin.overlay.AppForegroundMonitor
import com.hulicode.feature.execution.domain.ContainerSettings
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
import com.hulicode.core.workspace.model.Workspace
import kotlinx.coroutines.CoroutineDispatcher

internal class LspSessionContext(
    val binding: BackendExecutionBinding,
    val workspace: Workspace?,
    val backends: ExecutionBackendRegistry,
    val workspaces: WorkspaceRepository,
    val runtime: LspLocalRuntime,
    val plugins: LspPluginRegistry,
    val choices: LspChoiceRepository,
    val editorSettings: EditorSettingsRepository,
    val containerSettings: ContainerSettings,
    val foreground: AppForegroundMonitor,
    val processHost: LspProcessHost,
    val startClient: suspend (LspServerSpec, ContainerProfile, String) -> LspClient,
    val dispatcher: CoroutineDispatcher
) {
    fun isLocalProotBackend(): Boolean =
        binding.backendId == ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID &&
            !binding.backend.capabilities.isRemoteEnvironment

    fun bindingAvailable(): Boolean = runCatching { binding.isAvailable(backends) }.getOrDefault(false)

    fun workspaceCurrent(): Boolean {
        val workspace = workspace ?: return false
        return workspaces.current.value?.ref == workspace.ref && binding.workspace?.ref == workspace.ref
    }
}
