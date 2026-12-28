package com.hulicode.feature.agent.domain.workflow.loop

/**
 * 流式输出通道：思考与正文各自独立检测，互不污染窗口。
 */
enum class LoopChannel(val label: String) {
    REASONING("reasoning"),
    TEXT("text")
}

/**
 * 一次循环检测命中。纯数据类，不依赖 Android。
 *
 * @param trimRawLength 该通道原始字符的裁剪位置：保留此前内容，丢弃从该位置起的复读部分。
 * @param triggerRawLength 命中时该通道已累计的原始字符数。
 */
data class LoopDetection(
    val channel: LoopChannel,
    val kind: String,
    val excerpt: String,
    val trimRawLength: Long,
    val triggerRawLength: Long
)

/** 单次增量输入的处理结果：是否命中循环，以及该增量是否带来新的信息量（供无进展看门狗判断）。 */
data class StreamLoopUpdate(
    val detection: LoopDetection? = null,
    val novelInfo: Boolean = false
)

/**
 * 流式早检测阈值。默认值写在 [StreamLoopConfig] 里，调用方可按场景覆盖。
 *
 * 规则与默认阈值（宁可晚打断真复读，也不要误杀正常对话）：
 * 1. 滑动窗口最近 [windowChars]（1200）字内，同一长句/片段（至少 [minSegmentChars] 字）
 *    重复 [repeatSegmentCount]（6）次；
 * 2. 连续 [consecutiveSimilarCount]（3）个较长增量块归一化后相似度 >= [consecutiveSimilarity]（0.96）；
 * 3. 同一长短语周期性出现 [phrasePeriodicCount]（8）次以上（短语长度 >= [phraseMinChars]（16），
 *    且相邻出现间隔接近；含数字/下划线/路径符号的标识符片段不参与）。
 * 另外，部分上游会把思考以「累计快照」形式反复发送（每个增量包含此前全部内容），
 * 检测前先把累计快照折算成真正的增量，避免把上游重发误判成模型复读。
 *
 * 误判保护：``` 代码块内、markdown 列表行（`- ` / `* ` / `+ ` / `1. ` / `1、`）、
 * 表格行（`|` 开头）、日志/时间戳行（`INFO`、`[12:34:56]`、`2026-01-01` 等）与编号行
 * 不参与自然语言重复判定（代码块围栏行本身也被跳过）。
 *
 * 实现轻量：每个通道维护最近 200 字的滑动窗口、增量 n-gram 哈希计数与句子/短语计数，
 * 逐字符处理，无正则全文扫描。
 */
data class StreamLoopConfig(
    val windowChars: Int = 1200,
    val repeatSegmentCount: Int = 6,
    val minSegmentChars: Int = 10,
    val maxClauseChars: Int = 160,
    val consecutiveSimilarity: Double = 0.96,
    val minSimilarChunkChars: Int = 24,
    val consecutiveSimilarCount: Int = 3,
    val phrasePeriodicCount: Int = 8,
    val phraseMinChars: Int = 16,
    val maxExcerptChars: Int = 160
) {
    init {
        require(windowChars >= 32) { "windowChars 不能小于 32" }
        require(repeatSegmentCount >= 2) { "repeatSegmentCount 不能小于 2" }
        require(phrasePeriodicCount >= 2) { "phrasePeriodicCount 不能小于 2" }
        require(consecutiveSimilarity in 0.0..1.0) { "consecutiveSimilarity 需在 0..1 之间" }
    }
}

/**
 * 流式循环检测器：输入思考与正文各自增量（或累计）文本，命中即返回 [LoopDetection]。
 *
 * 纯 Kotlin、无挂起与平台依赖，可直接单测；[onReasoningCumulative] / [onTextCumulative]
 * 接受完整累计文本，内部换算增量，适配用 StringBuilder 累积的调用方。
 */
