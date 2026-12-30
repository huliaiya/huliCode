package com.hulicode.feature.agent.domain.workflow

import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.prompt.SkillPrompt
import com.hulicode.feature.agent.domain.provider.AIResponse
import com.hulicode.feature.agent.domain.token.TokenModelFamily
import com.hulicode.feature.agent.domain.token.TokenTextEstimator
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ToolSchemaCache
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import com.hulicode.feature.agent.domain.tool.ToolCall
import com.hulicode.feature.agent.domain.tool.modelToolResultText
import com.hulicode.feature.agent.domain.provider.model.ModelContextPolicy
import com.google.gson.Gson
import java.io.Writer

object ContextTokenEstimator {
    private val gson = Gson()
    private const val TOOL_CALL_SEPARATOR = ", "
    private val toolTokenCache = Collections.synchronizedMap(WeakHashMap<AgentTool, MutableMap<Int, Int>>())

    /**
     * 单条消息估算缓存：按对象身份键控、弱引用回收。
     * 此前直接以 AgentMessage 为 WeakHashMap 键：data class 的
     * hashCode/equals 要遍历正文、工具入参与图片 base64，数百条大消息
     * 每轮查缓存先付一遍全文哈希，缓存收益被键成本吃掉。身份键只用
     * identityHashCode + 引用相等；内容相同的不同对象各自估算一次。
     */
    private class IdentityKey(
        referent: AgentMessage,
        queue: ReferenceQueue<AgentMessage>
    ) : WeakReference<AgentMessage>(referent, queue) {
        private val hash = System.identityHashCode(referent)
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean =
            this === other || (other is IdentityKey && get() != null && get() === other.get())
    }

    private val messageCacheQueue = ReferenceQueue<AgentMessage>()
    private val messageTokenCache =
        HashMap<IdentityKey, MutableMap<Int, Int>>()

    private fun expungeMessageCache() {
        while (true) {
            val stale = messageCacheQueue.poll() ?: break
            messageTokenCache.remove(stale)
        }
    }

    private fun cachedMessageTokens(message: AgentMessage, charsPerToken: Int): Int? =
        synchronized(messageTokenCache) {
            expungeMessageCache()
            messageTokenCache[IdentityKey(message, messageCacheQueue)]?.get(charsPerToken)
        }

    private fun cacheMessageTokens(message: AgentMessage, charsPerToken: Int, total: Int) {
        synchronized(messageTokenCache) {
            expungeMessageCache()
            // 有界兜底：弱引用回收不及（历史对象被长驻引用）时整表清掉重建，
            // 不让缓存本身成为内存增长源。
            if (messageTokenCache.size > MAX_MESSAGE_TOKEN_CACHE_ENTRIES) {
                messageTokenCache.clear()
            }
            messageTokenCache.getOrPut(IdentityKey(message, messageCacheQueue)) {
                mutableMapOf()
            }[charsPerToken] = total
        }
    }

    private const val MAX_MESSAGE_TOKEN_CACHE_ENTRIES = 4096

    private fun toolTokenCount(tool: AgentTool, charsPerToken: Int): Int {
        val perChars = synchronized(toolTokenCache) { toolTokenCache.getOrPut(tool) { mutableMapOf() } }
        return synchronized(perChars) {
            perChars.getOrPut(charsPerToken) {
                val counter = CharCountingWriter()
                counter.appendText(tool.name)
                counter.appendText(tool.description)
                counter.appendText(ToolSchemaCache.schemaJson(tool))
                counter.tokenCount(charsPerToken) + 16
            }
        }
    }

    data class Breakdown(val system: Int, val skills: Int, val conversation: Int) {
        val total: Int get() = (system.toLong() + skills + conversation).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /** 工具定义计入系统固定开销；用完整提示与基线的差额计技能，避免分段取整偏差。 */
    internal fun breakdown(prompt: SkillPrompt, messages: List<AgentMessage>, tools: List<AgentTool>): Breakdown {
        val system = estimate(prompt.base, emptyList(), tools)
        val skills = if (prompt.versions.isEmpty()) 0 else estimate(prompt.text, emptyList(), tools) - system
        return Breakdown(system, skills, estimate("", messages, emptyList()))
    }

