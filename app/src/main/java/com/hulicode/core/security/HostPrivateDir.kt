package com.hulicode.core.security

import com.hulicode.core.util.FileLogger
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * 宿主私有目录：filesDir 下的 host-private，不经 PRoot 绑定进容器。
 *
 * 容器绑定目录 filesDir/hulicode 对容器内任意进程可读写。全局权限规则、
 * 项目信任记录、全局 MCP 配置、全局/私有项目记忆，以及提示词
 * （prompts/prompts.custom）、技能（skills）、子代理定义（agents）、
 * 环境工具（bin/lib）、git credential helper 与 provision.sh 的**真源**
 * 一律放在本目录；旧绑定目录里的同名文件/目录在首次访问时迁入并删除旧
 * 副本。容器内仍需按 `/root/.hulicode/...` 路径执行技能脚本与 bin 工具，
 * 故每次启动容器前由 [syncBoundCopies] 把真源单向镜像到绑定目录：
 * 绑定侧只是只读语义的副本，容器内对副本的改动不会被宿主采信，
 * 下次启动容器时被真源覆盖/清除。技能/提示词/子代理的增删改请经
 * App 界面或文件工具（文件工具的 `~/.hulicode/...` 路径已映射到真源），
 * 在容器 shell 里直接改 `~/.hulicode/skills` 等目录不再生效。
 */
object HostPrivateDir {
    private const val TAG = "HostPrivateDir"
    const val DIR_NAME = "host-private"
    const val LEGACY_DIR_NAME = "hulicode"

    /** 真源在私有目录、绑定目录只留镜像副本的子目录。 */
    val PRIVATE_SUBDIRS = listOf(
        "prompts", "prompts.custom", "skills", "agents", "bin", "lib"
    )

    /** 真源在私有目录、绑定目录只留镜像副本的单文件。 */
    val PRIVATE_FILES = listOf(
        "skills.json", "agents.json", "git-credential-hulicode", "provision.sh"
    )

    /** 由 filesDir 定位私有目录（不创建）。 */
    fun dir(filesDir: File): File = File(filesDir, DIR_NAME)

    /** 由绑定目录 hulicodeDir 反推 filesDir 再定位私有目录（不创建）。 */
    fun fromBoundDir(boundDir: File): File =
        File(boundDir.absoluteFile.parentFile ?: boundDir, DIR_NAME)

    /** [name] 是否为迁出绑定的子目录/文件（文件工具路径映射与监听据此分流）。 */
    fun isPrivateEntry(name: String): Boolean =
        name in PRIVATE_SUBDIRS || name in PRIVATE_FILES

