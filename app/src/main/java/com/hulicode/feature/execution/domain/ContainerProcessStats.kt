package com.hulicode.feature.execution.domain

import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * 本地容器内部占用采样（首页容器状态卡）。
 *
 * 此前首页显示的是宿主整机占用（/proc/meminfo、/proc/stat 全机百分比），
 * 容器没跑任何东西也显示内存 68% / CPU 56%，与容器无关。容器是 proot
 * （或 tawcroot）进程树、与宿主同内核无 cgroup 限额，容器内 /proc 又是
 * 静态 fake-proc 快照（见 FakeProc），在容器里读 meminfo 只会读到假数。
 * 因此从宿主侧聚合「当前容器进程树」的真实占用：
 *
 * - 根进程：argv[0] 是 libproot.so / libtawcroot.so 且参数含当前容器
 *   rootfs 路径的进程（命令执行、终端、LSP、插件、本地 MCP 都经它进入）；
 * - 客户机进程：根进程的全部后代，外加 exe 位于 rootfs 内的孤儿进程
 *   （proot 已退出但客户机进程被 init 收养时仍算容器占用）。
 *
 * 内存为进程树 RSS 合计（共享页会被重复计，属近似值），百分比的分母是
 * 设备总内存（容器无限额，只能以整机为参照）；CPU 为进程树累计 CPU 时间
 * 差占整机全部核心容量的百分比。容器未运行（无进程）时内存与 CPU 均为 0，
 * 这是真实状态，不再拿宿主占用冒充。
 */
internal object ContainerProcessStats {

    /** 一次采样：容器进程树 RSS 合计、累计 CPU ticks、进程数与采样时刻。 */
    data class Snapshot(
        val rssBytes: Long,
        val cpuTicks: Long,
        val processCount: Int,
        val elapsedMs: Long
    )

    /** 单个同 UID 进程的原始采样，供纯逻辑筛选/聚合与单测使用。 */
    data class ProcessSample(
        val pid: Int,
        val ppid: Int,
        val cpuTicks: Long,
        val rssBytes: Long,
        val isContainerRoot: Boolean,
        val exeInRootfs: Boolean
    )

