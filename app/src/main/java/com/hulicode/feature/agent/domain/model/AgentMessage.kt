package com.hulicode.feature.agent.domain.model

import kotlinx.serialization.Serializable
import com.hulicode.core.workspace.model.BrowserWorkspaceToken
import com.hulicode.feature.agent.domain.subagent.AgentDefinition
import com.hulicode.feature.agent.domain.tool.ToolCall
import com.hulicode.feature.agent.domain.workflow.WorkflowTurnContext

@Serializable
sealed class AgentMessage {
    @Serializable
    data class UserMessage(
        val id: String = java.util.UUID.randomUUID().toString(),
        val content: String,
        val images: List<AgentImage> = emptyList(),
        /**
         * 压缩标记专用标志：标记文本本身是普通英文问句，用户原样发送同一句话时
         * 不能被误认成压缩标记而吞掉其后一条助手回复。识别一律看本标志，
         * 不看 [content] 文本；落库对应 isCompactionMarker 列。
         */
        val isCompactionMarker: Boolean = false
    ) : AgentMessage()

    @Serializable
    data class AssistantMessage(
        val id: String = java.util.UUID.randomUUID().toString(),
        val content: String,
        val toolCalls: List<ToolCall> = emptyList(),
        /** 本轮模型的思考过程（对应 OpenAI/DeepSeek 的 reasoning_content）。回传上下文时需要原样发回，否则 DeepSeek 思考模式会报 400 错误。 */
        val reasoning: String = "",
        /** Anthropic extended thinking 的加密签名。与 [reasoning] 一起原样回传（工具循环必须），否则 400。其他 provider 为空串。 */
        val signature: String = "",
        /** Anthropic thinking / redacted_thinking 内容块的原样快照（JSON 数组文本），回传时需保持原样与原序。其他 provider 为空串。 */
        val thinkingBlocksJson: String = "",
        /**
         * 本轮模型直接生成的图片（Gemini 图像模型）。内存态下 base64Data 可为空、path 指向容器文件，
         * 回放时按 path 重建 base64 喂模型；落库只存附件路径不存 base64（见 [MessagePersistenceUseCase]）。
         */
        val images: List<AgentImage> = emptyList(),
        val inputTokens: Int = 0
    ) : AgentMessage()

    @Serializable
    data class ToolResultMessage(
        val id: String = java.util.UUID.randomUUID().toString(),
        val toolName: String,
        val result: String,
        val images: List<AgentImage> = emptyList(),
        /** 仅喂模型的精简结果文本；null 时回退用 [result]。UI 与持久化仍用 result。 */
        val modelResult: String? = null,
        val messageId: String = "tool_$id"
    ) : AgentMessage()
}

@Serializable
data class AgentImage(
    val mimeType: String,
    val base64Data: String,
    val path: String = ""
)

const val CONTEXT_COMPACTION_MARKER = "What did we do so far?"
const val CONTEXT_SUMMARY_LEGACY_PREFIX = "【系统提示：早期的对话已被压缩，以下是之前的核心状态摘要】"
/** 本地兜底摘要前缀：模型摘要失败时的抽取式摘要标识，落库的旧行据此恢复原文。 */
const val LOCAL_FALLBACK_SUMMARY_PREFIX = "【本地兜底摘要】"

val AgentMessage.id: String
    get() = when (this) {
        is AgentMessage.UserMessage -> id
        is AgentMessage.AssistantMessage -> id
        is AgentMessage.ToolResultMessage -> messageId
    }

data class AgentContext(
    val currentFile: String?,
    val selectedCode: String?,
    val projectRoot: String,
    val language: String?,
    val history: List<AgentMessage> = emptyList(),
    val inputImages: List<AgentImage> = emptyList(),
    /** 当前会话 id：用于把本轮所有 AI 请求/响应落到该会话的日志文件（[com.hulicode.core.util.AILogger]）。 */
    val sessionId: String? = null,
    val inputMessageId: String = java.util.UUID.randomUUID().toString(),
    val lastInputTokens: Int = 0,
    val mode: AgentMode = AgentMode.BUILD,
    /** 进入 PLAN 前的模式（如 AUTO）：退出 PLAN 时恢复到它，null 视为 BUILD。 */
    val modeBeforePlan: AgentMode? = null,
    /** 当前会话的持续目标文本；null 表示未设定目标。 */
    val goal: String? = null,
    /** 当前会话的 goal 生命周期状态；ACTIVE 表示自主循环进行中。 */
    val goalStatus: GoalStatus? = null,
    /** 思考强度（"low"/"medium"/"high"），随每次 LLM 请求传给支持的 provider。 */
    val reasoningEffort: String? = null,
    /** 当前会话是否为 OpenAI 请求启用 Fast 服务档位。 */
    val fastMode: Boolean = false,
    /**
     * 本会话绑定的自定义子代理定义；非空表示这是一个按定义运行的子代理会话，
     * 系统提示词与工具集都按其配置组装（见 [com.hulicode.feature.agent.domain.prompt.SystemPromptProvider]）。
     */
    val agentDefinition: AgentDefinition? = null,
    val turn: WorkflowTurnContext? = null,
    val browserWorkspaceToken: BrowserWorkspaceToken? = null,
    /** 非空时直接作为系统提示词，用于群聊等不经过子代理定义模板的独立角色。 */
    val systemPromptOverride: String? = null,
    /** 防循环恢复参数：主代理在循环打断重试时通过 [com.hulicode.feature.agent.domain.workflow.loop.LoopRetryPolicy.retryContext] 写入。 */
    val loopGuard: LoopGuardRunOptions = LoopGuardRunOptions.DEFAULT,
    /** 当前工具调用 id：管线执行工具时写入，供工具把审批快照与本次调用绑定。 */
    val toolCallId: String? = null,
    /**
     * 本对话绑定的全部仓库宿主路径（主仓库在前、附加绑定在后）；只有一个/没有时为空列表，
     * 系统提示词只在多仓库时列出，避免单仓库会话的提示词无谓变化。
     */
    val boundRepoPaths: List<String> = emptyList(),
    /** 会话工作区根宿主路径；把 [boundRepoPaths] 换算成容器内 ~/workspace/… 显示路径用。 */
    val workspaceRootPath: String = ""
) {
    /**
     * 工具授权判定用的有效模式：goal 自主循环激活期间按 AUTO 放行（保留灾难性安全防护），
     * 与用户可见的 [mode] 解耦——goal 不改变会话显示的模式，只改变授权强度。
     */
    val permissionMode: AgentMode
        get() = turn?.permissionMode ?: when {
            // PLAN 是用户显式只读门：goal 激活不得把 PLAN 会话升为 AUTO。
            mode == AgentMode.PLAN -> AgentMode.PLAN
            goalStatus == GoalStatus.ACTIVE -> AgentMode.AUTO
            else -> mode
        }

    fun withMode(mode: AgentMode, modeBeforePlan: AgentMode? = this.modeBeforePlan): AgentContext {
        val nextPermissionMode = when {
            mode == AgentMode.PLAN -> AgentMode.PLAN
            goalStatus == GoalStatus.ACTIVE -> AgentMode.AUTO
            else -> mode
        }
        return copy(
            mode = mode,
            modeBeforePlan = modeBeforePlan,
            turn = turn?.copy(permissionMode = nextPermissionMode)
        )
    }
}