    /**
     * 把旧绑定目录里的单个文件迁到私有目录并删除旧文件，返回私有目标。
     * 私有目标已存在时以私有为准、旧文件直接删除；旧文件是符号链接时
     * 不跟随复制（可能指向宿主其它私有文件），只删链接本身。
     * 目标处预埋符号链接时先删链接再写，绝不跟随。
     */
    fun migrateFile(boundDir: File, fileName: String): File {
        val target = File(fromBoundDir(boundDir).apply { mkdirs() }, fileName)
        if (Files.isSymbolicLink(target.toPath())) {
            runCatching { target.delete() }
        }
        val legacy = File(boundDir, fileName)
        if (legacy.isFile || Files.isSymbolicLink(legacy.toPath())) {
            runCatching {
                if (!target.isFile && !Files.isSymbolicLink(legacy.toPath())) {
                    SecureFileIo.writeAtomically(target, legacy.readBytes())
                    if (legacy.canExecute()) target.setExecutable(true, false)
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
     * 一律逐文件合并（私有已有文件优先，旧文件不覆盖），**禁止整目录
     * rename**：整目录 move 会把嵌套符号链接原样带进私有目录，日后宿主
     * 读/写跟随链接即越界。合并时链接不跟随复制、只删链接本身；合并后
     * 再扫一遍目标，删掉此前版本整目录 move 带入的残留链接。
     * 任一侧根是符号链接时不跟随：旧目录是链接只删链接，
     * 目标是链接则删链接后按普通目录重建（真源目录不允许是链接）。
     */
    fun migrateDir(boundDir: File, dirName: String): File {
        val target = File(fromBoundDir(boundDir), dirName)
        val legacy = File(boundDir, dirName)
        if (Files.isSymbolicLink(target.toPath())) {
            runCatching { target.delete() }
        }
        if (Files.isSymbolicLink(legacy.toPath())) {
            runCatching { legacy.delete() }
            sweepSymlinks(target)
            return target
        }
        if (!legacy.isDirectory) {
            sweepSymlinks(target)
            return target
        }
        runCatching {
            mergeDir(legacy, target)
            deleteRecursivelyNoFollow(legacy)
            sweepSymlinks(target)
            FileLogger.i(TAG, "目录已迁出容器绑定目录: $dirName")
        }.onFailure {
            FileLogger.w(TAG, "迁移目录 $dirName 失败: ${it.message}")
        }
        return target
    }

    /** 逐文件合并：目标已有同名文件时保留目标、丢弃旧文件；链接不跟随复制。 */
    private fun mergeDir(from: File, to: File) {
        if (Files.isSymbolicLink(to.toPath())) to.delete()
        // 目标处是同名文件而旧侧是目录：把文件改名保留，不直接删（数据丢失边角）。
        if (to.exists() && !to.isDirectory) {
            val aside = uniqueAside(to)
            if (!to.renameTo(aside)) {
                FileLogger.w(TAG, "合并冲突且无法改名保留: ${to.name}")
                return
            }
        }
        to.mkdirs()
        from.listFiles()?.forEach { child ->
            val dest = File(to, child.name)
            when {
                Files.isSymbolicLink(child.toPath()) -> child.delete()
                child.isDirectory -> mergeDir(child, dest)
                child.isFile -> {
                    if (Files.isSymbolicLink(dest.toPath())) dest.delete()
                    // 目标处是同名目录：旧文件改名保留，不静默丢弃。
                    val target = if (dest.isDirectory) uniqueAside(dest) else dest
                    if (!target.exists()) {
                        SecureFileIo.writeAtomically(target, child.readBytes())
                        if (child.canExecute()) target.setExecutable(true, false)
                    }
                    child.delete()
                }
            }
        }
    }

    private fun uniqueAside(file: File): File {
        var candidate = File(file.parentFile, file.name + ".legacy")
        var index = 1
        while (candidate.exists() || Files.isSymbolicLink(candidate.toPath())) {
            candidate = File(file.parentFile, file.name + ".legacy-" + index)
            index++
        }
        return candidate
    }

    /**
     * 镜像类子目录的真源定位：真源尚不存在时先把旧绑定目录迁入，
     * 已存在时直接返回真源（绑定侧同名目录只是镜像副本，绝不把副本
     * 内容合并回真源，否则容器篡改副本即可污染提示词/技能）。
     */
    fun privateDir(boundDir: File, dirName: String): File {
        val target = File(fromBoundDir(boundDir), dirName)
        if (target.isDirectory && !Files.isSymbolicLink(target.toPath())) {
            // 真源已建立后不在每次访问时全量扫删：使用者合法的内部链接
            // （如 skills 内相对链接）不应被反复删除；越界链接只在迁移时扫。
            return target
        }
        return migrateDir(boundDir, dirName)
    }

    /** 镜像类单文件的真源定位，口径同 [privateDir]。 */
    fun privateFile(boundDir: File, fileName: String): File {
        val target = File(fromBoundDir(boundDir), fileName)
        if (target.isFile && !Files.isSymbolicLink(target.toPath())) return target
        return migrateFile(boundDir, fileName)
    }

    /**
     * 删除 [root] 下指向 root 之外的符号链接（不跟随），返回删除个数。
     * 收窄口径：指向 root 内部的相对/绝对链接保留（合法的技能/工具链接），
     * 只有越界链接（可能指向宿主其它私有文件）才删；无法解析目标的链接也删。
     * 只在迁移合并时调用，不在每次访问真源时全量扫删。
     */
    fun sweepSymlinks(root: File): Int {
        if (Files.isSymbolicLink(root.toPath())) {
            return if (root.delete()) 1 else 0
        }
        if (!root.isDirectory) return 0
        val rootPath = runCatching { root.canonicalFile.toPath() }.getOrNull() ?: return 0
        var removed = 0
        fun sweep(dir: File) {
            dir.listFiles()?.forEach { child ->
                when {
                    Files.isSymbolicLink(child.toPath()) -> {
                        // canonical 解析中间链接组件：链式链接指向界外也删，
                        // 词法 normalize 会被中间一跳链接骗过。
                        val target = runCatching {
                            child.canonicalFile.toPath()
                        }.getOrNull()
                        if (target == null || !target.startsWith(rootPath)) {
                            if (child.delete()) removed++
                        }
                    }
                    child.isDirectory -> sweep(child)
                }
            }
        }
        sweep(root)
        return removed
    }

    /**
     * 启动容器前把私有真源单向镜像到绑定目录（prompts/skills/agents/
     * bin/lib/helper 等），使容器内 `/root/.hulicode/...` 路径照常可执行，
     * 同时清除容器对副本的篡改与私自新增。首次调用先完成旧绑定目录
     * 数据的迁入（容器此前合法写入的技能等不丢失），此后绑定侧新增
     * 一律视为不可信副本残留并删除。
     */
    @Synchronized
    fun syncBoundCopies(boundDir: File) {
        runCatching {
            boundDir.mkdirs()
            for (name in PRIVATE_SUBDIRS) {
                val source = privateDir(boundDir, name)
                // 迁移后新植入真源的越界链接在每次容器启动同步时扫删
                // （指向真源内部的合法链接保留）。
                sweepSymlinks(source)
                mirrorDir(source, File(boundDir, name))
            }
            for (name in PRIVATE_FILES) {
                val source = privateFile(boundDir, name)
                mirrorFile(source, File(boundDir, name))
            }
        }.onFailure {
            FileLogger.w(TAG, "同步绑定目录镜像副本失败: ${it.message}")
        }
    }

    /** 把 [source] 镜像为 [dest]：内容不同才覆写，[dest] 多余项删除，链接一律不跟随。 */
    private fun mirrorDir(source: File, dest: File) {
        if (Files.isSymbolicLink(dest.toPath())) dest.delete()
        if (!source.isDirectory) {
            if (dest.exists()) deleteRecursivelyNoFollow(dest)
            return
        }
        if (dest.exists() && !dest.isDirectory) dest.delete()
        dest.mkdirs()
        val sourceNames = source.listFiles().orEmpty()
            .filterNot { Files.isSymbolicLink(it.toPath()) }
            .associateBy { it.name }
        dest.listFiles()?.forEach { child ->
            if (child.name !in sourceNames) deleteRecursivelyNoFollow(child)
        }
        sourceNames.values.forEach { child ->
            val target = File(dest, child.name)
            if (child.isDirectory) {
                mirrorDir(child, target)
            } else if (child.isFile) {
                mirrorFile(child, target)
            }
        }
    }

    private fun mirrorFile(source: File, dest: File) {
        if (!source.isFile || Files.isSymbolicLink(source.toPath())) {
            if (dest.exists() || Files.isSymbolicLink(dest.toPath())) {
                deleteRecursivelyNoFollow(dest)
            }
            return
        }
        if (Files.isSymbolicLink(dest.toPath()) || (dest.exists() && !dest.isFile)) {
            deleteRecursivelyNoFollow(dest)
        }
        // 大 bin/lib 每启动全量 hash + 整文件读入内存开销大：大小+mtime
        // 一致直接视为相同（镜像后把 dest mtime 对齐 source），否则才 hash；
        // 复制走流式临时文件，不整文件进内存。
        val same = dest.isFile && dest.length() == source.length() &&
            (dest.lastModified() == source.lastModified() || sha256(dest) == sha256(source))
        if (!same) {
            dest.parentFile?.mkdirs()
            copyStreamingAtomically(source, dest)
        }
        if (dest.lastModified() != source.lastModified()) {
            runCatching { dest.setLastModified(source.lastModified()) }
        }
        if (source.canExecute() && !dest.canExecute()) dest.setExecutable(true, false)
    }

    private fun copyStreamingAtomically(source: File, dest: File) {
        val parent = dest.absoluteFile.parentFile ?: error("目标文件缺少父目录: $dest")
        parent.mkdirs()
        val tmp = File.createTempFile(".hulicode-mirror-", ".tmp", parent)
        try {
            source.inputStream().use { input ->
                tmp.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
            }
            try {
                Files.move(
                    tmp.toPath(), dest.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING
                )
            } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
                if (Files.isSymbolicLink(dest.toPath()) || dest.exists()) dest.delete()
                if (!tmp.renameTo(dest)) error("无法镜像文件: ${dest.name}")
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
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
