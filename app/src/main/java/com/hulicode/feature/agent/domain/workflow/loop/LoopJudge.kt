package com.hulicode.feature.agent.domain.workflow.loop

import com.hulicode.feature.agent.domain.preferences.LoopDetectionMode
import com.hulicode.feature.agent.domain.preferences.ReasoningLoopDefaults

/** 辅助模型对疑似重复的判定结论。 */
data class LoopJudgeVerdict(
    val isLoop: Boolean,
    val reason: String
)

/** 疑似命中后的最终动作。 */
enum class LoopJudgeAction {
    /** 判定正常：继续原流，不丢已生成内容。 */
    CONTINUE,

    /** 确认循环（或本地降级判定）：保留上下文与有效内容，追加防循环指令自动重试本轮。 */
    AUTO_RETRY,

    /** 自动重试已达上限：停止并提示用户。 */
    STOP
}

/**
 * 辅助模型判定重复思考的纯逻辑：提示词构造、回复解析与动作决策。
 * 调用方负责真正发请求与写日志；这里不依赖 Android 与网络，可直接单测。
 */
object LoopJudge {

    /** 日志标签：设置里的判定日志与日志页搜索都按此过滤。 */
    const val LOG_TAG = "LoopJudge"

    /** 发给辅助模型的疑似片段尾部最大字符数。 */
    const val MAX_EXCERPT_CHARS = 4_000

    const val SYSTEM_PROMPT =
        "你是一个输出质量判定器。判断给定的模型思考/正文片段是否陷入重复循环" +
            "（同一句话、同一段内容反复复读、原地打转无新进展）。" +
            "正常思考即使有少量重复、引用代码/路径/列表/原文、逐步推进、每段有新信息，都算正常；" +
            "只有同一内容反复出现且无新进展才算循环。拿不准时判正常。" +
            "只回复一行 JSON，不要输出其他内容：{\"loop\": true/false, \"reason\": \"简短理由\"}"

    /** 构造判定请求的用户消息：触发规则 + 疑似片段尾部（限长）。 */
    fun buildPrompt(kind: String, channelLabel: String, tail: String): String {
        val excerpt = tail.takeLast(MAX_EXCERPT_CHARS)
        return "本地规则疑似命中：kind=$kind，通道=$channelLabel。\n" +
            "以下是该通道最近输出的尾部片段，请判断是否陷入重复循环：\n---\n$excerpt\n---"
    }

    /**
     * 解析辅助模型回复。优先 JSON 的 loop 字段，其次明确结论词；
     * 解析不出来返回 null，调用方按本地规则降级处理。
     */
    fun parseVerdict(reply: String): LoopJudgeVerdict? {
        val text = reply.trim()
        if (text.isEmpty()) return null
        // 容错：代码围栏、loop 为字符串、verdict/isLoop 字段名。
        val jsonLoop = Regex(
            """"(?:loop|isLoop|is_loop|verdict)"\s*:\s*"?(true|false|yes|no)"?""",
            RegexOption.IGNORE_CASE
        ).find(text)?.groupValues?.get(1)?.lowercase()
            ?.let { if (it == "yes") "true" else if (it == "no") "false" else it }
        val reason = Regex(""""reason"\s*:\s*"((?:\\.|[^"\\])*)"""")
            .find(text)?.groupValues?.get(1)
            ?.replace("\\\"", "\"")?.replace("\\\\", "\\")?.trim().orEmpty()
        if (jsonLoop != null) {
            return LoopJudgeVerdict(isLoop = jsonLoop == "true", reason = reason)
        }
        val lower = text.lowercase()
        return when {
            text.contains("正常") || lower.contains("not a loop") || lower.contains("no loop") ||
                listOf("不循环", "未循环", "没有循环", "无循环", "不是循环", "未陷入", "没有陷入", "并非循环", "不存在循环")
                    .any { text.contains(it) } ->
                LoopJudgeVerdict(isLoop = false, reason = text.take(200))
            text.contains("循环") ->
                LoopJudgeVerdict(isLoop = true, reason = text.take(200))
            else -> null
        }
    }

    /** 本次疑似是否需要发辅助模型确认。 */
    fun needsJudge(mode: LoopDetectionMode, hasJudgeModel: Boolean): Boolean =
        mode != LoopDetectionMode.LOCAL_ONLY && hasJudgeModel

    /**
     * 汇总动作：辅助判定正常→继续原流；确认循环或本地降级→自动重试，
     * 同一轮自动重试达到上限后才停止。verdict 为 null 表示本地判定/辅助失败降级。
     */
    fun decide(verdict: LoopJudgeVerdict?, autoRetriesUsed: Int): LoopJudgeAction = when {
        verdict != null && !verdict.isLoop -> LoopJudgeAction.CONTINUE
        autoRetriesUsed < ReasoningLoopDefaults.MAX_AUTO_RETRIES_PER_TURN -> LoopJudgeAction.AUTO_RETRY
        else -> LoopJudgeAction.STOP
    }
}
