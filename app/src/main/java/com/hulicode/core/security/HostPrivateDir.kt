package com.hulicode.core.security

import com.hulicode.core.util.FileLogger
import java.io.File
import java.nio.file.Files

/**
 * 宿主私有目录：filesDir 下的 host-private，不经 PRoot 绑定进容器。
 *
 * 容器绑定目录 filesDir/hulicode 对容器内任意进程可读写，全局权限规则、
 * 项目信任记录、全局 MCP 配置与全局/私有项目记忆此前都放在那里，容器内
 * 进程可直接改写信任记录给自己授权、读走 MCP env/headers 凭据、篡改记忆。
 * 现在这些真源一律迁到本目录；旧绑定目录里的同名文件/目录在首次访问时
 * 迁入并删除旧副本，容器侧不再留真源。
 */
object HostPrivateDir {
    private const val TAG = "HostPrivateDir"
    const val DIR_NAME = "host-private"
    const val LEGACY_DIR_NAME = "hulicode"

    /** 由 filesDir 定位私有目录（不创建）。 */
    fun dir(filesDir: File): File = File(filesDir, DIR_NAME)

    /** 由绑定目录 hulicodeDir 反推 filesDir 再定位私有目录（不创建）。 */
    fun fromBoundDir(boundDir: File): File =
        File(boundDir.absoluteFile.parentFile ?: boundDir, DIR_NAME)

    /**
     * 把旧绑定目录里的单个文件迁到私有目录并删除旧文件，返回私有目标。
     * 私有目标已存在时以私有为准、旧文件直接删除；旧文件是符号链接时
     * 不跟随复制（可能指向宿主其它私有文件），只删链接本身。
     */
    fun migrateFile(boundDir: File, fileName: String): File {
        val target = File(fromBoundDir(boundDir).apply { mkdirs() }, fileName)
        val legacy = File(boundDir, fileName)
        if (legacy.isFile || Files.isSymbolicLink(legacy.toPath())) {
            runCatching {
                if (!target.isFile && !Files.isSymbolicLink(legacy.toPath())) {
                    SecureFileIo.writeAtomically(target, legacy.readBytes())
                }
                legacy.delete()
                FileLogger.i(TAG, "已迁出容器绑定目录: $fileName")
            }.onFailure {
                FileLogger.w(TAG, "迁移 $fileName 失败: ${it.message}")
            }
        }
        return target
    }

    /**
     * 把旧绑定目录里的整个目录迁到私有目录下同名位置，返回私有目标目录。
     * 目标不存在时整体改名；两者并存时逐文件合并（私有已有文件优先，
     * 旧文件不覆盖），合并后删除旧目录残留。任一侧是符号链接时不跟随：
     * 旧目录是链接只删链接，目标是链接则不迁移也不删除旧数据。
     */
    fun migrateDir(boundDir: File, dirName: String): File {
        val target = File(fromBoundDir(boundDir), dirName)
        val legacy = File(boundDir, dirName)
        if (Files.isSymbolicLink(legacy.toPath())) {
            runCatching { legacy.delete() }
            return target
        }
        if (!legacy.isDirectory) return target
        if (Files.isSymbolicLink(target.toPath())) return target
        runCatching {
            if (!target.exists()) {
                target.parentFile?.mkdirs()
                try {
                    Files.move(legacy.toPath(), target.toPath())
                } catch (e: Exception) {
                    mergeDir(legacy, target)
                    deleteRecursivelyNoFollow(legacy)
                }
            } else {
                mergeDir(legacy, target)
                deleteRecursivelyNoFollow(legacy)
            }
            FileLogger.i(TAG, "目录已迁出容器绑定目录: $dirName")
        }.onFailure {
            FileLogger.w(TAG, "迁移目录 $dirName 失败: ${it.message}")
        }
        return target
    }

    /** 逐文件合并：目标已有同名文件时保留目标、丢弃旧文件；链接不跟随复制。 */
    private fun mergeDir(from: File, to: File) {
        to.mkdirs()
        from.listFiles()?.forEach { child ->
            val dest = File(to, child.name)
            when {
                Files.isSymbolicLink(child.toPath()) -> child.delete()
                child.isDirectory -> {
                    if (!Files.isSymbolicLink(dest.toPath())) mergeDir(child, dest)
                }
                child.isFile -> {
                    if (!dest.exists()) {
                        SecureFileIo.writeAtomically(dest, child.readBytes())
                    }
                    child.delete()
                }
            }
        }
    }

    private fun deleteRecursivelyNoFollow(file: File) {
        if (Files.isSymbolicLink(file.toPath()) || !file.isDirectory) {
            file.delete()
            return
        }
        file.listFiles()?.forEach { deleteRecursivelyNoFollow(it) }
        file.delete()
    }
}
