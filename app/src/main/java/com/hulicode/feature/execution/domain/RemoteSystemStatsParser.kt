package com.hulicode.feature.execution.domain

/**
 * /proc/loadavg、/proc/meminfo、/proc/stat 拼接输出的纯解析逻辑。
 * 无 Android / sshj 依赖，可 JVM 单测；解析失败一律返回 null，由调用方跳过本轮。
 */
internal object RemoteSystemStatsParser {

    /** /proc/stat 的一次采样：累计 CPU jiffies 总量与 idle（含 iowait）。 */
    data class CpuTimes(val total: Long, val idle: Long)

    /** 1 分钟负载：取 /proc/loadavg 首行首个字段。 */
    fun parseLoad1(output: String): Float? {
        val firstLine = output.lineSequence().firstOrNull { it.isNotBlank() } ?: return null
        return firstLine.trim().split(WHITESPACE).firstOrNull()?.toFloatOrNull()
    }

    /** 内存使用百分比：(MemTotal − MemAvailable) / MemTotal，四舍五入取整。 */
    fun parseMemoryUsedPercent(output: String): Int? {
        val total = readMeminfoKb(output, "MemTotal") ?: return null
        if (total <= 0) return null
        val available = readMeminfoKb(output, "MemAvailable")
            ?: (
                (readMeminfoKb(output, "MemFree") ?: 0L) +
                    (readMeminfoKb(output, "Buffers") ?: 0L) +
                    (readMeminfoKb(output, "Cached") ?: 0L)
                )
        if (available < 0 || available > total) return null
        return roundedPercent(total - available, total)
    }

    /** 取聚合 CPU 行（`cpu ` 开头，非 cpu0/cpu1…）的 jiffies 计数。 */
    fun parseCpuTimes(output: String): CpuTimes? {
        val line = output.lineSequence().firstOrNull { it.startsWith("cpu ") } ?: return null
        val values = line.trim().split(WHITESPACE).drop(1).map { it.toLongOrNull() ?: return null }
        if (values.size < 5) return null
        // user nice system idle iowait irq softirq steal；缺字段按 0 计入总量
        val total = values.take(8).sum()
        if (total <= 0) return null
        val idle = values[3] + values.getOrElse(4) { 0L }
        return CpuTimes(total, idle)
    }

    /** 两次采样差的 CPU 使用百分比；计数回退（CPU 热插拔）或零增量时返回 null。 */
    fun cpuUsedPercent(prev: CpuTimes, now: CpuTimes): Int? {
        val dTotal = now.total - prev.total
        if (dTotal <= 0) return null
        val busy = dTotal - (now.idle - prev.idle)
        if (busy < 0) return null
        return roundedPercent(busy, dTotal)
    }

    private fun roundedPercent(part: Long, whole: Long): Int =
        ((part * 100 + whole / 2) / whole).toInt()

    private fun readMeminfoKb(output: String, label: String): Long? {
        val regex = Regex("^$label:\\s+(\\d+) kB")
        return output.lineSequence().firstOrNull { regex.containsMatchIn(it) }
            ?.let { regex.find(it)?.groupValues?.get(1)?.toLongOrNull() }
    }

    private val WHITESPACE = Regex("\\s+")
}
