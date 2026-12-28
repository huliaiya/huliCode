package com.hulicode.feature.imbridge.runtime

import com.hulicode.feature.agent.domain.model.AgentMessageRecord
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.agent.domain.session.AgentRunLiveSnapshot
import com.hulicode.feature.agent.domain.session.SessionUseCase

internal fun bridgePreviewToolArgs(raw: String): String? {
    // 工具参数可能含明文凭据（命令里的 token、配置 JSON）：回传 IM 前先脱敏。
    val cleaned = com.hulicode.feature.agent.domain.permission.SensitiveToolArguments
        .redactInlineSecrets(raw).replace(Regex("\\s+"), " ").trim()
    if (cleaned.isEmpty()) return null
    return if (cleaned.length > 120) cleaned.take(120) + "…" else cleaned
}

internal fun bridgeToolErrorPreview(raw: String): String? {
    val cleaned = com.hulicode.feature.agent.domain.permission.SensitiveToolArguments
        .redactInlineSecrets(raw).replace(Regex("\\s+"), " ").trim()
    if (cleaned.isEmpty()) return null
    return if (cleaned.length > 300) cleaned.take(300) + "…" else cleaned
}

private fun formatToolLine(
    name: String,
    args: String,
    status: String,
    error: String? = null
): String {
    val argsText = bridgePreviewToolArgs(args)?.let { " $it" }.orEmpty()
    val head = "· $name（$status）$argsText"
    return if (error.isNullOrBlank()) head else "$head\n  错误：$error"
}

/**
 * 桥接流式进度跟踪器：把落库消息与 AgentRunStateStore 的实时快照合并成增量文本。
 *
 * 同一助手消息的正文/思考按已发送前缀增量发送；工具按 messageId 只在状态变化时发送
 * （准备中 / 执行中 / 完成 / 失败+错误摘要），避免每轮轮询重复推送。
 *
 * 断流重发时同一 messageId 的正文会被清空重写（Retrying 清空累积器）：
 * 只按字符数增量会把新回复开头截掉、旧半截留在 IM 里拼接错乱。故保存
 * 已发送的完整前缀逐字比对——新文本不再以已发前缀开头即判定重写，
 * 重置计数并把新回复全文带重发标注发出；文本被清空（重发开始）同样
 * 重置，等新回复到达时从头发送。
 */
