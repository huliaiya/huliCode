package com.hulicode.core.workspace

import java.io.File
import java.nio.file.Files

/**
 * 媒体临时副本的归属判定与在用登记。
 *
 * 背景（P1-1）：本地模式 copyToLocal 直返宿主原文件，旧删除逻辑只按命名模式
 * （父目录 `hulicode_remote_*.dir` / 文件 `hulicode_plugin_*.copy`）递归删除，
 * 用户自己的媒体恰好放在同名目录下时，关标签就会把整个目录删掉，目录内符号
 * 链接还会连带删到外部目标。
 *
 * 现在删除前必须同时满足：
 * 1. canonical 路径确属 App 缓存根的直接子项（远程副本目录 / 插件副本文件
 *    都由 File.createTempFile 落在 cacheDir 下，结构固定）；
 * 2. 文件与父目录本身都不是符号链接；
 * 3. 命名符合 createTempFile 的随机段结构（前缀 + 随机段 + 后缀）。
 * 任一不满足一律不删。远程副本也只删该文件本身，父目录仅在删空后才删，
 * 绝不 deleteRecursively——目录里混进的其它文件/链接不会被连带删除。
 */
object TempCopyGuard {

    private const val REMOTE_DIR_PREFIX = "hulicode_remote_"
    private const val REMOTE_DIR_SUFFIX = ".dir"
    private const val PLUGIN_FILE_PREFIX = "hulicode_plugin_"
    private const val PLUGIN_FILE_SUFFIX = ".copy"

    /** createTempFile 随机段：非空、只含字母数字（JVM 实现为数字串）。 */
    private fun hasTempRandomSegment(name: String, prefix: String, suffix: String): Boolean {
        if (!name.startsWith(prefix) || !name.endsWith(suffix)) return false
        val middle = name.removePrefix(prefix).removeSuffix(suffix)
        return middle.isNotEmpty() && middle.all { it.isLetterOrDigit() }
    }

    private fun isSymlink(file: File): Boolean =
        runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(true)

    private fun canonicalOrNull(file: File): File? =
        runCatching { file.canonicalFile }.getOrNull()

    /**
     * 判定 [localPath] 是否为确属本 App 缓存根 [cacheRoots] 的媒体临时副本。
     * 返回可安全删除的目标（文件本身）；不属临时副本（本地原文件、缓存根外
     * 同名目录、符号链接、结构不符）返回 null，调用方不得删除。
     */
    fun ownedTempCopyFile(localPath: String?, cacheRoots: List<File>): File? {
        if (localPath.isNullOrBlank() || cacheRoots.isEmpty()) return null
        val file = File(localPath)
        if (isSymlink(file)) return null
        val canonicalFile = canonicalOrNull(file) ?: return null
        val canonicalRoots = cacheRoots.mapNotNull { canonicalOrNull(it) }
        if (canonicalRoots.isEmpty()) return null

        // 插件副本：cacheDir/hulicode_plugin_<随机>.copy（直接子文件）
        if (hasTempRandomSegment(file.name, PLUGIN_FILE_PREFIX, PLUGIN_FILE_SUFFIX)) {
            val parent = canonicalFile.parentFile ?: return null
            if (canonicalRoots.any { it.path == parent.path }) return canonicalFile
            return null
        }

        // 远程副本：cacheDir/hulicode_remote_<随机>.dir/<原文件名>
        val parent = file.parentFile ?: return null
        if (!hasTempRandomSegment(parent.name, REMOTE_DIR_PREFIX, REMOTE_DIR_SUFFIX)) return null
        if (isSymlink(parent)) return null
        val canonicalParent = canonicalOrNull(parent) ?: return null
        // canonical 父目录必须是缓存根的直接子目录，且文件 canonical 父级与之
        // 一致（中间任一层符号链接都会让两者对不上或把父级移出缓存根）。
        if (canonicalFile.parentFile?.path != canonicalParent.path) return null
        val grandParent = canonicalParent.parentFile ?: return null
        if (canonicalRoots.none { it.path == grandParent.path }) return null
        return canonicalFile
    }

    /**
     * 删除确属缓存根的临时副本。远程副本删文件后仅当目录已空才删目录；
     * 目录里还有其它内容时保留目录与其中文件。校验失败什么都不删。
     * 返回是否实际删除了文件。
     */
    fun deleteOwnedTempCopy(localPath: String?, cacheRoots: List<File>): Boolean {
        val target = ownedTempCopyFile(localPath, cacheRoots) ?: return false
        val parent = target.parentFile
        val deleted = runCatching { target.delete() }.getOrDefault(false)
        if (deleted && parent != null &&
            hasTempRandomSegment(parent.name, REMOTE_DIR_PREFIX, REMOTE_DIR_SUFFIX)
        ) {
            // 只删空目录：File.delete() 对非空目录本就失败，这里再显式核一遍，
            // 避免目录里混入的文件/链接被连带处理。
            val remaining = runCatching { parent.list() }.getOrNull()
            if (remaining != null && remaining.isEmpty()) {
                runCatching { parent.delete() }
            }
        }
        return deleted
    }
}

/**
 * 正在被预览/使用的临时副本登记（引用计数，按 canonical 路径）。
 *
 * 远程缓存配额淘汰此前只看 mtime，可能把正在预览的文件删掉；编辑器打开
 * 媒体时登记、关标签/换文件时注销，淘汰时跳过已登记者。登记对象可以是
 * 副本文件本身或其父目录，淘汰方按目录判定（见 [isInUse]）。
 */
object TempCopyInUseRegistry {

    private val counts = HashMap<String, Int>()

    private fun key(path: String): String =
        runCatching { File(path).canonicalPath }.getOrDefault(path)

    @Synchronized
    fun register(path: String?) {
        if (path.isNullOrBlank()) return
        val k = key(path)
        counts[k] = (counts[k] ?: 0) + 1
    }

    @Synchronized
    fun unregister(path: String?) {
        if (path.isNullOrBlank()) return
        val k = key(path)
        val next = (counts[k] ?: 0) - 1
        if (next <= 0) counts.remove(k) else counts[k] = next
    }

    /** [dir] 本身或其下任一已登记文件存在时视为在用。 */
    @Synchronized
    fun isInUse(dir: File): Boolean {
        if (counts.isEmpty()) return false
        val dirPath = key(dir.absolutePath)
        val prefix = if (dirPath.endsWith(File.separator)) dirPath else dirPath + File.separator
        return counts.keys.any { it == dirPath || it.startsWith(prefix) }
    }

    @Synchronized
    internal fun clearForTest() {
        counts.clear()
    }
}
