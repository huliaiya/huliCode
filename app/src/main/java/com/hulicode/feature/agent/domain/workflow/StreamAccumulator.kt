package com.hulicode.feature.agent.domain.workflow

import android.os.SystemClock
import com.hulicode.feature.agent.domain.provider.AIResponse
import com.hulicode.feature.agent.domain.provider.AIStreamChunk

/**
 * 流式响应累计器：把 [AIProvider.completeStream] 的增量按时间窗口节流后推送，并保留最终响应与调用统计。
 *
 * 独立成类是为了不让 [executeEvents] 的协程状态机为每个增量都插入挂起点——那个 `channelFlow` 主体
 * 是本工程最大的协程方法，规模过大会被 ART 长期交给解释器执行。
 *
 * 节流：上游每个 chunk 都携带完整累积文本，逐条推送会让 ViewModel 端每秒重建几十次状态、
 * UI 端反复重启打字机协程。按时间窗口合并，窗口内只保留最新累积文本，到窗口边界才发送，
 * 把下游事件频率压到 ~16/s。累积文本越长，每次整串推送与下游整串渲染越贵（长深度思考
 * 尤其明显，点输入框弹键盘都跟着卡），超过 [LONG_STREAM_CHARS] 后窗口放宽到 120ms
 * （~8/s）：打字机仍按自身速率平滑显示，少发中间态无感知，流结束仍由 [flush] 补齐尾部。
 */
