package com.hulicode.feature.execution.domain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.nio.file.FileSystemLoopException
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArraySet
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 在「容器内路径」与「宿主真实路径」之间互转，让 AI 只看到 / 只使用容器路径。
 *
 * 背景：容器是 PRoot 以当前 profile 的 rootfs 目录为根（`-r rootfs`）跑起来的，
 * 当前工作区目录又被 bind 成容器内的 [CONTAINER_ROOT]（`~/workspace`，展开为 `$HOME/workspace`）。因此「容器内路径」到「宿主真实文件」有两条确定映射：
 * - `~/workspace[/…]` → 宿主工作区目录（写它即写宿主，且容器内可见——bind mount）；
 * - 其它容器绝对路径 `/etc/…`、`/root/…` → 当前 profile rootfs 目录下对应文件（与终端在容器里看到的完全是同一批文件）。
 *
 * 这样文件类工具（read/write/edit）无需进 PRoot 即可读写整个容器文件系统，与 `execute_command` 看到的一致。
 *
 * **profile 感知**：rootfs 目录随当前选中 profile 变化（内置 Alpine 用 filesDir/rootfs，自定义用 filesDir/rootfs_<id>）。
 * [currentProfile] 缓存自 [ContainerSettings]，避免同步读 DataStore；启动首帧为内置 Alpine，等同改动前。
 *
 * 用本映射器统一：
 * - 工具入参（AI 给的路径）经 [toHostFile] 落到宿主真实文件；
 * - 工具回显/返回的路径经 [toContainerPath] 还原成容器视角（`~/workspace/…` 或 `/etc/…`），对 AI 只暴露容器路径。
 */
