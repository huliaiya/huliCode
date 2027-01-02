package com.hulicode.core.security

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 敏感文件的安全原子写：临时文件用随机名在目标目录内新建（不跟随预埋的
 * `<name>.tmp` 符号链接），写完后 rename 覆盖目标（rename 替换链接本身，
 * 不跟随目标处预埋的符号链接写到宿主其它文件）。
 *
 * 容器绑定目录可被容器内进程任意写入，固定名 tmp / 直接 writeText 都会被
 * 预埋符号链接劫持到宿主私有文件；凡写凭据/令牌/响应文件一律走这里。
 */
object SecureFileIo {

    // OsConstants 未公开 O_DIRECTORY、Os 未公开 openat（SDK 存根无此符号，
    // 直接引用编译不过）。标志位取 Linux 通用值（arm64/x86_64 一致：
    // O_DIRECTORY=0200000、O_NOFOLLOW=0400000 八进制），openat 走反射调用，
    // 平台真没有该方法时回退 NIO（见 openNoFollowDirFd 的 Unsupported 分支）。
    private const val O_DIRECTORY_LINUX = 0x10000
    private const val O_NOFOLLOW_LINUX = 0x20000

    fun writeAtomically(file: File, content: String) =
        writeAtomically(file, content.toByteArray(Charsets.UTF_8))

    /**
     * 带可信根的原子写：[base] 到目标父目录之间任一已存在组件是符号链接即拒绝，
     * 防容器预埋目录链接把凭据写到宿主其它位置。
     */
    fun writeAtomically(file: File, bytes: ByteArray, base: File) {
        val parent = file.absoluteFile.parentFile ?: error("目标文件缺少父目录: $file")
        if (hasSymlinkComponent(base.absoluteFile, parent)) {
            error("目标父目录包含符号链接，已拒绝写入: ${file.name}")
        }
        writeAtomicallyInternal(file, bytes)
    }

    fun writeAtomically(file: File, bytes: ByteArray) {
        // 无可信根时至少查父目录本身：预埋的 credentials/.hulicode 目录链接
        // 在此层级；更上层可能是 App 私有目录或用户链接的工作区，不查以免误伤。
        // 需要全链校验的调用方用带 base 的重载。
        val parent = file.absoluteFile.parentFile ?: error("目标文件缺少父目录: $file")
        if (Files.isSymbolicLink(parent.toPath())) {
            error("目标父目录包含符号链接，已拒绝写入: ${file.name}")
        }
        writeAtomicallyInternal(file, bytes)
    }

    private fun writeAtomicallyInternal(file: File, bytes: ByteArray) {
        val parent = file.absoluteFile.parentFile ?: error("目标文件缺少父目录: $file")
        parent.mkdirs()
        val tmp = File.createTempFile(".hulicode-", ".tmp", parent)
        try {
            // 写明文前先显式收紧到 owner-only（600）：createTempFile 在
            // POSIX 上虽默认 600，但 setReadable(true, true) 只加 owner 位、
            // 不清 group/other，umask/文件系统差异下可能留下 644 窗口。
            // 注意：容器进程与 App 同 UID（proot 伪 root），600 挡不住
            // 容器内进程，只挡其他 App/用户，属纵深防御而非隔离边界。
            restrictToOwner(tmp)
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                runCatching { out.fd.sync() }
            }
            restrictToOwner(tmp)
            try {
                Files.move(
                    tmp.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                )
            } catch (e: AtomicMoveNotSupportedException) {
                // 非原子回退：先删目标（符号链接只删链接本身）再 rename，绝不 writeText 跟随链接。
                if (Files.isSymbolicLink(file.toPath()) || file.exists()) file.delete()
                if (!tmp.renameTo(file)) error("无法写入文件: ${file.name}")
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
        restrictToOwner(file)
    }

    /** 清除 group/other 读写执行位，只保留 owner 读写（600）。 */
    private fun restrictToOwner(file: File) {
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }
    }

