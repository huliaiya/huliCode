package com.hulicode.core.security

import java.io.File
import java.io.FileOutputStream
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
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                runCatching { out.fd.sync() }
            }
            runCatching { tmp.setReadable(true, true); tmp.setWritable(true, true) }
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
        runCatching { file.setReadable(true, true); file.setWritable(true, true) }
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
}