internal class BridgeStreamTracker(
    /** 非所有者（allowAll）不回传深度思考与工具参数，只给工具名/状态与最终答复。 */
    private val includeReasoning: Boolean = true,
    private val includeToolArgs: Boolean = true
) {
    /** 已发送正文/思考的完整前缀（按 messageId），供断流重写比对。 */
    private val sentAssistantTextById = mutableMapOf<String, String>()
    private val sentReasoningTextById = mutableMapOf<String, String>()
    private val sentToolLines = mutableMapOf<String, String>()
    private var preparingTool: String? = null

    var sentAnything: Boolean = false
        private set
    var sentAssistantText: Boolean = false
        private set

    fun collect(messages: List<AgentMessageRecord>, live: AgentRunLiveSnapshot?): String? {
        val reasoningParts = mutableListOf<String>()
        val toolEvents = mutableListOf<String>()
        val assistantParts = StringBuilder()

        fun consumeDelta(sentById: MutableMap<String, String>, id: String, text: String): String {
            val sent = sentById[id].orEmpty()
            if (text.isEmpty()) {
                // 正文被清空 = 断流重发开始（Retrying 清空累积器）：重置已发
                // 前缀，新回复到达时从头发送，不截掉开头。
                if (sent.isNotEmpty()) sentById[id] = ""
                return ""
            }
            if (text.startsWith(sent)) {
                if (text.length == sent.length) return ""
                sentById[id] = text
                return text.substring(sent.length)
            }
            if (sent.startsWith(text)) {
                // 新文本是已发文本的严格前缀：重发后新回复更短（或循环截断），
                // 旧半截尾巴已发到 IM 撤不回。等下去若新回复就此结束，旧尾巴
                // 会被当成回复的一部分残留。故立即标注并全文发出新文本、重置
                // 已发前缀；后续增长走增量分支，分叉走下方重写分支。
                sentById[id] = text
                return RESEND_NOTICE + text
            }
            // 与已发前缀分叉 = 同一消息被重写（断流重发的新回复）：旧半截
            // 已发到 IM 撤不回，标注后把新回复全文发出，不拼接错乱。
            sentById[id] = text
            return if (sent.isEmpty()) text else RESEND_NOTICE + text
        }

        fun consumeAssistantDelta(id: String, text: String): String =
            consumeDelta(sentAssistantTextById, id, text)

        fun consumeReasoningDelta(id: String, text: String): String {
            val delta = consumeDelta(sentReasoningTextById, id, text)
            return if (delta.isBlank()) "" else delta
        }

        fun processAssistant(id: String, content: String, reasoning: String) {
            val reasoningDelta = consumeReasoningDelta(id, reasoning)
            if (includeReasoning && reasoningDelta.isNotBlank()) {
                // 思考过程可能复述命令/令牌，回传前同样脱敏。
                reasoningParts += com.hulicode.feature.agent.domain.permission
                    .SensitiveToolArguments.redactInlineSecrets(reasoningDelta)
            }
            val contentDelta = consumeAssistantDelta(id, content)
            if (contentDelta.isNotBlank()) {
                assistantParts.append(contentDelta)
                sentAssistantText = true
            }
        }

        fun processTool(id: String, name: String, args: String, status: String, error: String?) {
            val line = formatToolLine(name, if (includeToolArgs) args else "", status, error)
            if (sentToolLines[id] == line) return
            sentToolLines[id] = line
            toolEvents += line
        }

        for (message in messages) {
            if (message.isCompactionMarker || message.isContextSummary) continue
            when (message.role) {
                MessageRole.ASSISTANT -> processAssistant(
                    id = message.id,
                    content = message.content,
                    reasoning = message.reasoning.orEmpty()
                )
                MessageRole.TOOL -> {
                    val name = message.toolName?.takeIf { it.isNotBlank() } ?: continue
                    val pending = message.content.startsWith(SessionUseCase.PENDING_TOOL_MARKER) ||
                        message.content.startsWith(SessionUseCase.LEGACY_PENDING_TOOL_MARKER)
                    val status = when {
                        pending -> "执行中"
                        message.isError -> "失败"
                        else -> "完成"
                    }
                    val error = if (!pending && message.isError) {
                        bridgeToolErrorPreview(message.content)
                    } else null
                    processTool(
                        id = message.id,
                        name = name,
                        args = message.toolArgs.orEmpty(),
                        status = status,
                        error = error
                    )
                }
                else -> Unit
            }
        }

        if (live != null) {
            val liveId = live.messageId?.takeIf { it.isNotBlank() } ?: "live"
            processAssistant(liveId, live.content, live.reasoning)
            val nextPreparing = live.preparingTool?.takeIf { it.isNotBlank() }
            if (nextPreparing != preparingTool) {
                preparingTool = nextPreparing
                if (nextPreparing != null) {
                    toolEvents += "· $nextPreparing（准备中）"
                }
            }
            live.runningTools.forEach { tool ->
                processTool(
                    id = tool.messageId,
                    name = tool.toolName,
                    args = tool.toolArgs,
                    status = "执行中",
                    error = null
                )
            }
        } else {
            preparingTool = null
        }

        if (reasoningParts.isEmpty() && toolEvents.isEmpty() && assistantParts.isEmpty()) return null
        sentAnything = true
        val blocks = buildList {
            if (reasoningParts.isNotEmpty()) add("【深度思考】\n" + reasoningParts.joinToString("\n"))
            if (toolEvents.isNotEmpty()) add("【工具调用】\n" + toolEvents.joinToString("\n"))
            if (assistantParts.isNotEmpty()) add(assistantParts.toString())
        }
        return blocks.joinToString("\n\n")
    }
}

/** 断流重发后新回复的标注：IM 里旧半截撤不回，明示以下为重发后的新回复。 */
private const val RESEND_NOTICE = "\n【断流重发，以下为新回复】\n"
