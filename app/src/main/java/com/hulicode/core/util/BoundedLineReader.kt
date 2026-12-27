package com.hulicode.core.util

import java.io.Closeable
import java.io.Reader

/**
 * 单行输出上限（字符）。`BufferedReader.readLine()` 遇到超长单行（命令把二进制/大文件 dump 到
 * stdout，如 `cat` 可执行文件、`base64` 大文件）会把整行拼进内存，设备上直接 OOM。
 * 超过上限即截断、丢弃该行余下内容，保证内存有界。
 */
const val MAX_STREAM_LINE_CHARS = 64 * 1024

/** 超长单行被截断后追加的提示行。 */
const val LINE_TRUNCATED_NOTE = "[该行输出过长，已截断]"

/** 一行输出；[truncated] 为 true 表示该行超过上限被截断（余下内容已消费丢弃）。 */
class StreamLine(val text: String, val truncated: Boolean)

/**
 * 逐行读取 [reader]，分行语义与 [java.io.BufferedReader.readLine] 一致（`\n` / `\r` / `\r\n`），
 * 但单行长度封顶 [maxChars]：达到上限后不再累积、继续消费该行余下内容并丢弃，避免超长单行 OOM。
 *
 * 按块扫描换行符并整段追加，避免逐字符 append 在大行（SSE 图片 data URL 等）上成为热点。
 * 调用方拿到 [StreamLine.truncated] 时应按协议决定丢弃该行还是中断（如 SSE/MCP 直接报错，
 * 绝不能把截断的 JSON 当完整响应解析）。
 */
class BoundedLineReader(
    private val reader: Reader,
    private val maxChars: Int = MAX_STREAM_LINE_CHARS
) : Closeable {
    private val buf = CharArray(8192)
    private var pos = 0
    private var len = 0
    private var skipLf = false
    private var eof = false

    override fun close() = reader.close()

    fun readLine(): StreamLine? {
        val sb = StringBuilder()
        var truncated = false
        var sawContent = false

        fun appendSegment(start: Int, end: Int) {
            if (end <= start) return
            sawContent = true
            val room = maxChars - sb.length
            if (room <= 0) {
                truncated = true
            } else if (end - start <= room) {
                sb.append(buf, start, end - start)
            } else {
                sb.append(buf, start, room)
                truncated = true
            }
        }

        while (true) {
            if (pos >= len) {
                if (eof) return if (sawContent) StreamLine(sb.toString(), truncated) else null
                len = reader.read(buf)
                pos = 0
                if (len == -1) {
                    eof = true
                    len = 0
                }
                continue
            }
            if (skipLf) {
                skipLf = false
                if (buf[pos] == '\n') {
                    pos++
                    continue
                }
            }
            var i = pos
            while (i < len && buf[i] != '\n' && buf[i] != '\r') i++
            if (i >= len) {
                appendSegment(pos, len)
                pos = len
                continue
            }
            appendSegment(pos, i)
            val terminator = buf[i]
            pos = i + 1
            if (terminator == '\r') skipLf = true
            return StreamLine(sb.toString(), truncated)
        }
    }
}

/**
 * 惰性逐行读取：每次只物化当前一行（单行封顶 [MAX_STREAM_LINE_CHARS]），读到哪算哪，整文件不进内存。
 *
 * 每次迭代都会调用 [open] 重新打开 reader，因此序列可重复迭代；一次迭代被完整消费或抛错时自动关闭。
 */
fun boundedLines(open: () -> Reader): Sequence<String> = sequence {
    BoundedLineReader(open()).use { reader ->
        while (true) {
            val line = reader.readLine() ?: break
            yield(line.text)
        }
    }
}