class StreamLoopDetector(
    private val config: StreamLoopConfig = StreamLoopConfig()
) {
    private val reasoning = ChannelState(LoopChannel.REASONING, config)
    private val text = ChannelState(LoopChannel.TEXT, config)

    fun onReasoningDelta(delta: String): StreamLoopUpdate = reasoning.acceptDelta(delta)

    fun onTextDelta(delta: String): StreamLoopUpdate = text.acceptDelta(delta)

    fun onReasoningCumulative(cumulative: String): StreamLoopUpdate = reasoning.acceptCumulative(cumulative)

    fun onTextCumulative(cumulative: String): StreamLoopUpdate = text.acceptCumulative(cumulative)

    fun reset() {
        reasoning.reset()
        text.reset()
    }

    /** 通道当前累计的原始字符数（用于日志/断言）。 */
    fun rawLength(channel: LoopChannel): Long = when (channel) {
        LoopChannel.REASONING -> reasoning.rawLength
        LoopChannel.TEXT -> text.rawLength
    }

    private data class Occurrence(val cleanStart: Long, val rawStart: Long)

    private class ChannelState(
        private val channel: LoopChannel,
        private val config: StreamLoopConfig
    ) {
        var rawLength: Long = 0L
            private set

        private var cumulativeProcessed = 0

        // 当前行状态：代码块围栏、列表/表格/日志行识别
        private var inCodeBlock = false
        private val lineBuffer = StringBuilder()
        private var lineExcluded = false
        private var lineIncluded = false
        private var lineIsFence = false

        // 最近 windowChars 个归一化字符及其原始位置
        private val windowText = StringBuilder()
        private val windowRaw = ArrayDeque<Long>()
        private var cleanTotal: Long = 0L
        private var cleanBase: Long = 0L

        // 同一句/片段重复计数
        private val clause = StringBuilder()
        private var clauseRawStart = -1L
        private val clauseOccurrences = HashMap<String, ArrayDeque<Occurrence>>()
        private val clauseOrder = ArrayDeque<Pair<String, Occurrence>>()

        // 周期短语 n-gram 增量哈希计数
        private val phraseOccurrences = HashMap<Long, ArrayDeque<Occurrence>>()
        private val phraseOrder = ArrayDeque<Pair<Long, Occurrence>>()

        // 连续增量块相似度
        private var lastDeltaNorm: String? = null
        private var similarStreak = 0

        // 上一原始增量：识别上游累计快照重发
        private var lastRawDelta: String? = null

        private var pendingDetection: LoopDetection? = null

        fun acceptCumulative(cumulative: String): StreamLoopUpdate {
            if (cumulative.length < cumulativeProcessed) reset()
            val delta = if (cumulativeProcessed == 0) cumulative else cumulative.substring(cumulativeProcessed)
            cumulativeProcessed = cumulative.length
            return acceptDelta(delta)
        }

        fun acceptDelta(rawDelta: String): StreamLoopUpdate {
            // 累计快照去重：新增量以旧增量为前缀且更长时，只处理新增后缀。
            // 与旧增量完全相同不忽略——那也可能是模型真的在复读同一块内容。
            val previousRaw = lastRawDelta
            if (previousRaw != null && previousRaw.length >= 32) {
                if (rawDelta.length > previousRaw.length && rawDelta.startsWith(previousRaw)) {
                    lastRawDelta = rawDelta
                    return acceptDeltaInternal(rawDelta.substring(previousRaw.length))
                }
            }
            lastRawDelta = rawDelta
            return acceptDeltaInternal(rawDelta)
        }

        private fun acceptDeltaInternal(delta: String): StreamLoopUpdate {
            pendingDetection = null
            val beforeWindow = windowText.toString()
            val rawBeforeDelta = rawLength
            val deltaClean = StringBuilder()

            for (ch in delta) {
                val rawIndex = rawLength
                rawLength++
                processRawChar(ch, rawIndex, deltaClean)
            }

            val deltaNorm = deltaClean.toString()
            val detection = pendingDetection ?: detectSimilarChunks(deltaNorm, rawBeforeDelta)
            pendingDetection = null
            val novel = hasNovelInfo(deltaNorm, beforeWindow)
            return StreamLoopUpdate(detection, novel)
        }

        fun reset() {
            rawLength = 0L
            cumulativeProcessed = 0
            inCodeBlock = false
            lineBuffer.setLength(0)
            lineExcluded = false
            lineIncluded = false
            lineIsFence = false
            windowText.setLength(0)
            windowRaw.clear()
            cleanTotal = 0L
            cleanBase = 0L
            clause.setLength(0)
            clauseRawStart = -1L
            clauseOccurrences.clear()
            clauseOrder.clear()
            phraseOccurrences.clear()
            phraseOrder.clear()
            lastDeltaNorm = null
            similarStreak = 0
            lastRawDelta = null
            pendingDetection = null
        }

        /** 当前行去首部空白后是否以代码围栏开头；逐字扫描不分配字符串（本函数逐字调用）。 */
        private fun lineStartsWithFence(): Boolean {
            var i = 0
            while (i < lineBuffer.length && lineBuffer[i].isWhitespace()) i++
            return lineBuffer.length - i >= 3 &&
                lineBuffer[i] == '`' && lineBuffer[i + 1] == '`' && lineBuffer[i + 2] == '`'
        }

        private fun processRawChar(ch: Char, rawIndex: Long, deltaClean: StringBuilder) {
            if (ch == '\n') {
                if (lineStartsWithFence()) inCodeBlock = !inCodeBlock
                if (lineIncluded && !lineExcluded) finalizeClause()
                lineBuffer.setLength(0)
                lineExcluded = false
                lineIncluded = false
                lineIsFence = false
                return
            }
            if (lineBuffer.length < 160) lineBuffer.append(ch)

            // 行分类只在未定阶段需要整行前缀；定性后逐字 trimStart().toString() 是纯分配浪费，
            // 深度思考快速吐字时每字一次、退到后台也照跑。已排除的行直接跳过，已纳入的行
            // 只需复查围栏前缀。
            if (!lineIncluded && !lineExcluded) {
                val trimmed = lineBuffer.trimStart().toString()
                when {
                    trimmed.startsWith("```") -> {
                        lineIsFence = true
                        lineExcluded = true
                    }
                    inCodeBlock -> lineExcluded = true
                    isExcludedLine(trimmed) -> lineExcluded = true
                    couldBeExcludedPrefix(trimmed) -> Unit
                    else -> lineIncluded = true
                }
            } else if (lineIncluded && lineStartsWithFence()) {
                // 极端情况：行首曾判定为正文，后续才出现围栏前缀；整行按围栏处理。
                lineIncluded = false
                lineIsFence = true
                lineExcluded = true
            }

            if (lineIncluded && !lineExcluded && !lineIsFence) {
                processNaturalChar(ch, rawIndex, deltaClean)
            }
        }

        private fun processNaturalChar(ch: Char, rawIndex: Long, deltaClean: StringBuilder) {
            if (ch in CLAUSE_DELIMITERS) {
                finalizeClause()
                return
            }
            if (ch.isWhitespace()) return
            val norm = ch.lowercaseChar()
            if (clause.length >= config.maxClauseChars) {
                clause.setLength(0)
                clauseRawStart = rawIndex
            } else if (clause.isEmpty()) {
                clauseRawStart = rawIndex
            }
            clause.append(norm)
            deltaClean.append(norm)
            appendCleanChar(norm, rawIndex)
        }

        private fun appendCleanChar(norm: Char, rawIndex: Long) {
            cleanTotal++
            windowText.append(norm)
            windowRaw.addLast(rawIndex)
            if (windowText.length > config.windowChars) {
                windowText.delete(0, 1)
                windowRaw.removeFirst()
                cleanBase++
            }
            updatePhraseNgram()
            prunePhraseWindow()
            if (pendingDetection == null) detectExactCycle()
            if (pendingDetection == null) detectPeriodicPhrase()
        }

        private fun updatePhraseNgram() {
            val phraseLen = config.phraseMinChars
            if (windowText.length < phraseLen) return
            val startLocal = windowText.length - phraseLen
            val hash = hashChars(windowText, startLocal, phraseLen)
            val occurrence = Occurrence(
                cleanStart = cleanBase + startLocal,
                rawStart = windowRaw.elementAt(startLocal)
            )
            phraseOccurrences.getOrPut(hash) { ArrayDeque() }.addLast(occurrence)
            phraseOrder.addLast(hash to occurrence)
        }

        private fun prunePhraseWindow() {
            while (phraseOrder.isNotEmpty() && phraseOrder.first().second.cleanStart < cleanBase) {
                val (hash, occurrence) = phraseOrder.removeFirst()
                val deque = phraseOccurrences[hash] ?: continue
                if (deque.firstOrNull() == occurrence) deque.removeFirst() else deque.remove(occurrence)
                if (deque.isEmpty()) phraseOccurrences.remove(hash)
            }
        }

        private fun detectPeriodicPhrase() {
            val phraseLen = config.phraseMinChars
            if (windowText.length < phraseLen) return
            val suffixStart = windowText.length - phraseLen
            // 文件路径、函数名、版本号等标识符天然重复，不按自然语言复读处理。
            // 逐字判定不切子串：本函数每个新字都跑，切串分配是快速吐字时的主要浪费。
            for (i in suffixStart until windowText.length) {
                val c = windowText[i]
                if (c.isDigit() || c == '_' || c == '/' || c == '.' || c == '`') return
            }
            val hash = hashChars(windowText, suffixStart, phraseLen)
            val deque = phraseOccurrences[hash] ?: return
            if (deque.size < config.phrasePeriodicCount) return

            val minStart = cleanBase
            val matches = deque.filter { occurrence ->
                val local = (occurrence.cleanStart - minStart).toInt()
                local >= 0 && local + phraseLen <= windowText.length &&
                    charRangeEquals(windowText, local, suffixStart, phraseLen)
            }
            if (matches.size < config.phrasePeriodicCount) return
            val recent = matches.takeLast(config.phrasePeriodicCount)
            if (!isPeriodic(recent)) return
            // 保留首次出现，从第二次出现处截断后续复读。
            val trimRaw = recent[1].rawStart
            pendingDetection = LoopDetection(
                channel = channel,
                kind = KIND_PERIODIC_PHRASE,
                excerpt = windowText.subSequence(suffixStart, windowText.length)
                    .toString().take(config.maxExcerptChars),
                trimRawLength = trimRaw,
                triggerRawLength = rawLength
            )
        }

        /**
         * 精确周期早检：尾部同一单元（>=8 字）连续完整重复 4 次即真复读，
         * 比句子 6 次/短语 8 次更早发现；单元含标识符符号时跳过防误判。
         */
        private fun detectExactCycle() {
            val len = windowText.length
            if (len < 32) return
            // 逐字直接比对窗口，不切子串：旧实现每进一个字最多切 57×4 个子串再逐个比较，
            // 深度思考快速吐字时这是后台也照跑的纯分配热点。命中时才切一次摘录。
            for (unitLen in 8..64) {
                val need = unitLen * 4
                if (len < need) break
                val unitStart = len - unitLen
                var hasIdentifier = false
                for (i in unitStart until len) {
                    val c = windowText[i]
                    if (c.isDigit() || c in "_/\\.`") { hasIdentifier = true; break }
                }
                if (hasIdentifier) continue
                var ok = true
                for (k in 1..3) {
                    val start = len - unitLen * (k + 1)
                    if (!charRangeEquals(windowText, start, unitStart, unitLen)) { ok = false; break }
                }
                if (!ok) continue
                val trimLocal = len - unitLen * 3
                pendingDetection = LoopDetection(
                    channel = channel,
                    kind = KIND_EXACT_CYCLE,
                    excerpt = windowText.subSequence(unitStart, len)
                        .toString().take(config.maxExcerptChars),
                    trimRawLength = windowRaw.elementAt(trimLocal),
                    triggerRawLength = rawLength
                )
                return
            }
        }

        private fun isPeriodic(matches: List<Occurrence>): Boolean {
            if (matches.size < 2) return false
            val gaps = matches.zipWithNext { a, b -> b.cleanStart - a.cleanStart }
            val minGap = gaps.minOrNull() ?: return false
            val maxGap = gaps.maxOrNull() ?: return false
            if (minGap <= 0L) return false
            return maxGap <= minGap * 2 + 1
        }

        private fun finalizeClause() {
            val rawStart = clauseRawStart
            val length = clause.length
            if (length < config.minSegmentChars || rawStart < 0L) {
                clause.setLength(0)
                clauseRawStart = -1L
                return
            }
            val text = clause.toString()
            clause.setLength(0)
            // 标识符/路径/行内代码占比高的片段（函数名、文件路径、版本号）天然重复，不判定。
            val identifierChars = text.count { it.isDigit() || it in "_/\\.`" }
            if (identifierChars * 3 >= text.length) {
                clauseRawStart = -1L
                return
            }
            clauseRawStart = -1L
            val occurrence = Occurrence(cleanTotal - length, rawStart)
            val deque = clauseOccurrences.getOrPut(text) { ArrayDeque() }
            deque.addLast(occurrence)
            clauseOrder.addLast(text to occurrence)
            pruneClauseWindow()

            val live = clauseOccurrences[text] ?: return
            if (pendingDetection == null && live.size >= config.repeatSegmentCount) {
                val recent = live.toList().takeLast(config.repeatSegmentCount)
                pendingDetection = LoopDetection(
                    channel = channel,
                    kind = KIND_REPEATED_SEGMENT,
                    excerpt = text.take(config.maxExcerptChars),
                    trimRawLength = recent[1].rawStart,
                    triggerRawLength = rawLength
                )
            }
        }

        private fun pruneClauseWindow() {
            val minClean = (cleanTotal - config.windowChars).coerceAtLeast(0L)
            while (clauseOrder.isNotEmpty() && clauseOrder.first().second.cleanStart < minClean) {
                val (text, occurrence) = clauseOrder.removeFirst()
                val deque = clauseOccurrences[text] ?: continue
                if (deque.firstOrNull() == occurrence) deque.removeFirst() else deque.remove(occurrence)
                if (deque.isEmpty()) clauseOccurrences.remove(text)
            }
        }

        private fun detectSimilarChunks(deltaNorm: String, rawBeforeDelta: Long): LoopDetection? {
            if (deltaNorm.isEmpty()) {
                lastDeltaNorm = null
                similarStreak = 0
                return null
            }
            if (deltaNorm.length < config.minSimilarChunkChars) {
                lastDeltaNorm = null
                similarStreak = 0
                return null
            }
            val previous = lastDeltaNorm
            lastDeltaNorm = deltaNorm
            if (previous == null) {
                similarStreak = 1
                return null
            }
            val similarity = if (previous == deltaNorm) 1.0 else bigramDice(previous, deltaNorm)
            if (similarity < config.consecutiveSimilarity) {
                similarStreak = 1
                return null
            }
            similarStreak++
            if (similarStreak < config.consecutiveSimilarCount) return null
            return LoopDetection(
                channel = channel,
                kind = KIND_CONSECUTIVE_SIMILAR,
                excerpt = deltaNorm.take(config.maxExcerptChars),
                trimRawLength = rawBeforeDelta,
                triggerRawLength = rawLength
            )
        }

        private fun hasNovelInfo(deltaNorm: String, beforeWindow: String): Boolean {
            if (deltaNorm.isEmpty()) return false
            if (deltaNorm.length < 4) {
                if (beforeWindow.isEmpty()) return true
                val tail = beforeWindow.takeLast(minOf(beforeWindow.length, 16))
                return !tail.contains(deltaNorm)
            }
            val previousGrams = HashSet<Long>()
            for (i in 0..beforeWindow.length - 4) {
                previousGrams.add(hashChars(beforeWindow, i, 4))
            }
            for (i in 0..deltaNorm.length - 4) {
                if (hashChars(deltaNorm, i, 4) !in previousGrams) return true
            }
            return false
        }

        private fun isExcludedLine(trimmed: String): Boolean {
            if (trimmed.startsWith("```")) return true
            if (trimmed.startsWith("|")) return true
            if (trimmed.startsWith(">")) return true // markdown 引用行：引用原文不算复读
            if (LIST_LINE_REGEX.containsMatchIn(trimmed)) return true
            if (NUMBERED_LINE_REGEX.containsMatchIn(trimmed)) return true
            if (TIMESTAMP_LINE_REGEX.containsMatchIn(trimmed)) return true
            if (LOG_LINE_REGEX.containsMatchIn(trimmed)) return true
            return false
        }

        private fun couldBeExcludedPrefix(trimmed: String): Boolean {
            if (trimmed.isEmpty()) return true
            if ("```".startsWith(trimmed)) return true
            if (trimmed == "-" || trimmed == "*" || trimmed == "+") return true
            if (NUMBER_PREFIX_REGEX.matches(trimmed)) return true
            if (trimmed[0].isDigit() && trimmed.length <= 24 &&
                trimmed.all { it.isDigit() || it in "-/.:" || it.isWhitespace() }
            ) return true
            val lower = trimmed.lowercase()
            if (LOG_PREFIXES.any { it.startsWith(lower) }) return true
            if (lower.startsWith("[") && lower.length <= 12 &&
                lower.drop(1).all { it.isLetterOrDigit() || it == ':' || it == ' ' || it == '.' }
            ) return true
            return false
        }
    }
}

