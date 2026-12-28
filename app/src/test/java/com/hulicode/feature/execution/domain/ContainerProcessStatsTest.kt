package com.hulicode.feature.execution.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContainerProcessStatsTest {

    private val rootfs = "/data/data/com.hulicode/files/rootfs"

    private fun sample(
        pid: Int,
        ppid: Int,
        root: Boolean = false,
        exeInRootfs: Boolean = false,
        rss: Long = 1024,
        ticks: Long = 10
    ) = ContainerProcessStats.ProcessSample(
        pid = pid,
        ppid = ppid,
        cpuTicks = ticks,
        rssBytes = rss,
        isContainerRoot = root,
        exeInRootfs = exeInRootfs
    )

    @Test
    fun select_includes_root_descendants_and_orphan_guest_only() {
        val samples = listOf(
            // App 主进程与无关子进程不计入。
            sample(pid = 100, ppid = 1),
            sample(pid = 101, ppid = 100),
            // 当前容器 proot 根 + 客户机 shell + shell 的子进程（exe 在绑定目录）。
            sample(pid = 200, ppid = 100, root = true),
            sample(pid = 201, ppid = 200, exeInRootfs = true),
            sample(pid = 202, ppid = 201),
            sample(pid = 203, ppid = 202),
            // proot 已退出、被 init 收养的客户机孤儿仍算容器占用。
            sample(pid = 300, ppid = 1, exeInRootfs = true),
            sample(pid = 301, ppid = 300)
        )
        val selected = ContainerProcessStats.selectContainerProcesses(samples)
        assertEquals(setOf(200, 201, 202, 203, 300, 301), selected.map { it.pid }.toSet())
    }

    @Test
    fun select_empty_when_container_not_running() {
        val samples = listOf(sample(pid = 100, ppid = 1), sample(pid = 101, ppid = 100))
        assertTrue(ContainerProcessStats.selectContainerProcesses(samples).isEmpty())
        assertTrue(ContainerProcessStats.selectContainerProcesses(emptyList()).isEmpty())
    }

    @Test
    fun root_cmdline_requires_proot_binary_and_current_rootfs() {
        fun cmdline(vararg args: String) =
            args.joinToString("\u0000", postfix = "\u0000").toByteArray(Charsets.UTF_8)

        assertTrue(
            ContainerProcessStats.isContainerRootCmdline(
                cmdline("/data/app/lib/arm64/libproot.so", "-r", rootfs, "-0", "/bin/sh"),
                rootfs
            )
        )
        assertTrue(
            ContainerProcessStats.isContainerRootCmdline(
                cmdline("/data/app/lib/arm64/libtawcroot.so", "-s", "-r", rootfs, "--", "/bin/sh"),
                rootfs
            )
        )
        // 其他容器 profile 的 proot 不计入当前容器。
        assertFalse(
            ContainerProcessStats.isContainerRootCmdline(
                cmdline("/data/app/lib/arm64/libproot.so", "-r", "$rootfs-other", "/bin/sh"),
                rootfs
            )
        )
        // 普通进程参数里提到 rootfs 路径不是容器根进程。
        assertFalse(
            ContainerProcessStats.isContainerRootCmdline(
                cmdline("/system/bin/tar", "-xf", "rootfs.tar", "-C", rootfs),
                rootfs
            )
        )
        assertFalse(ContainerProcessStats.isContainerRootCmdline(ByteArray(0), rootfs))
    }

    @Test
    fun path_inside_respects_segment_boundary_and_deleted_suffix() {
        assertTrue(ContainerProcessStats.isPathInside("$rootfs/usr/bin/node", rootfs))
        assertTrue(ContainerProcessStats.isPathInside("$rootfs/usr/bin/node (deleted)", rootfs))
        assertTrue(ContainerProcessStats.isPathInside(rootfs, "$rootfs/"))
        assertFalse(ContainerProcessStats.isPathInside("${rootfs}2/usr/bin/node", rootfs))
        assertFalse(ContainerProcessStats.isPathInside("/system/bin/sh", rootfs))
    }

    @Test
    fun parse_stat_handles_comm_with_spaces_and_parens() {
        // comm 含空格与括号；ppid=100、utime=120、stime=30、
        // cutime=40、cstime=10（已退出短命子进程）、rss=250 页。
        val fields = MutableList(24) { "0" }
        fields[0] = "S"
        fields[1] = "100"
        fields[11] = "120"
        fields[12] = "30"
        fields[13] = "40"
        fields[14] = "10"
        fields[21] = "250"
        val stat = "123 (proot (worker) x) " + fields.joinToString(" ")
        val parsed = ContainerProcessStats.parseStat(stat)
        assertEquals(100, parsed?.ppid)
        assertEquals(200L, parsed?.cpuTicks)
        assertEquals(250L, parsed?.rssPages)
        assertNull(ContainerProcessStats.parseStat("garbage"))
    }

    @Test
    fun cpu_percent_uses_total_core_capacity_and_clamps_exit_drop() {
        val prev = ContainerProcessStats.Snapshot(
            rssBytes = 0, cpuTicks = 1000, processCount = 3, elapsedMs = 10_000
        )
        // 5 秒、8 核、100 ticks/秒：容量 4000 ticks，容器用 400 ticks = 10%。
        val current = prev.copy(cpuTicks = 1400, elapsedMs = 15_000)
        assertEquals(
            10,
            ContainerProcessStats.cpuUsedPercent(prev, current, cores = 8, ticksPerSecond = 100)
        )
        // 进程退出让累计 ticks 变小：钳到 0，不整轮无数据。
        val dropped = prev.copy(cpuTicks = 10, elapsedMs = 15_000)
        assertEquals(
            0,
            ContainerProcessStats.cpuUsedPercent(prev, dropped, cores = 8, ticksPerSecond = 100)
        )
        assertNull(
            ContainerProcessStats.cpuUsedPercent(prev, prev, cores = 8, ticksPerSecond = 100)
        )
    }
}