    /** 路径任一已存在组件是符号链接时返回 true（用于拒绝跟随链接读/写）。 */
    fun hasSymlinkComponent(base: File, target: File): Boolean {
        var current: File? = target.absoluteFile
        val basePath = base.absoluteFile.path
        while (current != null && current.path.length >= basePath.length) {
            if (Files.isSymbolicLink(current.toPath())) return true
            if (current.path == basePath) break
            current = current.parentFile
        }
        return false
    }

    /**
     * [openNoFollow] 打开的普通文件流与打开时刻的 fstat 信息：
     * [size] 大小、[linkCount] 硬链接数（-1 未知）、[executable]
     * 是否带任一执行位。备份导出据此拒绝 hardlink（指向可信根外
     * 私有文件的硬链接不跟随符号链接检查）并记录可执行位。
     */
    class NoFollowFile(
        val stream: InputStream,
        val size: Long,
        val linkCount: Long = -1L,
        val executable: Boolean = false
    ) : AutoCloseable {
        override fun close() = stream.close()
    }

    /**
     * 在可信根 [base] 内打开 [file] 且不跟随任何符号链接，防 TOCTOU：
     * 先 `isSymbolicLink` 检查再 `readText` 之间，容器进程可把文件/父目录
     * 换成指向宿主私有凭证的链接，检查与读取必须原子化。
     *
     * Android 上用 dirfd 逐级 `openat(O_NOFOLLOW)` 从 [base] 走到目标：
     * 任一组件在打开瞬间是链接即失败，打开后换名也不影响已打开的 fd。
     * 非 Android（JVM 单测）回退 NIO `NOFOLLOW_LINKS` 打开 + 打开后
     * canonical 路径复查。目标不在 [base] 内、不是普通文件或任一组件
     * 是链接时返回 null。
     */
    fun openNoFollow(base: File, file: File): NoFollowFile? {
        val baseAbs = base.absoluteFile
        val fileAbs = file.absoluteFile
        val rel = runCatching { fileAbs.relativeTo(baseAbs) }.getOrNull() ?: return null
        val parts = rel.path.split(File.separator).filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." }) return null
        if (Files.isSymbolicLink(baseAbs.toPath())) return null
        return when (val result = openNoFollowDirFd(baseAbs, parts)) {
            is DirFdResult.Opened -> result.file
            // dirfd 真拒绝（链接/不存在/非普通文件）不得再走 NIO 回退，
            // 否则 Android 上重新打开 TOCTOU 窗口。
            DirFdResult.Rejected -> null
            // openat 是隐藏 API，部分机型反射拿不到（NoSuchMethod）；
            // 不能就此判文件不可读（记忆管理全库「文件不可读」即此因）：
            // 先用公开 Os.open 全路径 + O_NOFOLLOW 打开（末级链接原子拒绝，
            // 父级组件打开前后复查无链接且 canonical 仍在根内），
            // 平台连 Os.open 都没有（JVM 桩）才回退 NIO。
            DirFdResult.Unsupported -> when (val osResult = openNoFollowOsPath(baseAbs, fileAbs)) {
                is DirFdResult.Opened -> osResult.file
                DirFdResult.Rejected -> null
                DirFdResult.Unsupported -> openNoFollowNio(baseAbs, fileAbs)
            }
        }
    }

