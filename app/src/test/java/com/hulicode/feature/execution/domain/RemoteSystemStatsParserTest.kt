package com.hulicode.feature.execution.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteSystemStatsParserTest {

    @Test
    fun `parseLoad1 takes first field of loadavg`() {
        val output = "0.52 0.58 0.59 1/476 12345\nMemTotal:       16000 kB\n"
        assertEquals(0.52f, RemoteSystemStatsParser.parseLoad1(output))
    }

    @Test
    fun `parseLoad1 returns null for blank or garbage`() {
        assertNull(RemoteSystemStatsParser.parseLoad1(""))
        assertNull(RemoteSystemStatsParser.parseLoad1("\n  \n"))
        assertNull(RemoteSystemStatsParser.parseLoad1("n/a 1 2\n"))
    }

    @Test
    fun `parseMemoryUsedPercent uses MemAvailable`() {
        val output = """
            MemTotal:       16000 kB
            MemFree:         4000 kB
            MemAvailable:    8000 kB
            Buffers:          500 kB
            Cached:          1000 kB
        """.trimIndent()
        assertEquals(50, RemoteSystemStatsParser.parseMemoryUsedPercent(output))
    }

    @Test
    fun `parseMemoryUsedPercent falls back without MemAvailable`() {
        val output = """
            MemTotal:       16000 kB
            MemFree:         4000 kB
            Buffers:          500 kB
            Cached:          1000 kB
        """.trimIndent()
        // (16000 - 5500) / 16000 = 65.625% → 四舍五入 66
        assertEquals(66, RemoteSystemStatsParser.parseMemoryUsedPercent(output))
    }

    @Test
    fun `parseMemoryUsedPercent rejects invalid totals`() {
        assertNull(RemoteSystemStatsParser.parseMemoryUsedPercent("MemTotal: 0 kB\n"))
        assertNull(RemoteSystemStatsParser.parseMemoryUsedPercent("MemTotal: 100 kB\nMemAvailable: 200 kB\n"))
        assertNull(RemoteSystemStatsParser.parseMemoryUsedPercent("no meminfo here"))
    }

    @Test
    fun `parseMemoryUsedPercent ignores unrelated keys`() {
        val output = """
            SwapCached:          0 kB
            MemTotal:        1000 kB
            MemAvailable:     250 kB
            HugePages_Total:       0
        """.trimIndent()
        assertEquals(75, RemoteSystemStatsParser.parseMemoryUsedPercent(output))
    }

    @Test
    fun `parseCpuTimes reads aggregate cpu line only`() {
        val output = """
            cpu  100 0 100 700 100 0 0 0 0 0
            cpu0 50 0 50 350 50 0 0 0 0 0
            intr 12345
        """.trimIndent()
        val times = RemoteSystemStatsParser.parseCpuTimes(output)!!
        assertEquals(1000L, times.total)
        assertEquals(800L, times.idle)
    }

    @Test
    fun `parseCpuTimes handles short field list and garbage`() {
        val short = RemoteSystemStatsParser.parseCpuTimes("cpu  10 0 10 70 10\n")!!
        assertEquals(100L, short.total)
        assertEquals(80L, short.idle)
        assertNull(RemoteSystemStatsParser.parseCpuTimes("cpu  a b c d e\n"))
        assertNull(RemoteSystemStatsParser.parseCpuTimes("cpu0 1 2 3 4 5\n"))
        assertNull(RemoteSystemStatsParser.parseCpuTimes(""))
    }

    @Test
    fun `cpuUsedPercent is delta based`() {
        val prev = RemoteSystemStatsParser.CpuTimes(total = 1000, idle = 800)
        val now = RemoteSystemStatsParser.CpuTimes(total = 2000, idle = 1500)
        assertEquals(30, RemoteSystemStatsParser.cpuUsedPercent(prev, now))
    }

    @Test
    fun `cpuUsedPercent rejects zero or negative deltas`() {
        val same = RemoteSystemStatsParser.CpuTimes(total = 1000, idle = 800)
        assertNull(RemoteSystemStatsParser.cpuUsedPercent(same, same))
        // CPU 热插拔导致计数回退：busy 为负时放弃本帧
        assertNull(
            RemoteSystemStatsParser.cpuUsedPercent(
                RemoteSystemStatsParser.CpuTimes(total = 1000, idle = 0),
                RemoteSystemStatsParser.CpuTimes(total = 1100, idle = 500)
            )
        )
    }

    @Test
    fun `parses combined proc snapshot like single cat output`() {
        val snapshot = """
            1.75 1.20 0.90 2/888 99999
            MemTotal:       32000 kB
            MemFree:         8000 kB
            MemAvailable:   16000 kB
            Cached:          2000 kB
            cpu  500 50 250 1800 200 0 50 0 0 0
            cpu0 125 12 62 450 50 0 12 0 0 0
            ctxt 123456
        """.trimIndent()
        val load = RemoteSystemStatsParser.parseLoad1(snapshot)!!
        assertEquals(1.75f, load)
        assertEquals(50, RemoteSystemStatsParser.parseMemoryUsedPercent(snapshot))
        val first = RemoteSystemStatsParser.parseCpuTimes(snapshot)!!
        val second = RemoteSystemStatsParser.CpuTimes(total = first.total + 800, idle = first.idle + 560)
        assertEquals(30, RemoteSystemStatsParser.cpuUsedPercent(first, second))
    }
}
