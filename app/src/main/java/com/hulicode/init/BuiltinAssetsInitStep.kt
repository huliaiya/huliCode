package com.hulicode.init

import com.hulicode.AIEditorApp
import com.hulicode.feature.execution.domain.ContainerInstaller
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// 把内置文档、提示词、脚本与子代理定义释放到 ~/.hulicode/。
class BuiltinAssetsInitStep(private val appScope: CoroutineScope) : AppInitStep {
    override fun execute(app: AIEditorApp) {
        // 单个协程顺序释放，不再五路并行覆盖写同一批目录；
        // 单文件写入在 ContainerInstaller 内走 tmp+rename 原子替换，
        // 启动即用 agent 时不会读到写一半的提示词。
        appScope.launch {
            ContainerInstaller.extractPrompts(app)
            ContainerInstaller.extractDocs(app)
            ContainerInstaller.extractScripts(app)
            ContainerInstaller.extractAgents(app)
            ContainerInstaller.extractSkills(app)
        }
    }
}