internal class StreamAccumulator(
    private val callStartElapsed: Long,
    private val responseMessageId: String,
    private val materialize: (StringBuilder) -> String = { it.toString() },
    private val emit: suspend (AgentEvent) -> Unit
) {
    private companion object {
        const val DELTA_THROTTLE_MS = 60L

        /** 长文本节流窗口（ms）：整串推送成本随累积长度增长，窗口随之放宽。 */
        const val DELTA_THROTTLE_LONG_MS = 120L

        /** 累积超过该字符数后改用长文本窗口。 */
        const val LONG_STREAM_CHARS = 12_000

        fun throttleMs(accumulatedChars: Int): Long =
            if (accumulatedChars >= LONG_STREAM_CHARS) DELTA_THROTTLE_LONG_MS else DELTA_THROTTLE_MS
    }

    /** 累积正文（节流推送与最终落库都用它）。 */
    val text = StringBuilder()

    /** 累积思考内容。 */
    val reasoning = StringBuilder()

    var finalResponse: AIResponse? = null
    var ttfbElapsed: Long? = null
    var durationElapsed: Long? = null
    private var requestStartElapsed = callStartElapsed
    var retryAttempts = 0

    // 循环重试截断后保留的前缀：续跑段 Final 只含续跑部分，合并时须拼回前缀，
    // 否则 mergeFinal 分叉以 Final 为准会丢掉保留的正文/思考前缀。
    private var baseText = ""
    private var baseReasoning = ""

    private var textDirty = false
    private var reasoningDirty = false
    private var lastTextSentAt = 0L
    private var lastReasoningSentAt = 0L

    suspend fun onChunk(chunk: AIStreamChunk) {
        when (chunk) {
            is AIStreamChunk.RequestQueued -> emit(AgentEvent.RequestQueued(chunk.requestsAhead))
            AIStreamChunk.RequestStarted -> {
                requestStartElapsed = SystemClock.elapsedRealtime()
                emit(AgentEvent.RequestStarted)
            }
            is AIStreamChunk.TextDelta -> {
                markTtfb()
                text.append(chunk.text)
                textDirty = true
                val now = SystemClock.elapsedRealtime()
                if (now - lastTextSentAt >= throttleMs(text.length)) {
                    flushText()
                    lastTextSentAt = now
                }
            }
            is AIStreamChunk.ReasoningDelta -> {
                // 思考内容也算首字（推理模型先吐思考再吐正文）
                markTtfb()
                reasoning.append(chunk.text)
                reasoningDirty = true
                val now = SystemClock.elapsedRealtime()
                if (now - lastReasoningSentAt >= throttleMs(reasoning.length)) {
                    flushReasoning()
                    lastReasoningSentAt = now
                }
            }
            is AIStreamChunk.Retrying -> {
                retryAttempts = maxOf(retryAttempts, chunk.attempt)
                reset()
                emit(AgentEvent.Retrying(chunk.attempt, chunk.maxRetries, chunk.error))
            }
            is AIStreamChunk.KeySwitched -> {
                reset()
                emit(AgentEvent.KeySwitched(chunk.newIndex, chunk.total))
            }
            is AIStreamChunk.Final -> {
                // 纯工具调用轮没有文本/思考增量，Final 是首个内容事件，兜底记为 TTFB
                markTtfb()
                durationElapsed = SystemClock.elapsedRealtime() - requestStartElapsed
                finalResponse = chunk.response
                // delta 丢帧时累积文本只是完整内容的前缀：用 Final 补齐尾部，
                // 否则 UI 展示/落库的文本比模型实际产出少一截。
                mergeFinal(text, chunk.response.content, baseText)?.let {
                    text.setLength(0)
                    text.append(it)
                    textDirty = true
                }
                mergeFinal(reasoning, chunk.response.reasoning.orEmpty(), baseReasoning)?.let {
                    reasoning.setLength(0)
                    reasoning.append(it)
                    reasoningDirty = true
                }
            }
            is AIStreamChunk.ToolCallDeclared -> {
                // 工具名先于参数到达：立刻告诉 UI「模型准备调什么」，
                // 免得长参数流式期间一直停在「正在思考」。
                markTtfb()
                emit(AgentEvent.ToolCallPreparing(chunk.name))
            }
        }
    }

    /**
     * 循环重试前截断复读部分、保留有效前缀：已生成内容不清空，
     * 后续续跑增量直接接在前缀后面累积与推送。
     */
    suspend fun trimTo(reasoningLimit: Long?, textLimit: Long?) {
        reasoningLimit?.let {
            reasoning.setLength(it.coerceIn(0L, reasoning.length.toLong()).toInt())
            reasoningDirty = true
        }
        textLimit?.let {
            text.setLength(it.coerceIn(0L, text.length.toLong()).toInt())
            textDirty = true
        }
        finalResponse = null
        baseText = text.toString()
        baseReasoning = reasoning.toString()
        flush()
    }

    /** 补发窗口内压着的最后一段文本（流结束时调用）。 */
    suspend fun flush() {
        flushText()
        flushReasoning()
    }

    fun generationWindowMillis(totalDurationMillis: Int?): Int? {
        val ttfb = ttfbElapsed ?: return null
        val duration = totalDurationMillis ?: return null
        return (duration - ttfb.toInt()).takeIf { it > 0 }
    }

    /** 累积与 Final 完整文本合并；无变化返回 null。分叉时以 Final 为准。
     * [base] 非空（循环重试保留前缀）时 Final 只含续跑段，合并结果拼回前缀。 */
    private fun mergeFinal(accumulated: StringBuilder, final: String, base: String = ""): String? {
        val current = accumulated.toString()
        val merged = when {
            final.isEmpty() || current == final -> current
            base.isNotEmpty() && !final.startsWith(base) -> {
                val continuation = current.removePrefix(base)
                when {
                    final.startsWith(continuation) -> base + final
                    continuation.startsWith(final) -> current
                    else -> base + final
                }
            }
            current.isEmpty() -> final
            final.startsWith(current) -> final
            current.startsWith(final) -> current
            else -> final
        }
        return merged.takeIf { it != current }
    }

    private fun markTtfb() {
        if (ttfbElapsed == null) {
            ttfbElapsed = SystemClock.elapsedRealtime() - requestStartElapsed
        }
    }

    /** 重试/换 Key 后重放：丢弃已推送内容，避免新旧文本拼接。 */
    private fun reset() {
        text.setLength(0)
        reasoning.setLength(0)
        baseText = ""
        baseReasoning = ""
        // 上一尝试的 Final 不能留给重试后的记录：否则用量按旧响应重复/错记。
        finalResponse = null
        textDirty = false
        reasoningDirty = false
        ttfbElapsed = null
        durationElapsed = null
        lastTextSentAt = 0L
        lastReasoningSentAt = 0L
    }

    private suspend fun flushText() {
        if (!textDirty) return
        textDirty = false
        emit(AgentEvent.AssistantDelta(materialize(text), responseMessageId))
    }

    private suspend fun flushReasoning() {
        if (!reasoningDirty) return
        reasoningDirty = false
        emit(AgentEvent.ReasoningDelta(materialize(reasoning), responseMessageId))
    }
}
