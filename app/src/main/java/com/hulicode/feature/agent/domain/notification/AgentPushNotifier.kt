package com.hulicode.feature.agent.domain.notification

/** 外部消息推送端口：任务完成、失败和等待审批时由宿主实现推送到企业微信/邮箱等通道。 */
interface AgentPushNotifier {
    suspend fun notifyAgentCompleted(sessionTitle: String, request: String)
    suspend fun notifyAgentFailed(sessionTitle: String, request: String, error: String)
    suspend fun notifyApprovalRequired(sessionTitle: String, label: String)
}
