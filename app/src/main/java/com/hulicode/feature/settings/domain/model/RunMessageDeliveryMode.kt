package com.hulicode.feature.settings.domain.model

/** AI 运行中用户发送文字时的处理方式。 */
enum class RunMessageDeliveryMode {
    /** 等待当前轮次结束后按顺序自动发送（默认）。 */
    QUEUE,

    /** 插入当前对话，让运行中的 AI 立即读取并据此调整任务。 */
    INTERJECT
}
