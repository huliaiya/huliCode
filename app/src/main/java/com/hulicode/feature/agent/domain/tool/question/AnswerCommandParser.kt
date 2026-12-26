package com.hulicode.feature.agent.domain.tool.question

/**
 * `/answer` 回答指令解析（桥接与应用内共用，避免两边格式不一致）。
 *
 * 容错格式：`/answer 1`、`/answer1:自定义内容`、`/answer 1:自定义内容`、
 * `/answer 1：自定义内容`、`/answer1：自定义内容`、`/回答1:自定义内容`、
 * `/answer 自定义内容`（单题直接作自定义回答）。多题用逗号分隔各题答案，
 * 自定义内容里的逗号不切分（冒号后整段归当前题，见 [parseAnswers]）。
 */
object AnswerCommandParser {

    private val COMMAND_REGEX = Regex("""^/(?:answer|回答)(?=$|[\s\d:：])(.*)$""", RegexOption.IGNORE_CASE)

    /** 是回答指令则返回其参数部分（可为空串），否则返回 null。 */
    fun extractArg(text: String): String? {
        val match = COMMAND_REGEX.matchEntire(text.trim()) ?: return null
        return match.groupValues[1].trim()
    }

    fun isAnswerCommand(text: String): Boolean = extractArg(text) != null

    /**
     * 把参数解析成各题回答；失败时 second 为给用户看的错误说明。
     * 自定义回答（冒号后内容）整段保留，含逗号；多题时以「序号:」标记切分下一题。
     */
    fun parseAnswers(input: String, questions: List<QuestionItem>): Pair<List<SingleAnswer>, String?> {
        val raw = input.trim()
        if (raw.isEmpty()) return emptyList<SingleAnswer>() to "用法：/answer 1 或 /answer 1:你的内容（多题用逗号分隔）"
        val segments = splitSegments(raw, questions.size)
        val answers = mutableListOf<SingleAnswer>()
        for (index in questions.indices) {
            val question = questions[index]
            val segment = segments.getOrNull(index)
                ?: return emptyList<SingleAnswer>() to "还有 ${questions.size - index} 个问题没回答，用逗号分隔各题答案。"
            val colon = segment.indexOfFirst { it == ':' || it == '：' }
            if (colon >= 0) {
                val custom = segment.substring(colon + 1).trim()
                if (custom.isEmpty()) return emptyList<SingleAnswer>() to "第 ${index + 1} 题的自定义回答是空的。"
                answers += SingleAnswer(question.question, emptyList(), custom)
                continue
            }
            // 「1 自定义内容」（序号后空格跟文字）同样作自定义回答，去掉序号前缀。
            Regex("""^\d+\s+(\D.*)$""", RegexOption.DOT_MATCHES_ALL).matchEntire(segment)?.let {
                answers += SingleAnswer(question.question, emptyList(), it.groupValues[1].trim())
                continue
            }
            val picked = segment.split(Regex("[\\s、]+")).mapNotNull { it.toIntOrNull() }
            if (picked.isEmpty() || picked.size != segment.split(Regex("[\\s、]+")).count { it.isNotEmpty() }) {
                answers += SingleAnswer(question.question, emptyList(), segment)
                continue
            }
            val labels = mutableListOf<String>()
            for (num in picked) {
                val option = question.options.getOrNull(num - 1)
                    ?: return emptyList<SingleAnswer>() to "第 ${index + 1} 题没有序号 $num 的选项（共 ${question.options.size} 个）。"
                labels += option.label
            }
            if (!question.multiSelect && labels.size > 1) {
                return emptyList<SingleAnswer>() to "第 ${index + 1} 题只能选一个。"
            }
            answers += SingleAnswer(question.question, labels)
        }
        return answers to null
    }

    /**
     * 切分各题答案：单题不切分（自定义内容含逗号也完整保留）；
     * 多题按逗号切，但冒号后的自定义内容中逗号后若不是「序号:」标记则不切。
     */
    private fun splitSegments(raw: String, questionCount: Int): List<String> {
        if (questionCount <= 1) return listOf(raw)
        val segments = mutableListOf<String>()
        var current = StringBuilder()
        var inCustom = false
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == ':' || c == '：') inCustom = true
            if ((c == ',' || c == '，') && segments.size < questionCount - 1) {
                val rest = raw.substring(i + 1).trimStart()
                // 自定义内容中：只有逗号后紧跟「序号:」才视为下一题，否则逗号属于内容。
                if (!inCustom || Regex("""^\d+\s*[:：]""").containsMatchIn(rest) ||
                    Regex("""^\d+\s*([,，]|$)""").containsMatchIn(rest)
                ) {
                    segments += current.toString().trim()
                    current = StringBuilder()
                    inCustom = false
                    i++
                    continue
                }
            }
            current.append(c)
            i++
        }
        segments += current.toString().trim()
        return segments.filter { it.isNotEmpty() }
    }
}