    /**
     * 采样当前容器进程树。读不到 /proc（极端机型限制）时返回 null，
     * 调用方显示「暂时无法采集」，不回退宿主整机占用。
     */
    fun sample(rootfsPath: String): Snapshot? {
        if (rootfsPath.isBlank()) return null
        val procDir = File("/proc")
        val dirs = runCatching { procDir.listFiles() }.getOrNull() ?: return null
        val uid = Process.myUid()
        val ownPid = Process.myPid()
        val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }
            .getOrNull()?.takeIf { it > 0 } ?: 4096L
        val samples = ArrayList<ProcessSample>()
        for (dir in dirs) {
            val pid = dir.name.toIntOrNull() ?: continue
            if (pid == ownPid) continue
            val sample = readProcess(dir, pid, uid, rootfsPath, pageSize) ?: continue
            samples.add(sample)
        }
        val selected = selectContainerProcesses(samples)
        return Snapshot(
            rssBytes = selected.sumOf { it.rssBytes },
            cpuTicks = selected.sumOf { it.cpuTicks },
            processCount = selected.size,
            elapsedMs = SystemClock.elapsedRealtime()
        )
    }

    private fun readProcess(
        dir: File,
        pid: Int,
        uid: Int,
        rootfsPath: String,
        pageSize: Long
    ): ProcessSample? {
        // 只统计同 UID 进程：容器与 App 同 UID，其他应用进程本就读不到，
        // 读到也与容器无关。
        val statusUid = readStatusUid(File(dir, "status")) ?: return null
        if (statusUid != uid) return null
        val stat = runCatching { File(dir, "stat").readText() }.getOrNull() ?: return null
        val parsed = parseStat(stat) ?: return null
        val cmdline = runCatching { File(dir, "cmdline").readBytes() }.getOrNull()
        val isRoot = cmdline?.let { isContainerRootCmdline(it, rootfsPath) } ?: false
        // exe 在 rootfs 内即客户机进程（孤儿兜底）；根进程的 exe 在
        // nativeLibraryDir，不会命中。readlink 失败（进程刚退出）按未命中。
        val exe = runCatching { Os.readlink(File(dir, "exe").absolutePath) }.getOrNull()
        val exeInRootfs = exe != null && isPathInside(exe, rootfsPath)
        return ProcessSample(
            pid = pid,
            ppid = parsed.ppid,
            cpuTicks = parsed.cpuTicks,
            rssBytes = parsed.rssPages.coerceAtLeast(0L) * pageSize,
            isContainerRoot = isRoot,
            exeInRootfs = exeInRootfs
        )
    }

    /** /proc/<pid>/status 的真实 UID（Uid 行首个数）；读不到返回 null。 */
    private fun readStatusUid(statusFile: File): Int? = runCatching {
        statusFile.bufferedReader().use { reader ->
            var line = reader.readLine()
            while (line != null) {
                if (line.startsWith("Uid:")) {
                    return@use line.substring(4).trim()
                        .split(Regex("\\s+")).firstOrNull()?.toIntOrNull()
                }
                line = reader.readLine()
            }
            null
        }
    }.getOrNull()

    data class ParsedStat(val ppid: Int, val cpuTicks: Long, val rssPages: Long)

    /**
     * 解析 /proc/<pid>/stat：comm 可能含空格/括号，从最后一个右括号后数。
     * 右括号后首字段是 state（总第 3 字段），ppid/utime/stime/cutime/
     * cstime/rss 为总第 4/14/15/16/17/24 字段，即 rest 下标 1/11/12/13/14/21。
     *
     * cpuTicks 含 cutime/cstime（已 wait 的子进程累计）：短命进程在两次
     * 5 秒采样之间出生又退出时从不出现在任何一次采样里，只算
     * utime+stime 会系统性偏低；父进程 wait 后其 cutime 包含该子进程
     * 全量，补回这部分。存活子进程尚未被 wait、不在父 cutime 里且被
     * 单独采样，不会重复计。
     */
    fun parseStat(stat: String): ParsedStat? {
        val rest = stat.substringAfterLast(") ", missingDelimiterValue = "")
        if (rest.isEmpty()) return null
        val fields = rest.trim().split(Regex("\\s+"))
        val ppid = fields.getOrNull(1)?.toIntOrNull() ?: return null
        val utime = fields.getOrNull(11)?.toLongOrNull() ?: return null
        val stime = fields.getOrNull(12)?.toLongOrNull() ?: return null
        val cutime = fields.getOrNull(13)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val cstime = fields.getOrNull(14)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val rssPages = fields.getOrNull(21)?.toLongOrNull() ?: 0L
        return ParsedStat(
            ppid = ppid,
            cpuTicks = utime + stime + cutime + cstime,
            rssPages = rssPages
        )
    }

    /**
     * 是否容器根进程：argv[0] 文件名是 proot/tawcroot 二进制，且某个参数
     * 正是当前容器 rootfs（-r 的值）或位于其内。只认当前容器，其他容器
     * profile 的进程不计入当前容器状态。
     */
    fun isContainerRootCmdline(cmdline: ByteArray, rootfsPath: String): Boolean {
        val args = cmdline.toString(Charsets.UTF_8)
            .split('\u0000')
            .filter { it.isNotEmpty() }
        val argv0 = args.firstOrNull() ?: return false
        val binName = argv0.substringAfterLast('/')
        if (binName != "libproot.so" && binName != "libtawcroot.so") return false
        return args.drop(1).any { it == rootfsPath || isPathInside(it, rootfsPath) }
    }

    /** [path] 是否位于 [dir] 内（按路径段边界，避免 rootfs2 误命中 rootfs）。 */
    fun isPathInside(path: String, dir: String): Boolean {
        val normalizedDir = dir.trimEnd('/')
        if (normalizedDir.isEmpty()) return false
        // exe 链接在文件被删/替换时带 " (deleted)" 后缀，先剥掉再比。
        val normalizedPath = path.removeSuffix(" (deleted)")
        return normalizedPath == normalizedDir ||
            normalizedPath.startsWith("$normalizedDir/")
    }

    /**
     * 选出容器进程：根进程 + exe 在 rootfs 内的进程为种子，再沿 ppid
     * 关系收全部后代（客户机进程的 exe 也在 rootfs 内，但解释器脚本、
     * 绑定目录里的程序 exe 可能在 rootfs 外，后代关系才是完整口径）。
     */
    fun selectContainerProcesses(samples: List<ProcessSample>): List<ProcessSample> {
        if (samples.isEmpty()) return emptyList()
        val byPid = samples.associateBy { it.pid }
        val childrenByPpid = samples.groupBy { it.ppid }
        val selected = LinkedHashMap<Int, ProcessSample>()
        val queue = ArrayDeque<ProcessSample>()
        for (sample in samples) {
            if (sample.isContainerRoot || sample.exeInRootfs) queue.add(sample)
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (selected.put(current.pid, current) != null) continue
            childrenByPpid[current.pid]?.forEach { child ->
                if (child.pid !in selected && byPid.containsKey(child.pid)) {
                    queue.add(child)
                }
            }
        }
        return selected.values.toList()
    }

    /**
     * 两次采样间的容器 CPU 百分比（占整机全部核心容量，0–100）。
     * 进程退出会让累计 ticks 变小，此时差值钳到 0 而不是整轮无数据。
     */
    fun cpuUsedPercent(
        prev: Snapshot,
        current: Snapshot,
        cores: Int,
        ticksPerSecond: Long
    ): Int? {
        val elapsedMs = current.elapsedMs - prev.elapsedMs
        if (elapsedMs <= 0 || cores <= 0 || ticksPerSecond <= 0) return null
        val deltaTicks = (current.cpuTicks - prev.cpuTicks).coerceAtLeast(0L)
        val capacityTicks = elapsedMs * ticksPerSecond * cores / 1_000.0
        if (capacityTicks <= 0) return null
        return (deltaTicks * 100.0 / capacityTicks).toInt().coerceIn(0, 100)
    }

    fun clockTicksPerSecond(): Long =
        runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrNull()
            ?.takeIf { it > 0 } ?: 100L
}
