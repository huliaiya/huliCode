package com.hulicode.feature.agent.domain.tool

/**
 * 会话工作区 fail-closed 判定（P1-7）。
 *
 * Bash / search / androidCli 此前在会话未绑定工作区时回退到前台当前工作区
 * （WorkspaceRepository.currentPath），未绑会话的命令会在前台另一仓库里
 * 执行、搜索、写文件，跨会话串话且 AUTO_APPROVE 的搜索还会跨会话读泄漏。
 *
 * 现在只认本会话绑定的 projectRoot：为空即拒绝执行并报错引导绑定工作区，
 * 绝不回退前台路径。已绑定会话的正常路径与 AUTO 模式语义不变（AUTO 仍
 * 最高权限、真正高危才确认；这里拦的是「在哪个目录执行」，不是权限分级）。
 */
object SessionWorkspaceGuard {

    /** 本会话绑定的工作区根；未绑定（空白）返回 null，调用方必须拒绝执行。 */
    fun resolve(projectRoot: String?): String? =
        projectRoot?.trim()?.takeIf { it.isNotEmpty() }

    /** 未绑定工作区时的统一错误文案（喂回模型，引导先绑定再重试）。 */
    fun unboundError(toolName: String): String =
        "$toolName 未执行：当前会话未绑定工作区。为避免在前台其它仓库里误执行，" +
            "命令/搜索只在会话绑定的工作区内运行；请先为本会话绑定或打开工作区后重试。"
}
