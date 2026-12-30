package com.hulicode.feature.settings.presentation

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.hulicode.core.util.AILogger
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.JankLogger
import com.hulicode.core.util.LogLevel
import com.hulicode.core.util.LogRedactor
import com.hulicode.core.util.TombstoneParser
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 日志查看器顶部/底部数据源分类。 */
enum class LogSourceTab {
    APP,
    AI,
    CRASH,
    JANK
}

/** 前端查看时的等级过滤（不影响后台实际落盘等级）。 */
enum class LogLevelFilter {
    ALL,
    ERROR,
    WARN_PLUS,
    INFO_PLUS
}

/** 关键字搜索模式：过滤（只保留匹配行）或定位（保留上下文并在匹配项间跳转）。 */
enum class LogSearchMode {
    FILTER,
    FIND
}

/** 日志文件列表项元数据，供切换弹窗展示名称、大小与更新时间。 */
data class LogFileItem(
    val fileName: String,
    val displayName: String,
    val sizeBytes: Long,
    val lastModified: Long,
    val subLabel: String? = null
)

/**
 * AI 会话日志的轻量级索引块：初次打开文件时只扫描头部与字节区间，不把大段请求/响应体驻留内存。
 * 只有用户展开某张卡片或查看详情时，才按 [byteRanges] 从文件按需读取正文。
 */
data class AiLogBlock(
    /** 文件内出现次序唯一 id：旧日志序号可重复（进程重启从 1 重来），
     * 展开/详情状态必须以 id 为键，不能只用 seq。 */
    val id: Int = 0,
    val seq: Int,
    val requestTime: String,
    val providerModel: String,
    val methodUrl: String,
    val responseHeader: String? = null,
    val responseTime: String? = null,
    val isError: Boolean = false,
    val isStream: Boolean = false,
    val byteRanges: List<LongRange> = emptyList(),
    val approxBytes: Long = 0L
)

/** 某次 AI 调用展开后按需加载的正文详情。 */
data class AiLogDetail(
    val requestBody: String,
    val responseBody: String?,
    val rawText: String
)

/** 应用日志分页尾读结果。 */
data class TailLinesResult(
    val visibleLines: List<String>,
    val totalLines: Int,
    val hasMoreEarlier: Boolean
)

data class LogViewerUiState(
    val source: LogSourceTab = LogSourceTab.APP,
    val files: List<LogFileItem> = emptyList(),
    val selectedFileName: String? = null,
    val filterServerName: String? = null,
    val filterTag: String? = null,
    val levelFilter: LogLevelFilter = LogLevelFilter.ALL,
    val maxVisibleLines: Int = INITIAL_LOG_LINES,
    val maxVisibleAiBlocks: Int = INITIAL_AI_BLOCKS,
    val content: String = "",
    val aiBlocks: List<AiLogBlock> = emptyList(),
    val aiBlockDetails: Map<Int, AiLogDetail> = emptyMap(),
    val totalLines: Int = 0,
    val shownLines: Int = 0,
    val hasMoreEarlier: Boolean = false,
    val loading: Boolean = false,
    /** 一键导出/分享打包中：按钮转圈禁用，避免无反馈时连点并发打包。 */
    val exporting: Boolean = false,
    val error: String? = null
) {
    companion object {
        const val INITIAL_LOG_LINES = 800
        const val LOG_LINES_PAGE_STEP = 1000
        const val INITIAL_AI_BLOCKS = 25
        const val AI_BLOCKS_PAGE_STEP = 25
        /** 「加载更早」上限：无上限累积会让解析/过滤/复制在主线程越滚越卡。 */
        const val MAX_VISIBLE_LINES = 5000
        const val MAX_VISIBLE_AI_BLOCKS = 200
    }
}

/**
 * 解析 [FileLogger] 与 [AILogger] 文本、尾读大文件、字节索引懒加载及分享打包工具。
 */
internal object LogViewerHelper {

    private val STANDARD_LINE_REGEX = Regex(
        """^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}) (VERBOSE|DEBUG|INFO|WARN|ERROR)(?: \[([^\]]*)\])? (.*)$"""
    )

