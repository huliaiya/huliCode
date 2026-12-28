package com.hulicode.feature.execution.domain

import com.hulicode.core.security.SecureFileIo
import java.io.File
import java.nio.file.Files

/**
 * 容器内静态 fake-proc：不再绑定宿主 /proc。
 *
 * 宿主 /proc 与容器同 Android UID，容器/插件进程可读其他进程的
 * /proc/<pid>/environ（含插件 IPC token、MCP env 密钥）冒充宿主 API。
 * 改为在 rootfs/proc 下放静态快照文件（cpuinfo/meminfo 等工具常读项），
 * 不暴露任何宿主进程信息。/proc/self、/proc/<pid> 等动态路径不存在，
 * 依赖它们的工具可能降级——这是隔离取舍，宁可缺失也不暴露宿主进程面。
 */
internal object FakeProc {

    fun ensure(rootfs: File) {
        val proc = File(rootfs, "proc")
        runCatching {
            // rootfs 可被容器内进程预埋 symlink：proc/net 目录或固定名
            // 文件是链接时先删链接重建，绝不跟随写到宿主其它文件。
            if (Files.isSymbolicLink(proc.toPath())) proc.delete()
            proc.mkdirs()
            val net = File(proc, "net")
            if (Files.isSymbolicLink(net.toPath())) net.delete()
            val cores = Runtime.getRuntime().availableProcessors().coerceIn(1, 64)
            writeIfChanged(
                File(proc, "cpuinfo"),
                (0 until cores).joinToString("\n") { index ->
                    "processor\t: $index\nmodel name\t: ARM Processor\n"
                }
            )
            writeIfChanged(
                File(proc, "meminfo"),
                "MemTotal:        4194304 kB\nMemFree:         2097152 kB\n" +
                    "MemAvailable:    3145728 kB\nBuffers:          131072 kB\n" +
                    "Cached:           524288 kB\nSwapTotal:             0 kB\nSwapFree:              0 kB\n"
            )
            writeIfChanged(
                File(proc, "stat"),
                "cpu  0 0 0 0 0 0 0 0 0 0\n" +
                    (0 until cores).joinToString("") { "cpu$it 0 0 0 0 0 0 0 0 0 0\n" } +
                    "intr 0\nctxt 0\nbtime 0\nprocesses 1\nprocs_running 1\nprocs_blocked 0\n"
            )
            writeIfChanged(File(proc, "uptime"), "0.00 0.00\n")
            writeIfChanged(File(proc, "loadavg"), "0.00 0.00 0.00 1/1 1\n")
            writeIfChanged(
                File(proc, "version"),
                "Linux version 6.0.0 (hulicode) (gcc) #1 SMP\n"
            )
            writeIfChanged(
                File(proc, "cmdline"),
                "/bin/sh\u0000"
            )
            // net/dev 等常被工具探测，给空表头而非宿主真实网络信息。
            File(proc, "net").mkdirs()
            writeIfChanged(
                File(proc, "net/dev"),
                "Inter-|   Receive                                                |  Transmit\n" +
                    " face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed\n"
            )
        }
    }

    private fun writeIfChanged(file: File, content: String) {
        runCatching {
            if (Files.isSymbolicLink(file.toPath())) file.delete()
            val current = if (file.isFile) {
                runCatching { file.readText() }.getOrNull()
            } else {
                null
            }
            if (current != content) {
                // 原子写：rename 替换链接本身，预埋 symlink 不会被跟随。
                SecureFileIo.writeAtomically(file, content)
            }
        }
    }
}