private const val KIND_REPEATED_SEGMENT = "repeated_segment"
private const val KIND_CONSECUTIVE_SIMILAR = "consecutive_similar"
private const val KIND_PERIODIC_PHRASE = "periodic_phrase"
private const val KIND_EXACT_CYCLE = "exact_cycle"

private const val CLAUSE_DELIMITERS = "。！？!?;；，,、：:."

private val LIST_LINE_REGEX = Regex("""^[-*+]\s+""")
private val NUMBERED_LINE_REGEX = Regex("""^\d+[.)、]\s*""")
private val NUMBER_PREFIX_REGEX = Regex("""^\d+[.)、]?$""")
private val TIMESTAMP_LINE_REGEX = Regex("""^\[?\d{1,2}:\d{2}(:\d{2})?|^\d{4}[-/]\d{1,2}[-/]\d{1,2}""")
private val LOG_LINE_REGEX = Regex("""(?i)^\[?(INFO|DEBUG|WARN|WARNING|ERROR|TRACE|VERBOSE|LOG)\b""")
private val LOG_PREFIXES = listOf("info", "debug", "warn", "warning", "error", "trace", "verbose", "log")

/** 对 [text] 的 [start, start+length) 区间算哈希，不切子串（逐字热路径用）。 */
private fun hashChars(text: CharSequence, start: Int, length: Int): Long {
    var hash = 1125899906842597L
    for (i in start until start + length) hash = 31 * hash + text[i].code
    return hash
}

/** [text] 内两段等长区间是否逐字相等，不切子串。 */
private fun charRangeEquals(text: CharSequence, firstStart: Int, secondStart: Int, length: Int): Boolean {
    for (i in 0 until length) {
        if (text[firstStart + i] != text[secondStart + i]) return false
    }
    return true
}

private fun bigramDice(a: String, b: String): Double {
    if (a == b) return 1.0
    if (a.length < 2 || b.length < 2) return 0.0
    // 二元组打包成 Int 键，不切子串。
    val gramsA = HashMap<Int, Int>()
    for (i in 0 until a.length - 1) {
        val gram = (a[i].code shl 16) or a[i + 1].code
        gramsA[gram] = (gramsA[gram] ?: 0) + 1
    }
    var intersection = 0
    for (i in 0 until b.length - 1) {
        val gram = (b[i].code shl 16) or b[i + 1].code
        val count = gramsA[gram] ?: continue
        if (count > 0) {
            intersection++
            gramsA[gram] = count - 1
        }
    }
    val total = (a.length - 1) + (b.length - 1)
    return 2.0 * intersection / total
}