    /**
     * 公开 `Os.open(path, O_RDONLY|O_NOFOLLOW)` 打开：末级符号链接由内核
     * 原子拒绝（ELOOP）；父级组件在打开前后各查一次无链接、canonical
     * 仍在 [base] 内，任一不符关闭 fd 拒绝。旧坏文件本身没坏，换打开
     * 路径后即可正常读/编辑，无需删除重建。
     */
    private fun openNoFollowOsPath(base: File, file: File): DirFdResult {
        if (hasSymlinkComponent(base, file)) return DirFdResult.Rejected
        var fd: java.io.FileDescriptor? = null
        try {
            fd = android.system.Os.open(
                file.absolutePath,
                android.system.OsConstants.O_RDONLY or O_NOFOLLOW_LINUX,
                0
            )
            val stat = android.system.Os.fstat(fd)
            if (!android.system.OsConstants.S_ISREG(stat.st_mode) ||
                hasSymlinkComponent(base, file)
            ) {
                android.system.Os.close(fd)
                return DirFdResult.Rejected
            }
            val baseCanonical = runCatching { base.canonicalFile }.getOrNull()
            val fileCanonical = runCatching { file.canonicalFile }.getOrNull()
            if (baseCanonical == null || fileCanonical == null ||
                !fileCanonical.path.startsWith(baseCanonical.path + File.separator)
            ) {
                android.system.Os.close(fd)
                return DirFdResult.Rejected
            }
            val stream = FileInputStream(fd)
            fd = null
            return DirFdResult.Opened(
                NoFollowFile(
                    stream,
                    stat.st_size,
                    linkCount = stat.st_nlink,
                    executable = stat.st_mode and 0b001001001 != 0
                )
            )
        } catch (e: android.system.ErrnoException) {
            runCatching { fd?.let { android.system.Os.close(it) } }
            return if (e.errno == android.system.OsConstants.ENOSYS) {
                DirFdResult.Unsupported
            } else {
                DirFdResult.Rejected
            }
        } catch (e: Exception) {
            runCatching { fd?.let { android.system.Os.close(it) } }
            return DirFdResult.Unsupported
        }
    }

    private sealed interface DirFdResult {
        data class Opened(val file: NoFollowFile) : DirFdResult
        data object Rejected : DirFdResult
        data object Unsupported : DirFdResult
    }

    /** dirfd 逐级打开；平台不支持（JVM 桩）时返回 [DirFdResult.Unsupported] 走回退。 */
    private fun openNoFollowDirFd(base: File, parts: List<String>): DirFdResult {
        var dirFd: java.io.FileDescriptor? = null
        try {
            dirFd = android.system.Os.open(
                base.absolutePath,
                android.system.OsConstants.O_RDONLY or O_DIRECTORY_LINUX or O_NOFOLLOW_LINUX,
                0
            )
            for ((index, part) in parts.withIndex()) {
                val isLast = index == parts.lastIndex
                val flags = android.system.OsConstants.O_RDONLY or
                    O_NOFOLLOW_LINUX or
                    if (isLast) 0 else O_DIRECTORY_LINUX
                val next = openAt(dirFd, part, flags)
                android.system.Os.close(dirFd)
                dirFd = next
            }
            val stat = android.system.Os.fstat(dirFd)
            if (!android.system.OsConstants.S_ISREG(stat.st_mode)) {
                android.system.Os.close(dirFd)
                return DirFdResult.Rejected
            }
            val stream = FileInputStream(dirFd)
            dirFd = null // 所有权移交 stream，关闭 stream 即关闭 fd。
            return DirFdResult.Opened(
                NoFollowFile(
                    stream,
                    stat.st_size,
                    linkCount = stat.st_nlink,
                    executable = stat.st_mode and 0b001001001 != 0
                )
            )
        } catch (e: android.system.ErrnoException) {
            runCatching { dirFd?.let { android.system.Os.close(it) } }
            // ENOSYS/EINVAL：平台未实现 openat 或不认标志位，回退公开
            // Os.open 路径（仍 O_NOFOLLOW，不打开 TOCTOU 窗口）；
            // 其余（ELOOP 链接/不存在/非目录）是真拒绝，不回退。
            return if (e.errno == android.system.OsConstants.ENOSYS ||
                e.errno == android.system.OsConstants.EINVAL
            ) {
                DirFdResult.Unsupported
            } else {
                DirFdResult.Rejected
            }
        } catch (e: Exception) {
            // JVM 桩抛 RuntimeException("Stub!")：平台不支持，回退 NIO。
            runCatching { dirFd?.let { android.system.Os.close(it) } }
            return DirFdResult.Unsupported
        }
    }

