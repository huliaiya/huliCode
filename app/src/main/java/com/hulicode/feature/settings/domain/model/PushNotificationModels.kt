package com.hulicode.feature.settings.domain.model

data class PushSendResult(val ok: Boolean, val message: String)

/** 推送设置页测试通道使用的端口，避免 presentation 直接依赖 data.remote 实现。 */
interface PushNotificationSender {
    suspend fun sendTest(): PushSendResult
}
