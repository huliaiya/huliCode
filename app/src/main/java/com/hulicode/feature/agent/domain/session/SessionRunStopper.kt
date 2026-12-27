package com.hulicode.feature.agent.domain.session

/**
 * 删除会话前停止其运行的端口（二轮审查：级联删除其他入口）。
 *
 * 此前只有聊天页删除路径（SessionCoordinator）会先停运行再删库，会话管理页、
 * 删工作区、TaskTool 删子代理等入口直接删库，运行协程随后落盘把已删会话
 * 「复活」。现由 [SessionUseCase.deleteSession] 统一经本端口停掉整个家族
 * （含孙会话）再删，所有入口自动覆盖。实现由 presentation 层
 * （AgentRunManager 适配器）提供并 Hilt 绑定，domain 不反向依赖 presentation。
 */
interface SessionRunStopper {
    /** 取消该会话全部运行/命令/结算 job 并有界等待退出；无运行则清运行时状态。 */
    suspend fun stopSessionAndJoin(sessionId: String)
}