    /**
     * 反射调用 `Os.openat`（SDK 存根未公开该方法，直接引用 unresolved）。
     * 方法不存在抛 [NoSuchMethodException]，由调用方按 Unsupported 回退 NIO；
     * 底层 [android.system.ErrnoException] 原样上抛，保留真拒绝语义。
     */
    private fun openAt(
        dirFd: java.io.FileDescriptor?,
        part: String,
        flags: Int
    ): java.io.FileDescriptor {
        val fd = dirFd ?: error("dirfd 为空")
        val method = android.system.Os::class.java.getMethod(
            "openat",
            java.io.FileDescriptor::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        )
        return try {
            method.invoke(null, fd, part, flags, 0) as java.io.FileDescriptor
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw e.targetException ?: e
        }
    }

    /** NIO 回退：NOFOLLOW 打开 + 打开后 canonical 复查（仍在根内且无链接组件）。 */
    private fun openNoFollowNio(base: File, file: File): NoFollowFile? {
        if (hasSymlinkComponent(base, file)) return null
        // 部分 Android NIO 实现不支持 NOFOLLOW_LINKS（抛
        // UnsupportedOperationException）：此时已查过无链接组件，
        // 退普通 READ 打开，打开后 canonical/链接复查仍在下方执行，
        // 不能把平台不支持误判成文件不可读。
        val channel = try {
            java.nio.channels.FileChannel.open(
                file.toPath(),
                java.nio.file.StandardOpenOption.READ,
                java.nio.file.LinkOption.NOFOLLOW_LINKS
            )
        } catch (e: UnsupportedOperationException) {
            runCatching {
                java.nio.channels.FileChannel.open(
                    file.toPath(),
                    java.nio.file.StandardOpenOption.READ
                )
            }.getOrNull() ?: return null
        } catch (e: Exception) {
            return null
        }
        val baseCanonical = runCatching { base.canonicalFile }.getOrNull()
        val fileCanonical = runCatching { file.canonicalFile }.getOrNull()
        if (baseCanonical == null || fileCanonical == null ||
            !fileCanonical.path.startsWith(baseCanonical.path + File.separator) ||
            hasSymlinkComponent(base, file)
        ) {
            runCatching { channel.close() }
            return null
        }
        val size = runCatching { channel.size() }.getOrDefault(-1L)
        if (size < 0) {
            runCatching { channel.close() }
            return null
        }
        val linkCount = runCatching {
            (Files.getAttribute(
                file.toPath(), "unix:nlink",
                java.nio.file.LinkOption.NOFOLLOW_LINKS
            ) as? Number)?.toLong()
        }.getOrNull() ?: -1L
        val executable = runCatching {
            val perms = Files.getAttribute(
                file.toPath(), "posix:permissions",
                java.nio.file.LinkOption.NOFOLLOW_LINKS
            ) as? Set<*>
            perms?.any {
                it.toString().endsWith("_EXECUTE")
            } ?: file.canExecute()
        }.getOrDefault(file.canExecute())
        return NoFollowFile(
            java.nio.channels.Channels.newInputStream(channel), size,
            linkCount = linkCount, executable = executable
        )
    }

    /**
     * [openNoFollow] + 限量读入内存：超过 [maxBytes] 返回 null。
     * 读取量以打开时刻 fstat 大小为准并封顶，文件被并发追加也不会超读。
     */
    fun readBytesNoFollow(base: File, file: File, maxBytes: Long): ByteArray? {
        val opened = openNoFollow(base, file) ?: return null
        // hardlink 指向可信根外私有文件时 NOFOLLOW 检查看不出来：
        // 链接数 >1 一律拒绝（未知 -1 时不误伤，Android fstat 有真值）。
        if (opened.linkCount > 1 || opened.size > maxBytes) {
            opened.close()
            return null
        }
        return opened.use { input ->
            val out = java.io.ByteArrayOutputStream(opened.size.toInt().coerceAtLeast(0))
            val buffer = ByteArray(64 * 1024)
            var remaining = opened.size
            while (remaining > 0) {
                val n = input.stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (n < 0) break
                out.write(buffer, 0, n)
                remaining -= n
            }
            out.toByteArray()
        }
    }
}