    fun estimate(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        charsPerToken: Int = ModelContextPolicy.CHARS_PER_TOKEN
    ): Int {
        val total = ModelContextPolicy.estimateTextTokens(systemPrompt, charsPerToken).toLong() +
            tools.sumOf { tool -> toolTokenCount(tool, charsPerToken).toLong() } +
            messages.sumOf { estimate(it, charsPerToken).toLong() }
        return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    fun estimate(message: AgentMessage, charsPerToken: Int = ModelContextPolicy.CHARS_PER_TOKEN): Int {
        cachedMessageTokens(message, charsPerToken)?.let { return it }
        val counter = CharCountingWriter()
        val images: Int
        when (message) {
            is AgentMessage.UserMessage -> {
                counter.appendText(message.content)
                images = message.images.size
            }
            is AgentMessage.AssistantMessage -> {
                counter.appendText(message.content)
                counter.appendText(message.reasoning)
                message.toolCalls.forEachIndexed { index, call ->
                    if (index > 0) counter.appendText(TOOL_CALL_SEPARATOR)
                    counter.appendText(call.name)
                    counter.appendText(kotlinx.serialization.json.JsonObject(call.arguments).toString())
                }
                images = message.images.size
            }
            is AgentMessage.ToolResultMessage -> {
                counter.appendText(message.toolName)
                counter.appendText(message.modelResult ?: modelToolResultText(message.toolName, message.result) ?: message.result)
                images = message.images.size
            }
        }
        val total = (counter.tokenCount(charsPerToken).toLong() + images * 4_096L + 12)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        cacheMessageTokens(message, charsPerToken, total)
        return total
    }

    /**
     * 请求级估算：按 New API tokenkit 口径合并 systemPrompt、消息文本与工具定义后
     * 一次加权估算；仅 OpenAI 家族叠加固定开销（工具 8 / 消息 3 / 请求 3），图片每张 4096。
     * 只用于上游未返回 usage 时的统计兜底；请求前预算仍走保守的 [estimate]。
     */
    fun estimateRequest(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        model: String?
    ): Int {
        val family = TokenTextEstimator.familyOf(model)
        val text = buildList {
            if (systemPrompt.isNotEmpty()) add(systemPrompt)
            messages.forEach { message -> add(messageText(message)) }
            tools.forEach { tool ->
                add(tool.name)
                if (tool.description.isNotEmpty()) add(tool.description)
                add(ToolSchemaCache.schemaJson(tool))
            }
        }.joinToString("\n")
        val messageCount = messages.size + if (systemPrompt.isNotEmpty()) 1 else 0
        val overhead = if (family == TokenModelFamily.OPENAI) {
            tools.size.toLong() * 8 + messageCount.toLong() * 3 + 3
        } else {
            0L
        }
        val imageTokens = messages.sumOf { imageCount(it).toLong() } * 4_096L
        return (TokenTextEstimator.estimate(text, family).toLong() + overhead + imageTokens)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
    }

    /** 单条消息的模型家族加权估算；图片仍按每张 4096 计。 */
    fun estimate(message: AgentMessage, model: String?): Int =
        (TokenTextEstimator.estimate(messageText(message), model).toLong() + imageCount(message).toLong() * 4_096L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()

    private fun imageCount(message: AgentMessage): Int = when (message) {
        is AgentMessage.UserMessage -> message.images.size
        is AgentMessage.AssistantMessage -> message.images.size
        is AgentMessage.ToolResultMessage -> message.images.size
    }

    private fun messageText(message: AgentMessage): String = when (message) {
        is AgentMessage.UserMessage -> "user\n${message.content}"
        is AgentMessage.AssistantMessage -> buildString {
            append("assistant\n").append(message.content)
            if (message.reasoning.isNotEmpty()) append('\n').append(message.reasoning)
            message.toolCalls.forEach { call ->
                append('\n').append(call.name).append(' ').append(kotlinx.serialization.json.JsonObject(call.arguments).toString())
            }
        }
        is AgentMessage.ToolResultMessage -> buildString {
            append("tool\n").append(message.toolName).append('\n')
            append(message.modelResult ?: modelToolResultText(message.toolName, message.result) ?: message.result)
        }
    }

    /**
     * 有上游实测用量时以它为锚点，只把锚点之后新增内容的估算增量叠上去；
     * 不能再和整体估算取大——固定开销（系统提示词与工具定义）的估算偏高时，
     * 取大会让真实 10k 的上下文被判成超预算。
     */
    fun calibrated(estimated: Int, baselineEstimate: Int, baselineUsage: Int): Int =
        when {
            baselineUsage <= 0 -> estimated
            baselineEstimate <= 0 -> maxOf(estimated, baselineUsage)
            estimated >= baselineEstimate ->
                (baselineUsage.toLong() + (estimated.toLong() - baselineEstimate))
                    .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            else ->
                // 历史变小（压缩/回滚/删消息）时按比例回落：此前增量钳零，
                // 预测永远不低于旧实测，压完仍按旧体量触发压缩/瘦身。
                (baselineUsage.toLong() * estimated / baselineEstimate)
                    .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

    /** 一次调用的 token 用量解析结果；[estimated] 表示输入/输出至少一项来自本地估算。 */
    data class TokenUsageResolution(
        val inputTokens: Int,
        val outputTokens: Int,
        val estimated: Boolean
    )

    /** 按助手消息的正文、思考与工具调用参数做模型家族加权估算。 */
    fun estimateAssistantOutput(
        content: String,
        reasoning: String,
        toolCalls: List<ToolCall>,
        model: String? = null
    ): Int {
        val text = buildString {
            append(content)
            if (reasoning.isNotEmpty()) append('\n').append(reasoning)
            toolCalls.forEach { call -> append('\n').append(call.name).append(' ').append(kotlinx.serialization.json.JsonObject(call.arguments).toString()) }
        }
        return TokenTextEstimator.estimate(text, model)
    }

    /**
     * 解析本次调用的输入/输出用量：上游给出完整实测时直接采用；失败且无输出内容时
     * 返回 reported（保留非零实测、不做估算）；其余情况只对缺失项调用估算。
     */
    fun resolveUsage(
        reported: AIResponse?,
        status: String,
        hasOutputContent: Boolean,
        estimateInput: () -> Int,
        estimateOutput: () -> Int
    ): TokenUsageResolution {
        val reportedInput = reported?.inputTokens ?: 0
        val reportedOutput = reported?.outputTokens ?: 0
        if (reportedInput > 0 && reportedOutput > 0) {
            return TokenUsageResolution(reportedInput, reportedOutput, estimated = false)
        }
        if (status == "error" && !hasOutputContent) {
            return TokenUsageResolution(reportedInput, reportedOutput, estimated = false)
        }
        val inputMissing = reportedInput <= 0
        val outputMissing = reportedOutput <= 0
        return TokenUsageResolution(
            inputTokens = if (inputMissing) estimateInput() else reportedInput,
            outputTokens = if (outputMissing && hasOutputContent) estimateOutput() else reportedOutput,
            estimated = inputMissing || (outputMissing && hasOutputContent)
        )
    }

    /**
     * 只累计字符类别、不保存正文，供 Gson 流式写入 schema / 工具参数，避免先拼出超大 JSON 字符串。
     * 必须覆写 String 区间、CharArray 与单字符写入：Writer 的默认 String 实现会先复制成 CharArray，
     * 面对大结果仍会多一份完整拷贝。
     */
    private class CharCountingWriter : Writer() {
        private var ascii = 0
        private var nonAscii = 0

        fun appendText(text: String) {
            write(text)
        }

        fun tokenCount(charsPerToken: Int): Int =
            ModelContextPolicy.estimateTokens(ascii, charsPerToken) + nonAscii

        override fun write(cbuf: CharArray, off: Int, len: Int) {
            for (i in off until off + len) count(cbuf[i])
        }

        override fun write(str: String) {
            write(str, 0, str.length)
        }

        override fun write(str: String, off: Int, len: Int) {
            for (i in off until off + len) count(str[i])
        }

        override fun write(c: Int) {
            count(c.toChar())
        }

        override fun flush() = Unit

        override fun close() = Unit

        private fun count(c: Char) {
            if (c.code < 128) ascii++ else nonAscii++
        }
    }
}