    private val AI_REQUEST_HEADER = Regex(
        """^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3})\s+REQUEST #(\d+)\s+\[([^\]]+)\]$"""
    )

    private val AI_RESPONSE_HEADER = Regex(
        """^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3})\s+(RESPONSE|ERROR) #(\d+)\s+\[([^\]]+)\]$"""
    )

    private val AI_SEPARATOR = "=".repeat(78)

    // 解析缓存：AI 索引/崩溃文本按 路径+长度+mtime 命中。跟随刷新与
    // 「加载更早」此前每次全量重扫 20MB AI 文件 / 重解析 2MB 崩溃文本。
    private data class CacheKey(val path: String, val length: Long, val modified: Long)
    private val aiIndexCache = object : LinkedHashMap<CacheKey, List<AiLogBlock>>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, List<AiLogBlock>>) = size > 2
    }
    private val crashTextCache = object : LinkedHashMap<CacheKey, String>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, String>) = size > 2
    }
    // 总行数增量计数：记住已数到的字节位置与换行数，跟随刷新只数新增段，
    // 不再每 3 秒从文件头重数整个文件。文件被重置/截断（变短）时失效。
    private data class NewlineCount(val upTo: Long, val count: Int, val tailHash: Int)
    private val newlineCountCache = object : LinkedHashMap<String, NewlineCount>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, NewlineCount>) = size > 4
    }

    /**
     * 读取应用日志尾部 [maxLines] 行：
     * - 无过滤条件时使用 [RandomAccessFile] 从文件尾倒序按块读取，不把整个文件拆成 `List<String>`；
     * - 有过滤条件时流式逐行过滤，只用环形缓冲保留最后 [maxLines] 条，大幅降低内存峰值。
     */
    fun readFilteredAppLogTail(
        file: File,
        mcpServerName: String?,
        levelFilter: LogLevelFilter,
        tagFilter: String?,
        maxLines: Int
    ): TailLinesResult {
        val needFilter = !mcpServerName.isNullOrBlank() ||
            levelFilter != LogLevelFilter.ALL ||
            !tagFilter.isNullOrBlank()
        if (!needFilter) {
            return readTailLinesFast(file, maxLines)
        }

        val ring = ArrayDeque<String>(maxLines + 1)
        var totalMatched = 0
        var keepContinuation = false
        BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8), 32 * 1024).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                val match = STANDARD_LINE_REGEX.matchEntire(line)
                if (match != null) {
                    val level = runCatching { LogLevel.valueOf(match.groupValues[2]) }.getOrNull()
                    val tag = match.groupValues[3]
                    val passLevel = when (levelFilter) {
                        LogLevelFilter.ALL -> true
                        LogLevelFilter.ERROR -> level == LogLevel.ERROR
                        LogLevelFilter.WARN_PLUS -> level == LogLevel.WARN || level == LogLevel.ERROR
                        LogLevelFilter.INFO_PLUS -> level == LogLevel.INFO || level == LogLevel.WARN || level == LogLevel.ERROR
                    }
                    val passTag = tagFilter.isNullOrBlank() || tag.equals(tagFilter, ignoreCase = true)
                    val passMcp = mcpServerName.isNullOrBlank() || (
                        tag.startsWith("Mcp") &&
                            (line.contains("[$mcpServerName]") || line.contains("mcp__${mcpServerName}__"))
                        )
                    keepContinuation = passLevel && passTag && passMcp
                    if (keepContinuation) {
                        totalMatched++
                        if (ring.size >= maxLines) ring.removeFirst()
                        ring.addLast(line)
                    }
                } else if (keepContinuation) {
                    totalMatched++
                    if (ring.size >= maxLines) ring.removeFirst()
                    ring.addLast(line)
                }
            }
        }
        return TailLinesResult(
            visibleLines = ring.toList(),
            totalLines = totalMatched,
            hasMoreEarlier = totalMatched > ring.size
        )
    }

    /** 倒序按块从文件尾寻找最后 [maxLines] 行，同时低内存统计总行数。 */
    private fun readTailLinesFast(file: File, maxLines: Int): TailLinesResult {
        val len = file.length()
        if (len == 0L) return TailLinesResult(emptyList(), 0, false)

        // 快速读取尾部所需字节
        var tailStartPos = 0L
        var linesFoundInTail = 0
        var totalNewlines = 0
        RandomAccessFile(file, "r").use { raf ->
            val buf = ByteArray(16 * 1024)
            var pos = len
            var stopTailScan = false
            while (pos > 0L && !stopTailScan) {
                val readSize = minOf(buf.size.toLong(), pos).toInt()
                pos -= readSize
                raf.seek(pos)
                raf.readFully(buf, 0, readSize)
                for (i in readSize - 1 downTo 0) {
                    if (buf[i] == '\n'.code.toByte()) {
                        // 忽略文件末尾最后一个换行符
                        if (pos + i < len - 1) {
                            linesFoundInTail++
                            if (linesFoundInTail >= maxLines) {
                                tailStartPos = pos + i + 1
                                stopTailScan = true
                                break
                            }
                        }
                    }
                }
            }

            if (tailStartPos == 0L) {
                // 尾读字节封顶：超长单行/无换行大文件不整段读入
                // （len.toInt 对 >2GB 还会溢出）。只读末尾上限字节，
                // 丢弃首个残行，行数按可见行计、hasMore 标记还有更早。
                val cap = 8L * 1024 * 1024
                val start = (len - cap).coerceAtLeast(0L)
                val tailBytes = ByteArray((len - start).toInt())
                raf.seek(start)
                raf.readFully(tailBytes)
                var lines = String(tailBytes, Charsets.UTF_8).trimEnd('\n').split('\n')
                if (start > 0L && lines.isNotEmpty()) lines = lines.drop(1)
                val visible = lines.takeLast(maxLines)
                return TailLinesResult(
                    visible,
                    if (start > 0L) visible.size + 1 else lines.size,
                    start > 0L || lines.size > visible.size
                )
            } else {
                // 统计 tailStartPos 之前的 '\n' 得总行数；增量缓存只数新增段，
                // 跟随刷新（文件持续增长）不再每次从头重数整个文件。
                val cacheKey = file.absolutePath
                val cached = synchronized(newlineCountCache) { newlineCountCache[cacheKey] }
                var countFrom = 0L
                if (cached != null && cached.upTo in 1..tailStartPos) {
                    // 指纹校验：文件被重置后重新长过旧位置时，旧计数作废。
                    val probeLen = minOf(64L, cached.upTo).toInt()
                    val probe = ByteArray(probeLen)
                    raf.seek(cached.upTo - probeLen)
                    raf.readFully(probe)
                    if (probe.contentHashCode() == cached.tailHash) {
                        totalNewlines = cached.count
                        countFrom = cached.upTo
                    }
                }
                raf.seek(countFrom)
                var remaining = tailStartPos - countFrom
                while (remaining > 0L) {
                    val chunk = minOf(buf.size.toLong(), remaining).toInt()
                    val n = raf.read(buf, 0, chunk)
                    if (n <= 0) break
                    for (i in 0 until n) {
                        if (buf[i] == '\n'.code.toByte()) totalNewlines++
                    }
                    remaining -= n
                }
                val probeLen = minOf(64L, tailStartPos).toInt()
                val probe = ByteArray(probeLen)
                if (probeLen > 0) {
                    raf.seek(tailStartPos - probeLen)
                    raf.readFully(probe)
                }
                synchronized(newlineCountCache) {
                    newlineCountCache[cacheKey] =
                        NewlineCount(tailStartPos, totalNewlines, probe.contentHashCode())
                }
                // 尾部字节同样封顶（单行超长时 tail 区间可达数十 MB）。
                val capStart = maxOf(tailStartPos, len - 8L * 1024 * 1024)
                val tailBytes = ByteArray((len - capStart).toInt())
                raf.seek(capStart)
                raf.readFully(tailBytes)
                var tailLines = String(tailBytes, Charsets.UTF_8).trimEnd('\n').split('\n')
                if (capStart > tailStartPos && tailLines.isNotEmpty()) {
                    tailLines = tailLines.drop(1).takeLast(maxLines)
                }
                val totalLines = totalNewlines + tailLines.size
                return TailLinesResult(
                    visibleLines = tailLines,
                    totalLines = totalLines,
                    hasMoreEarlier = totalLines > tailLines.size
                )
            }
        }
    }

    /**
     * 高速索引 [AILogger] 会话文件：仅解析头部行并记录每段字节区间 `[startByte, endByte]`，
     * 跳过大段 JSON / SSE 正文，保证 20MB 文件也能毫秒级打开。
     */
    fun indexAiLogFile(file: File): List<AiLogBlock> {
        if (!file.exists() || file.length() == 0L) return emptyList()
        val key = CacheKey(file.absolutePath, file.length(), file.lastModified())
        synchronized(aiIndexCache) { aiIndexCache[key]?.let { return it } }
        val result = indexAiLogFileUncached(file)
        // 扫描期间文件仍在增长时不缓存，避免把半成品当完整索引。
        if (file.length() == key.length && file.lastModified() == key.modified) {
            synchronized(aiIndexCache) { aiIndexCache[key] = result }
        }
        return result
    }

    private fun indexAiLogFileUncached(file: File): List<AiLogBlock> {

        class MutableIndex(val seq: Int) {
            var requestTime: String = ""
            var providerModel: String = ""
            var methodUrl: String = ""
            var responseHeader: String? = null
            var responseTime: String? = null
            var isError: Boolean = false
            var isStream: Boolean = false
            val ranges = ArrayList<LongRange>(2)
            var currentRunStart: Long = -1L
            var currentRunEnd: Long = -1L
            var expectMethodUrl: Boolean = false

            fun appendSpan(start: Long, end: Long) {
                if (currentRunStart < 0L) {
                    currentRunStart = start
                    currentRunEnd = end
                } else if (start == currentRunEnd) {
                    currentRunEnd = end
                } else {
                    ranges.add(currentRunStart until currentRunEnd)
                    currentRunStart = start
                    currentRunEnd = end
                }
            }

            fun flushSpan() {
                if (currentRunStart >= 0L && currentRunEnd > currentRunStart) {
                    ranges.add(currentRunStart until currentRunEnd)
                }
                currentRunStart = -1L
                currentRunEnd = -1L
            }
        }

        // 重复序号各自成块：此前以 seq 为键合并，重启后新 #1 的
        // REQUEST 会覆盖旧块头部、RESPONSE 串到旧块上。
        val blocks = ArrayList<MutableIndex>()
        var activeBlock: MutableIndex? = null

        BufferedInputStream(FileInputStream(file), 64 * 1024).use { input ->
            val lineBytes = ByteArrayOutputStream(256)
            var offset = 0L
            var lineStart = 0L

            fun processLine(bytes: ByteArray, endOffset: Long) {
                val lineLen = bytes.size
                // 快速预筛：只解码分隔线、时间戳头部行以及紧跟 REQUEST 后的 methodUrl 行
                val looksLikeSeparator = lineLen >= 78 && bytes[0] == '='.code.toByte()
                val looksLikeTimestamp = lineLen >= 25 &&
                    bytes[0] == '2'.code.toByte() &&
                    bytes[1] == '0'.code.toByte() &&
                    bytes[4] == '-'.code.toByte() &&
                    bytes[10] == ' '.code.toByte()

                if (looksLikeSeparator) {
                    val line = String(bytes, Charsets.UTF_8).trimEnd('\r')
                    if (line == AI_SEPARATOR) {
                        activeBlock?.expectMethodUrl = false
                        activeBlock?.flushSpan()
                        activeBlock = null
                        return
                    }
                }

                if (looksLikeTimestamp) {
                    val line = String(bytes, Charsets.UTF_8).trimEnd('\r')
                    val reqMatch = AI_REQUEST_HEADER.matchEntire(line)
                    if (reqMatch != null) {
                        activeBlock?.flushSpan()
                        val seq = reqMatch.groupValues[2].toIntOrNull() ?: 0
                        val idx = MutableIndex(seq).also { blocks.add(it) }
                        idx.requestTime = reqMatch.groupValues[1]
                        idx.providerModel = reqMatch.groupValues[3]
                        idx.expectMethodUrl = true
                        idx.appendSpan(lineStart, endOffset)
                        activeBlock = idx
                        return
                    }
                    val respMatch = AI_RESPONSE_HEADER.matchEntire(line)
                    if (respMatch != null) {
                        activeBlock?.flushSpan()
                        val kind = respMatch.groupValues[2]
                        val seq = respMatch.groupValues[3].toIntOrNull() ?: 0
                        // 响应配给最近一个同序号且尚无响应的块；没有则新建。
                        val idx = blocks.lastOrNull { it.seq == seq && it.responseTime == null }
                            ?: MutableIndex(seq).also { blocks.add(it) }
                        idx.responseTime = respMatch.groupValues[1]
                        idx.responseHeader = respMatch.groupValues[4]
                        idx.isError = kind == "ERROR"
                        idx.isStream = respMatch.groupValues[4].contains("/ stream")
                        if (idx.providerModel.isEmpty()) {
                            idx.providerModel = respMatch.groupValues[4]
                        }
                        idx.expectMethodUrl = false
                        idx.appendSpan(lineStart, endOffset)
                        activeBlock = idx
                        return
                    }
                }

                val cur = activeBlock
                if (cur != null) {
                    if (cur.expectMethodUrl) {
                        val line = String(bytes, Charsets.UTF_8).trimEnd('\r')
                        if (line == "--- request body ---") {
                            cur.expectMethodUrl = false
                        } else if (line.isNotBlank()) {
                            cur.methodUrl = line
                            cur.expectMethodUrl = false
                        }
                    }
                    cur.appendSpan(lineStart, endOffset)
                }
            }

            // 分块扫描：此前逐字节 read() 扫 20MB 文件明显卡顿。
            val chunk = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(chunk)
                if (n < 0) {
                    if (lineBytes.size() > 0) {
                        processLine(lineBytes.toByteArray(), offset)
                    }
                    break
                }
                for (i in 0 until n) {
                    val b = chunk[i].toInt() and 0xFF
                    offset++
                    if (b == '\n'.code) {
                        processLine(lineBytes.toByteArray(), offset)
                        lineBytes.reset()
                        lineStart = offset
                    } else if (lineBytes.size() < 2048) {
                        // 头部行与分隔线都不超过 2KB，超长行只跳过不缓存。
                        lineBytes.write(b)
                    }
                }
            }
        }

        blocks.forEach { it.flushSpan() }

        return blocks.mapIndexed { index, b ->
            val approx = b.ranges.sumOf { (it.last - it.first + 1).coerceAtLeast(0L) }
            AiLogBlock(
                id = index,
                seq = b.seq,
                requestTime = b.requestTime.ifEmpty { b.responseTime.orEmpty() },
                providerModel = b.providerModel,
                methodUrl = b.methodUrl,
                responseHeader = b.responseHeader,
                responseTime = b.responseTime,
                isError = b.isError,
                isStream = b.isStream,
                byteRanges = b.ranges,
                approxBytes = approx
            )
        }
    }

    /**
     * 按 [AiLogBlock.byteRanges] 从文件精确读取单次交互正文。
     *
     * @param truncatedNotice 单块超过 2MB 被截断时追加的提示；UI 调用方传本地化文案。
     */
    fun readAiBlockDetail(
        file: File,
        block: AiLogBlock,
        truncatedNotice: String = "\n… (内容超过 2MB 已截断，可通过右上角分享查看完整文件)\n"
    ): AiLogDetail {
        if (!file.exists() || block.byteRanges.isEmpty()) {
            return AiLogDetail("", null, "")
        }
        val raw = buildString {
            RandomAccessFile(file, "r").use { raf ->
                var budget = 4L * 1024 * 1024
                for (range in block.byteRanges) {
                    val len = (range.last - range.first + 1).coerceAtLeast(0L)
                    if (len <= 0L || budget <= 0L) continue
                    // 单 range 2MB 且总量 4MB 封顶，避免多 range 累加撑爆视图
                    val capped = minOf(len, 2L * 1024 * 1024, budget).toInt()
                    budget -= capped
                    val buf = ByteArray(capped)
                    raf.seek(range.first)
                    raf.readFully(buf)
                    append(String(buf, Charsets.UTF_8))
                    if (len > capped) append(truncatedNotice)
                }
            }
        }.trimEnd()

        return parseSingleAiBlockText(raw)
    }

    /** 解析单个调用块的原文为请求体与响应体。 */
    internal fun parseSingleAiBlockText(raw: String): AiLogDetail {
        val requestLines = StringBuilder()
        var responseLines: StringBuilder? = null
        var inRequestBody = false
        var inResponseSection = false

        for (line in raw.lineSequence()) {
            if (AI_REQUEST_HEADER.matches(line)) {
                inRequestBody = false
                inResponseSection = false
                continue
            }
            if (AI_RESPONSE_HEADER.matches(line)) {
                inRequestBody = false
                inResponseSection = true
                if (responseLines == null) responseLines = StringBuilder()
                continue
            }
            if (inResponseSection) {
                val target = responseLines ?: StringBuilder().also { responseLines = it }
                if (line != "--- response body ---" && line != "--- raw SSE ---") {
                    if (target.isNotEmpty()) target.append('\n')
                    target.append(line)
                }
            } else {
                if (line == "--- request body ---") {
                    inRequestBody = true
                } else if (inRequestBody) {
                    if (requestLines.isNotEmpty()) requestLines.append('\n')
                    requestLines.append(line)
                }
            }
        }
        return AiLogDetail(
            requestBody = requestLines.toString().trimEnd(),
            responseBody = responseLines?.toString()?.trimEnd(),
            rawText = raw
        )
    }

    /** 把崩溃追踪文件转为可读文本；`.pb` tombstone 经 [TombstoneParser] 解析。 */
    /** @param tombstoneFailure `.pb` 无法解析时的占位文案，入参为文件名和字节数；UI 调用方传本地化文案。 */
    fun readCrashTraceText(
        file: File,
        tombstoneFailure: (fileName: String, bytes: Int) -> String = { name, size -> "(无法解析 tombstone: $name, $size bytes)" }
    ): String {
        if (!file.exists()) return ""
        val key = CacheKey(file.absolutePath, file.length(), file.lastModified())
        synchronized(crashTextCache) { crashTextCache[key]?.let { return it } }
        val result = readCrashTraceTextUncached(file, tombstoneFailure)
        if (file.length() == key.length && file.lastModified() == key.modified) {
            synchronized(crashTextCache) { crashTextCache[key] = result }
        }
        return result
    }

    private fun readCrashTraceTextUncached(
        file: File,
        tombstoneFailure: (fileName: String, bytes: Int) -> String
    ): String {
        if (file.name.endsWith(".pb", ignoreCase = true)) {
            val bytes = readFileHead(file, 4L * 1024 * 1024)
            return TombstoneParser.parse(bytes)
                ?: extractPrintableSummary(bytes)
                ?: tombstoneFailure(file.name, bytes.size)
        }
        // 文本追踪只读尾部 2MB，不整文件读入。
        val tail = readFileTail(file, 2L * 1024 * 1024)
        return String(tail, Charsets.UTF_8)
    }

    private fun readFileHead(file: File, cap: Long): ByteArray =
        RandomAccessFile(file, "r").use { raf ->
            val size = minOf(file.length(), cap).toInt()
            ByteArray(size).also { raf.readFully(it) }
        }

    private fun readFileTail(file: File, cap: Long): ByteArray =
        RandomAccessFile(file, "r").use { raf ->
            val start = (file.length() - cap).coerceAtLeast(0L)
            raf.seek(start)
            ByteArray((file.length() - start).toInt()).also { raf.readFully(it) }
        }

    private fun extractPrintableSummary(bytes: ByteArray): String? {
        val sb = StringBuilder()
        val cur = StringBuilder()
        fun flush() {
            if (cur.length >= 4) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(cur)
            }
            cur.setLength(0)
        }
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            if (c in 0x20..0x7E) cur.append(c.toChar()) else flush()
        }
        flush()
        return sb.toString().takeIf { it.isNotBlank() }
    }

    /**
     * 把单个日志文件脱敏后写到 cacheDir/shared-logs 并生成系统分享 Intent。
     * 分享前一律逐行过统一脱敏：存量日志（旧版本落盘）可能含令牌，
     * 不能因为落盘时已脱敏就原样外发。
     */
    fun buildShareSingleFileIntent(context: Context, file: File, isCrashPb: Boolean): Intent {
        val shareDir = prepareShareDir(context)
        val outFile = if (isCrashPb) {
            val txtName = file.name.removeSuffix(".pb") + ".txt"
            File(shareDir, txtName).apply {
                writeText(LogRedactor.redact(readCrashTraceText(file)), Charsets.UTF_8)
            }
        } else {
            File(shareDir, file.name).apply { writeRedactedCopy(file, this) }
        }
        return createShareIntent(context, outFile, "text/plain", outFile.name)
    }

    /** 一键导出：把应用日志、AI 请求日志、崩溃追踪与卡顿日志打包成一个 zip，并生成分享 Intent。 */
    fun buildShareAllZipIntent(context: Context): Intent? {
        val appLogs = FileLogger.listLogFiles()
        val crashLogs = FileLogger.listCrashTraceFiles()
        val aiLogs = AILogger.listLogFiles()
        val jankLogs = JankLogger.listLogFiles()
        if (appLogs.isEmpty() && crashLogs.isEmpty() && aiLogs.isEmpty() && jankLogs.isEmpty()) return null

        val shareDir = prepareShareDir(context)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        val zipFile = File(shareDir, "hulicode-logs-$stamp.zip")
        // 导出总量封顶 20MB、单文件尾部 5MB：此前 50MB/10MB 逐行脱敏
        // （每行约 44 条正则）打包可达数分钟且无任何进度反馈，用户以为
        // 点击无效连点又并发打包互相拖慢；20MB 也更易被分享目标接收。
        // 超限文件只带尾部并在包内清单说明截断。
        var budget = EXPORT_TOTAL_CAP_BYTES
        val notes = mutableListOf<String>()
        ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile), 64 * 1024)).use { zos ->
            // 最快压缩档：日志文本压缩率损失小，打包 CPU 大幅下降。
            zos.setLevel(1)
            fun add(entryName: String, file: File) {
                if (budget <= 0L) {
                    notes += "$entryName 已省略（导出总量上限）"
                    return
                }
                val written = writeZipEntry(zos, entryName, file, minOf(budget, EXPORT_FILE_CAP_BYTES))
                budget -= written
                if (file.length() > EXPORT_FILE_CAP_BYTES) {
                    notes += "$entryName 仅含尾部 ${EXPORT_FILE_CAP_BYTES / 1024 / 1024}MB"
                }
            }
            // 诊断价值优先 + 每类最新优先：此前 app/ai 先吃光预算，
            // 卡顿/崩溃（排查最需要的）反而被省略。
            jankLogs.sortedByDescending { it.lastModified() }.forEach { add("jank/${it.name}", it) }
            crashLogs.sortedByDescending { it.lastModified() }.forEach { file ->
                // .pb 是原生崩溃转储，可能含进程内存里的令牌：只分享脱敏后的解析文本，
                // 原始二进制不进分享包；普通文本追踪逐行脱敏后写入。
                if (!file.name.endsWith(".pb", ignoreCase = true)) {
                    add("crash/${file.name}", file)
                }
                if (file.name.endsWith(".pb", ignoreCase = true)) {
                    val parsed = runCatching { readCrashTraceText(file) }.getOrNull()
                    if (!parsed.isNullOrBlank() && budget > 0L) {
                        val bytes = LogRedactor.redact(parsed).toByteArray(Charsets.UTF_8)
                        val capped = bytes.copyOf(minOf(bytes.size.toLong(), budget).toInt())
                        zos.putNextEntry(ZipEntry("crash/${file.name.removeSuffix(".pb")}.txt"))
                        zos.write(capped)
                        zos.closeEntry()
                        budget -= capped.size
                    }
                }
            }
            appLogs.sortedByDescending { it.lastModified() }.forEach { add("app/${it.name}", it) }
            aiLogs.sortedByDescending { it.lastModified() }.forEach { add("ai/${it.name}", it) }
            if (notes.isNotEmpty()) {
                zos.putNextEntry(ZipEntry("导出说明.txt"))
                zos.write(notes.joinToString("\n").toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return createShareIntent(context, zipFile, "application/zip", zipFile.name)
    }

    private fun prepareShareDir(context: Context): File {
        val dir = File(context.cacheDir, "shared-logs").apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - 10 * 60 * 1000L
        dir.listFiles()?.forEach { old ->
            if (old.lastModified() < cutoff) runCatching { old.delete() }
        }
        return dir
    }

    /**
     * 按块脱敏读取：攒满约 64KB（在行边界切分）再整块过脱敏正则。
     * 此前逐行 redact，每行约 44 条正则扫描+多次字符串分配，几十 MB
     * 导出要跑数分钟且无反馈；整块后正则扫描总量不变但分配骤降。
     * 单行本身超块大小时整行单独脱敏，密钥不会被切到块边界两侧。
     * [cap] 为写入字节上限，达到即停读（此前超限后仍读完整文件）。
     */
    private fun forEachRedactedChunk(file: File, cap: Long, sink: (ByteArray) -> Unit): Long {
        var written = 0L
        openTailReader(file, cap).use { reader ->
            val chunk = StringBuilder(64 * 1024)
            fun flush() {
                if (chunk.isEmpty()) return
                val bytes = LogRedactor.redact(chunk.toString()).toByteArray(Charsets.UTF_8)
                chunk.setLength(0)
                val allowed = minOf(bytes.size.toLong(), cap - written).toInt()
                if (allowed > 0) {
                    sink(if (allowed == bytes.size) bytes else bytes.copyOf(allowed))
                    written += allowed
                }
            }
            while (written < cap) {
                val line = reader.readLine() ?: break
                if (chunk.isNotEmpty() && chunk.length + line.length + 1 > 64 * 1024) flush()
                chunk.append(line).append('\n')
                if (chunk.length >= 64 * 1024) flush()
            }
            flush()
        }
        return written
    }

    /** 分享用脱敏副本：分块脱敏；超大文件只带尾部并注明截断。 */
    private fun writeRedactedCopy(source: File, target: File) {
        BufferedOutputStream(FileOutputStream(target), 64 * 1024).use { out ->
            if (source.length() > EXPORT_FILE_CAP_BYTES) {
                out.write("[仅含尾部 ${EXPORT_FILE_CAP_BYTES / 1024 / 1024}MB，完整文件请在应用内查看]\n".toByteArray(Charsets.UTF_8))
            }
            forEachRedactedChunk(source, EXPORT_FILE_CAP_BYTES) { out.write(it) }
        }
    }

    /** 打开文件尾部 [cap] 字节的逐行 reader，跳过首个残行。 */
    private fun openTailReader(file: File, cap: Long): BufferedReader {
        val stream = FileInputStream(file)
        val skip = (file.length() - cap).coerceAtLeast(0L)
        if (skip > 0L) {
            var remaining = skip
            while (remaining > 0L) {
                val skipped = stream.skip(remaining)
                if (skipped <= 0L) break
                remaining -= skipped
            }
        }
        val reader = BufferedReader(InputStreamReader(stream, Charsets.UTF_8))
        if (skip > 0L) reader.readLine()
        return reader
    }

    /** 写一个脱敏 zip 条目，返回写入字节数；异常时也关条目不毁整个包。 */
    private fun writeZipEntry(
        zos: ZipOutputStream,
        entryName: String,
        file: File,
        cap: Long
    ): Long {
        if (!file.exists() || !file.isFile) return 0L
        var written = 0L
        runCatching {
            zos.putNextEntry(ZipEntry(entryName))
            try {
                written = forEachRedactedChunk(file, cap) { zos.write(it) }
            } finally {
                runCatching { zos.closeEntry() }
            }
        }
        return written
    }

    private const val EXPORT_TOTAL_CAP_BYTES = 20L * 1024 * 1024
    private const val EXPORT_FILE_CAP_BYTES = 5L * 1024 * 1024

    private fun createShareIntent(context: Context, file: File, mimeType: String, subject: String): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, subject)
            // ClipData 一并带 uri：经系统 chooser 转发时，部分机型只认
            // ClipData 里的授权，只靠 EXTRA_STREAM+FLAG 会让接收方
            // 读不到文件（表现为分享出去是空的/失败）。
            clipData = ClipData.newUri(context.contentResolver, subject, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
