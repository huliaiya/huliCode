package com.hulicode.init

import com.hulicode.AIEditorApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** 同步插件声明的执行后端、工作流与外部会话源，并持续监听插件变化。 */
class ExecutionBackendInitStep(private val appScope: CoroutineScope) : AppInitStep {
    override fun execute(app: AIEditorApp) {
        // 启动时先同步已安装插件声明的执行后端，再从 DataStore 恢复上次激活的后端 ID
        //（ExecutionModeHolder 会跟随 ExecutionBackendRegistry.activeBackendId 自动同步）。
        // 之后持续监听插件启停/安装/卸载变化，刷新后端列表并在当前后端失效回退时回写持久化。
        appScope.launch {
            app.pluginExecutionBackendRegistrar.syncAll()
            val savedBackendId = app.executionModeRepository.activeBackendIdFlow.first()
            val applied = app.executionBackendRegistry.setActiveBackend(savedBackendId)
            if (!applied) {
                app.executionModeRepository.setActiveBackendId(app.executionBackendRegistry.currentBackend().id)
            }
            app.pluginManager.plugins.drop(1).collect {
                val activeBefore = app.executionBackendRegistry.currentBackend()
                app.pluginExecutionBackendRegistrar.syncAll { backend ->
                    app.executionBackendSwitchCoordinator.cleanup(backend)
                }
                val activeAfter = app.executionBackendRegistry.currentBackend()
                if (activeBefore.id != activeAfter.id) {
                    app.executionModeRepository.setActiveBackendId(activeAfter.id)
                }
            }
        }
        // 启动时同步已安装插件声明的工作流与外部会话源，并持续监听插件启停/安装/卸载变化。
        appScope.launch {
            app.pluginWorkflowRegistrar.syncAll()
            app.externalSessionService.syncDeclaredSources()
            app.pluginManager.plugins.drop(1).collect {
                app.pluginWorkflowRegistrar.syncAll()
                app.externalSessionService.syncDeclaredSources()
            }
        }
        appScope.launch {
            app.containerSettingsRepository.activeProfileFlow.distinctUntilChanged().collect { profile ->
                if (profile.mode == com.hulicode.feature.execution.domain.ExecutionMode.LOCAL_PROOT) {
                    // 实例身份用持久配置 id（profile.id），不拼可变字段：改容器
                    // 配置不换身份，旧会话不被过滤；身份真变化时旧会话由
                    // SessionCoordinator 进入工作区时批量迁移到当前实例。
                    app.executionBackendRegistry.updateBuiltinInstance(
                        com.hulicode.feature.execution.domain.ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID,
                        profile.id
                    )
                    app.executionBackendRegistry.refreshBuiltinInstance(
                        com.hulicode.feature.execution.domain.ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID
                    )
                }
            }
        }
    }
}