@Singleton
class WorkspacePathMapper @Inject constructor(
    private val activeWorkspace: ActiveWorkspacePathSource,
    private val containerInstaller: ContainerInstaller,
    private val containerSettingsRepository: ContainerSettings,
    private val pathHomeResolver: PathHomeResolver
) {
    companion object {
        /** AI 看到的工作区根路径。用 `~` 形式让提示词/工具描述更自然，内部用 [resolvedContainerRoot] 展开后匹配。 */
        const val CONTAINER_ROOT = "~/workspace"
        /** AI 配置目录在容器内的路径，绑定到宿主 [ContainerInstaller.hulicodeDir]（独立于 rootfs）。 */
        const val HULICODE_ROOT = "/root/.hulicode"

        /**
         * 文件树「+」添加的本机文件夹在路径空间中的虚拟根。
         *
         * 宿主 `/storage/emulated/0/Download` 对应虚拟路径
         * `/mnt/.hulicode-local-fs/storage/emulated/0/Download`。用容器内不存在的专用前缀，
         * 避免与容器自身的 `/storage/...` 混淆；虚拟路径唯一对应宿主路径，
         * 因此读写不依赖注册表（注册表只用于反向还原显示路径）。
         */
        const val LOCAL_FS_ROOT = "/mnt/.hulicode-local-fs"

        /** 宿主目录 → 虚拟容器路径。 */
        fun toLocalFolderContainerPath(hostPath: String): String =
            LOCAL_FS_ROOT + normalizeLocalFolderHostPath(hostPath)

        /** 去尾斜杠的宿主绝对路径；根目录归一为 `/`。 */
        fun normalizeLocalFolderHostPath(hostPath: String): String =
            File(hostPath).absolutePath.replace('\\', '/').trimEnd('/').ifEmpty { "/" }

        /** [path] 是否落在本机文件夹的虚拟前缀下。 */
        fun isLocalFolderContainerPath(path: String): Boolean =
            path == LOCAL_FS_ROOT || path.startsWith("$LOCAL_FS_ROOT/")

        /** 虚拟路径 → 宿主绝对路径；不是虚拟路径（或虚拟根本身）时返回 null。 */
        fun localFolderHostPath(path: String): String? {
            if (!path.startsWith("$LOCAL_FS_ROOT/")) return null
            return path.removePrefix(LOCAL_FS_ROOT).takeIf { it.length > 1 && it.startsWith("/") }
        }

        /** 已注册为文件树根的本机目录（宿主绝对路径），仅供 [toContainerPath] 反向还原虚拟路径。 */
        private val localFolderRoots = CopyOnWriteArraySet<String>()

        /** 注册一个本机文件夹根；只影响宿主路径 → 显示路径的反向映射。 */
        fun registerLocalFolder(hostPath: String) {
            localFolderRoots += normalizeLocalFolderHostPath(hostPath)
        }

        fun unregisterLocalFolder(hostPath: String) {
            localFolderRoots -= normalizeLocalFolderHostPath(hostPath)
        }

        /** 宿主 [abs] 落在已注册的本机文件夹根下时还原为虚拟路径；未注册时返回 null。 */
        internal fun localFolderContainerPathFor(abs: String): String? {
            val normalized = abs.trimEnd('/').ifEmpty { "/" }
            val matched = localFolderRoots
                .filter { normalized == it || normalized.startsWith("$it/") }
                .maxByOrNull { it.length } ?: return null
            return LOCAL_FS_ROOT + normalized
        }

        /** 虚拟路径映射到宿主绝对路径时，目标必须落在已注册（用户通过文件树添加）的本机文件夹内。 */
        private fun isRegisteredLocalHostPath(hostPath: String): Boolean {
            val normalized = hostPath.trimEnd('/').ifEmpty { "/" }
            return localFolderRoots.any { normalized == it || normalized.startsWith("$it/") }
        }
    }

    /**
     * 当前选中的 profile（缓存，避免同步读 DataStore）。启动首帧为内置 Alpine，等同改动前。
     * profile 切换后由 flow collector 更新；切换瞬间与引擎缓存可能短暂不一致，但 ensureInstalled 与文件工具
     * 调用之间有自然顺序，实际不影响。
     */
    @Volatile
    private var currentProfile: ContainerProfile = ContainerProfile.BUILTIN_ALPINE

    init {
        CoroutineScope(Dispatchers.IO).launch {
            containerSettingsRepository.activeProfileFlow.collect { profile ->
                currentProfile = profile
            }
        }
    }

    /** 当前工作区在宿主上的根目录。 */
    private fun hostRoot(): File = File(activeWorkspace.currentPath())

    /** [CONTAINER_ROOT] 展开后的绝对路径（`$HOME/workspace`），供路径匹配使用。home 未就绪时回退 `/root`。 */
    private fun resolvedContainerRoot(): String =
        pathHomeResolver.home().trimEnd('/') + "/workspace"

    /** 容器 rootfs 在宿主上的根目录（容器内 `/` 即此目录，随当前 profile 变化）。 */
    private fun rootfsRoot(): File = containerInstaller.rootfsDirFor(currentProfile)

    /** AI 配置目录在宿主上的根（容器内 `/root/.hulicode` 即此目录，独立于 rootfs）。 */
    private fun hulicodeRoot(): File = containerInstaller.hulicodeDir

    /**
     * `~/.hulicode` 下已迁出绑定的条目（prompts/skills/agents/bin/lib/
     * helper/skills.json 等）：文件工具按容器路径访问时落到宿主私有真源，
     * 而非容器可写的绑定镜像副本；容器 shell 里改副本不会被宿主采信。
     * 首次访问先完成旧绑定数据的迁入。
     */
    private fun hulicodeEntryFile(relative: String): File {
        val first = relative.substringBefore('/')
        if (!com.hulicode.core.security.HostPrivateDir.isPrivateEntry(first)) {
            return checkedFile(hulicodeRoot(), relative)
        }
        val bound = hulicodeRoot()
        val privateRoot = com.hulicode.core.security.HostPrivateDir.fromBoundDir(bound)
        // 真源尚不存在时先迁入旧绑定数据，避免文件工具先建空真源挡住迁移。
        if (!File(privateRoot, first).exists()) {
            if (first in com.hulicode.core.security.HostPrivateDir.PRIVATE_SUBDIRS) {
                com.hulicode.core.security.HostPrivateDir.migrateDir(bound, first)
            } else {
                com.hulicode.core.security.HostPrivateDir.migrateFile(bound, first)
            }
        }
        // 禁止 `..` 段：否则 ~/.hulicode/skills/../mcp.json 会落到私有
        // 根下的其它真源文件（mcp.json/permissions/memory），越出条目范围。
        if (relative.split('/').any { it == ".." }) {
            throw IllegalArgumentException("路径越出挂载根：$relative")
        }
        return checkedFile(privateRoot, relative)
    }

    /**
     * 把 AI 提供的路径解析为宿主真实文件。兼容以下写法：
     * - 容器绝对路径 `~/workspace[/…]`（或展开后的 `$HOME/workspace[/…]`）→ 映射到宿主工作区；
     * - 容器绝对路径 `/root/.hulicode[/…]` → 映射到宿主 AI 配置目录（skill / mcp.json，独立于 rootfs）；
     * - 其它容器绝对路径 `/etc/…`、`/root/…` → 映射到 rootfs 内对应文件（容器系统文件）；
     * - 相对路径 `src/Main.kt` → 挂到宿主工作区根下；
     *
     * `/root/.hulicode` 必须先于通用 `/`→rootfs 规则匹配，否则会落到 rootfs 内的临时副本（升级即丢）。
     */
    fun toHostFile(path: String): File = toHostFile(path, hostRoot())

    /**
     * 使用显式工作区根解析路径，供固定工作区快照的调用方（如后台 watcher）避免重读
     * [ActiveWorkspacePathSource.currentPath]；调用方需保证 [workspacePath] 非空。
     */
    fun toHostFile(path: String, workspacePath: String): File =
        toHostFile(path, File(workspacePath))

    private fun toHostFile(path: String, root: File): File {
        val wsRoot = resolvedContainerRoot()
        val p = pathHomeResolver.expandHome(path.trim())
        localFolderHostPath(p)?.takeIf { isRegisteredLocalHostPath(it) }?.let { return File(it) }
        val file = when {
            p == wsRoot || p == "$wsRoot/" || p == CONTAINER_ROOT || p == "$CONTAINER_ROOT/" -> root
            p.startsWith("$wsRoot/") -> checkedFile(root, p.removePrefix("$wsRoot/"))
            p == HULICODE_ROOT || p == "$HULICODE_ROOT/" -> hulicodeRoot()
            p.startsWith("$HULICODE_ROOT/") -> hulicodeEntryFile(p.removePrefix("$HULICODE_ROOT/"))
            else -> mountedHostFile(p)
                ?: if (p.startsWith("/")) checkedFile(rootfsRoot(), p.removePrefix("/")) else checkedFile(root, p)
        }
        return file
    }

    /**
     * 在 [base] 内构造路径：`..` 一旦越过 base 即抛异常。
     * 不做规范化放行，否则 `~/workspace/a/../../etc` 这类路径会映射到工作区之外，
     * 调用方（如文件监视）随之越界读写。
     */
    private fun checkedFile(base: File, relative: String): File {
        val stack = ArrayList<String>()
        for (part in relative.split('/').filter { it.isNotEmpty() && it != "." }) {
            if (part == "..") {
                if (stack.isEmpty()) throw IllegalArgumentException("路径越出挂载根：$relative")
                stack.removeAt(stack.size - 1)
            } else {
                stack.add(part)
            }
        }
        return File(base, stack.joinToString("/"))
    }

    fun resolveFile(path: String, followFinalLink: Boolean = true): File {
        val expanded = pathHomeResolver.expandHome(path.trim())
        val absolute = if (expanded.startsWith("/")) expanded else "${resolvedContainerRoot()}/$expanded"
        val pending = ArrayDeque(absolute.split('/').filter { it.isNotEmpty() })
        var current = "/"
        var links = 0
        while (pending.isNotEmpty()) {
            val part = pending.removeFirst()
            when (part) {
                "." -> continue
                ".." -> {
                    current = current.substringBeforeLast('/', "").ifEmpty { "/" }
                    continue
                }
            }
            val candidate = current.trimEnd('/') + "/" + part
            val file = toHostFile(candidate)
            if ((followFinalLink || pending.isNotEmpty()) && Files.isSymbolicLink(file.toPath())) {
                if (++links > 40) throw FileSystemLoopException(path)
                val target = Files.readSymbolicLink(file.toPath()).toString()
                if (target.startsWith("/")) current = "/"
                // 先解析链接目标，再处理后续路径，避免提前归一化 .. 改变链接语义。
                target.split('/').filter { it.isNotEmpty() }.asReversed().forEach(pending::addFirst)
            } else {
                current = candidate
            }
        }
        return toHostFile(current)
    }

    fun resolveHostFile(file: File, followFinalLink: Boolean = true): File {
        val path = toContainerPath(file.absolutePath)
        if (path == file.absolutePath) return file
        return resolveFile(path, followFinalLink)
    }

    /**
     * 把宿主路径还原为容器路径：
     * - 位于工作区内 → `~/workspace/…`；
     * - 位于 AI 配置目录内 → `/root/.hulicode/…`；
     * - 位于 rootfs 内 → 去掉 rootfs 前缀的容器绝对路径（如 `/etc/apk/repositories`）；
     * - 其余原样返回（极少出现）。
     *
     * 工作区在 `filesDir/projects`、AI 配置在 `filesDir/hulicode`、rootfs 在 `filesDir/rootfs`，三者互不重叠，
     * 判断顺序无歧义。
     */
    fun toContainerPath(hostPath: String): String {
        val rootPath = hostRoot().absolutePath.replace('\\', '/')
        val hulicodePath = hulicodeRoot().absolutePath.replace('\\', '/')
        val privatePath = com.hulicode.core.security.HostPrivateDir
            .fromBoundDir(hulicodeRoot()).absolutePath.replace('\\', '/')
        val rootfsPath = rootfsRoot().absolutePath.replace('\\', '/')
        val abs = File(hostPath).absolutePath.replace('\\', '/')
        val raw = hostPath.trim().replace('\\', '/')
        val resolvedWs = resolvedContainerRoot().replace('\\', '/')
        return when {
            abs == rootPath -> CONTAINER_ROOT
            abs.startsWith("$rootPath/") -> CONTAINER_ROOT + "/" + abs.removePrefix("$rootPath/")
            // 展开后的 $HOME/workspace 形式也还原为 ~/workspace（bind mount 路径可能以绝对形式出现）
            raw == resolvedWs || abs == resolvedWs -> CONTAINER_ROOT
            raw.startsWith("$resolvedWs/") -> CONTAINER_ROOT + "/" + raw.removePrefix("$resolvedWs/")
            abs.startsWith("$resolvedWs/") -> CONTAINER_ROOT + "/" + abs.removePrefix("$resolvedWs/")
            abs == hulicodePath -> HULICODE_ROOT
            abs.startsWith("$hulicodePath/") -> HULICODE_ROOT + "/" + abs.removePrefix("$hulicodePath/")
            // 私有真源里的迁出条目还原为同一容器路径（不暴露宿主私有目录布局）。
            abs.startsWith("$privatePath/") &&
                com.hulicode.core.security.HostPrivateDir.isPrivateEntry(
                    abs.removePrefix("$privatePath/").substringBefore('/')
                ) -> HULICODE_ROOT + "/" + abs.removePrefix("$privatePath/")
            abs == rootfsPath -> "/"
            abs.startsWith("$rootfsPath/") -> "/" + abs.removePrefix("$rootfsPath/")
            else -> WorkspacePathMapper.localFolderContainerPathFor(abs) ?: mountedContainerPath(abs) ?: hostPath
        }
    }

    /**
     * 当前 profile 的额外挂载（[ContainerProfile.extraBindings]，格式 `本地源:容器目标`）解析为
     * (宿主源, 展开并去尾斜杠的容器目标)，按容器目标长度降序（最长前缀优先，避免嵌套挂载歧义）。
     * 文件工具不进 PRoot，若不在此映射，挂载路径会被兜底落到 rootfs 内部，
     * 与容器内 shell（proot `-b` bind mount）看到的不一致。
     */
    private fun extraMounts(): List<Pair<String, String>> =
        // 与引擎同一净化：不安全绑定（指向 App 私有目录等）不得经文件工具映射读到宿主私有文件。
        ContainerProfileSafety.sanitizeBindings(
            currentProfile.extraBindings,
            privateRoots = listOfNotNull(containerInstaller.hulicodeDir.parentFile?.absolutePath),
            canonicalize = { path -> runCatching { File(path).canonicalPath }.getOrDefault(path) }
        ).mapNotNull { binding ->
            val idx = binding.indexOf(':')
            val src = (if (idx >= 0) binding.substring(0, idx) else binding).trim()
            val dstRaw = if (idx >= 0) binding.substring(idx + 1) else binding
            val dst = pathHomeResolver.expandHome(dstRaw.trim()).trimEnd('/')
            if (src.isEmpty() || dst.isEmpty()) null else src to dst
        }.sortedByDescending { it.second.length }

    /** [p]（已展开的容器路径）落在某额外挂载目标下时，映射到宿主源真实文件；否则 null。 */
    private fun mountedHostFile(p: String): File? {
        for ((src, dst) in extraMounts()) {
            when {
                p == dst || p == "$dst/" -> return File(src)
                p.startsWith("$dst/") -> return File(src, p.removePrefix("$dst/"))
            }
        }
        return null
    }

    /** 宿主 [abs] 落在某额外挂载源下时，还原为容器目标路径；否则 null。 */
    private fun mountedContainerPath(abs: String): String? {
        for ((src, dst) in extraMounts()) {
            val srcAbs = File(src).absolutePath
            when {
                abs == srcAbs -> return dst
                abs.startsWith("$srcAbs/") -> return "$dst/" + abs.removePrefix("$srcAbs/")
            }
        }
        return null
    }
}
