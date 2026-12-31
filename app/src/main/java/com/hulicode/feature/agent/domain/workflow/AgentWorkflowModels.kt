package com.hulicode.feature.agent.domain.workflow

import com.hulicode.feature.agent.domain.model.AgentImage
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.provider.AIResponse
import com.hulicode.feature.agent.domain.tool.ToolCall
import com.hulicode.feature.agent.domain.model.AgentAttachment

/** 不可变状态树 */
data class AgentSessionState(
    val messages: List<AgentMessage> = emptyList(),
    val iterations: Int = 0,
    val isFinished: Boolean = false,
    val error: String? = null,
    /** 错误类型码（如服务端 stop_reason），供 UI 换成本地化文案；null 表示直接展示 [error]。 */
    val errorCode: String? = null,
    /** 本批模型返回的 toolCalls（原始顺序，用于最后按序组装 tool 响应） */
    val batchToolCalls: List<ToolCall> = emptyList(),
    /** 待请求权限的 toolCall（逐个弹窗收集） */
    val pendingPermissionCalls: List<ToolCall> = emptyList(),
    /** 已批准、待并行执行的 toolCall */
    val approvedToolCalls: List<ToolCall> = emptyList(),
    /** 被策略/系统拒绝（非用户拒绝）的 tool 结果，key = toolCall.id */
    val rejectedToolResults: Map<String, ToolBatchResult> = emptyMap()
)

/** 改变状态的动作 (Action) */
sealed interface AgentAction {
    data class InitRequest(val initialMessages: List<AgentMessage>) : AgentAction
    data class LlmResponse(val response: AIResponse, val messageId: String) : AgentAction
    data class LlmError(val error: String, val reasonCode: String? = null) : AgentAction
    data class PermissionEvaluated(
        val toolCall: ToolCall,
        val approved: Boolean,
        val argsPreview: String,
        val denyReason: String = "用户拒绝执行该工具",
        val errorCode: String = "USER_REJECTED"
    ) : AgentAction
    data class ToolBatchFinished(
        val results: List<ToolBatchResult>
    ) : AgentAction

    /** 最终回复流式期间有插话入队：不结束本轮，再请求一次模型读插话。 */
    object ContinueAfterInterjection : AgentAction

    /**
     * 模型流式生成被用户插话直接打断：保留已生成的部分正文/思考进上下文，
     * 随即带插话重新请求模型（插话在 CallLlm 前注入），不结束本轮。
     */
    data class InterjectionInterrupted(
        val content: String,
        val reasoning: String,
        val messageId: String
    ) : AgentAction
}

/**
 * 用户插话打断当前生成的取消信号：只取消正在跑的模型流子协程（工具批不打断），
 * 整轮运行不取消，打断后立即带插话重新请求模型。与用户点停止的整轮
 * 取消区分：捕获方须确认父协程仍活跃才按插话处理。
 */
internal class InterjectionInterrupt :
    kotlinx.coroutines.CancellationException("interrupted by user interjection")

internal data class PermissionCheckResult(
    val approved: Boolean,
    val denyReason: String = "用户拒绝执行该工具",
    val errorCode: String = "USER_REJECTED",
    /** 批准依据的引擎结论（ALLOW=自动放行，ASK=用户/代审核确认）；执行前复检用。 */
    val verdict: com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict? = null
)

internal data class ToolRunResult(
    val raw: String,
    val isError: Boolean,
    /** 仅 sendFile 等展示型工具：随结果附带的文件卡片元数据，供 UI 渲染，不回放进模型上下文。 */
    val attachments: List<AgentAttachment> = emptyList(),
    val images: List<AgentImage> = emptyList()
)

data class LlmCallResult(
    val state: AgentSessionState,
    val baselineEstimate: Int,
    val baselineUsage: Int,
    /** 本轮压缩失败次数（达到上限后本轮不再尝试请求前压缩，但超限恢复仍可走）。 */
    val compactionFailureCount: Int,
    /** 本轮上下文超限恢复次数（多轮渐进收紧预算，上限见 LlmRequestPipeline）。 */
    val overflowRecoveryCount: Int,
    val toolCalls: Int,
    val nextAction: AgentAction,
    /** 是否已尝试过剥离思考快照的历史结构恢复；跨 InitRequest 重入保持，成功后清零。 */
    val snapshotRecoveryTried: Boolean = false,
    /**
     * 本次请求发送前的预测输入量（系统提示词+工具+消息，裁剪前口径）。
     * 插话重发时工作流以此为锚点只估算新增尾部消息，走快速通道跳过
     * 全量估算/压缩检查/提示词刷新，不再为重发白等一轮本地前置处理。
     */
    val predictedInputTokens: Int = 0,
    /**
     * 本次逻辑请求已消耗的用户重试次数（内层超窗瘦身/参数纠正/
     * provider 原样重试 + 外层压缩重发共用一份预算）。nextAction
     * 为 InitRequest 重发时工作流须把此值带进下一次 call，
     * 否则每轮重入都拿到全新预算、内+外叠加超发；成功/报错/
     * 工具轮次后清零，新逻辑请求重新计。
     */
    val retriesConsumed: Int = 0
)

/** 批量工具执行结果：携带 toolCall 元信息，供最后按原始顺序组装 ToolResultMessage。 */
data class ToolBatchResult(
    val id: String,
    val toolName: String,
    val result: String,
    val isError: Boolean,
    /** 仅 sendFile 等展示型工具：随结果附带的文件卡片元数据，供 UI 渲染，不回放进模型上下文。 */
    val attachments: List<AgentAttachment> = emptyList(),
    val images: List<AgentImage> = emptyList()
)

/**
 * 一次运行在 hook 端口上的身份：会话、运行 id、作用域（main / subagent）与子代理名，
 * 贯穿运行级、请求级、压缩与工具级 hook 派发；没有可信会话时 [sessionId] 为 null。
 */
data class RunHookContext(
    val sessionId: String?,
    val runId: String,
    val scope: String,
    val agentName: String?
)

/** 需要在外部环境中执行的副作用 (SideEffect) */
sealed interface AgentSideEffect {
    object CallLlm : AgentSideEffect
    data class PersistUser(val message: AgentMessage.UserMessage) : AgentSideEffect
    data class RequestPermission(val toolCall: ToolCall) : AgentSideEffect
    /** 批量并行执行已批准的工具；传入空列表表示本批无工具可执行，直接进入收尾。 */
    data class ExecuteToolBatch(val toolCalls: List<ToolCall>) : AgentSideEffect
    /** 整批取消（用户拒绝批次中某个调用）：补发已启动工具的完成事件，清理 UI「执行中」状态。 */
    data class CancelToolBatch(val toolCalls: List<ToolCall>) : AgentSideEffect
}
