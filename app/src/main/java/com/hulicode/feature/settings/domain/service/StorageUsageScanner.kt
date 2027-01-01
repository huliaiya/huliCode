package com.hulicode.feature.settings.domain.service

import android.content.Context
import com.hulicode.R
import com.hulicode.core.util.AILogger
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.runCatchingNonFatal
import com.hulicode.core.util.JankLogger
import com.hulicode.core.util.compareVersions as compareCoreVersions
import com.hulicode.core.util.parseVersionTag
import com.hulicode.feature.agent.domain.repository.MessageRepository
import com.hulicode.feature.agent.domain.tool.ToolOutputStore
import com.hulicode.feature.agent.domain.tool.file.VisionSessionStore
import com.hulicode.feature.execution.domain.ContainerInstaller
import com.hulicode.feature.execution.domain.ContainerProfile
import com.hulicode.feature.execution.domain.ContainerSettings
import com.hulicode.feature.settings.domain.model.CleanupKind
import com.hulicode.feature.settings.domain.model.DeviceSpace
import com.hulicode.feature.settings.domain.model.StorageCategory
import com.hulicode.feature.settings.domain.model.StorageDetail
import com.hulicode.feature.settings.domain.model.StorageDetailKey
import com.hulicode.feature.settings.domain.model.StorageEntry
import com.hulicode.feature.settings.domain.model.formatStorageSize
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 统计 App 各部分磁盘占用，并清理可安全重建的临时数据。
 *
 * 分类之间互斥（见 [StorageCategory]），加总即总占用。**外部目录工作区不计入**：它物理上在设备共享
 * 存储里，可能是用户挑的任意大目录，扫进来既不属于 App 占用也会拖垮统计。
 */
@Singleton
class StorageUsageScanner @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val containerInstaller: ContainerInstaller,
    private val containerSettingsRepository: ContainerSettings,
    private val toolOutputStore: ToolOutputStore,
    private val visionSessionStore: VisionSessionStore,
    private val messageRepository: MessageRepository
) {

    /**
     * 逐分类发射统计结果：数据库、缓存这类秒出的先算，rootfs 与工作区最后，界面可以边算边填。
     *
     * 收集方取消（如离开页面）后，正在进行的目录遍历会在下一个文件处中止，不会白跑完整棵树。
     */
    fun scan(): Flow<StorageEntry> = flow {
        val job = currentCoroutineContext()[Job]
        val cancelled: () -> Boolean = { job?.isActive == false }

        emit(chatEntry())
        emit(cacheEntry(cancelled))
        emit(updatePackagesEntry())
        emit(logsEntry())
        emit(apkEntry())
        emit(checkpointsEntry(cancelled))
        emit(imagesEntry())
        emit(otherDataEntry(cancelled))
        emit(aiConfigEntry(cancelled))
        emit(workspacesEntry(cancelled))
        emit(containerEntry(cancelled))
    }.flowOn(Dispatchers.IO)

    /** App 私有目录所在存储卷的容量。 */
    fun deviceSpace(): DeviceSpace = runCatching {
        DeviceSpace(
            totalBytes = context.filesDir.totalSpace,
            availableBytes = context.filesDir.usableSpace
        )
    }.getOrDefault(DeviceSpace(0, 0))

    /** 执行一项清理，返回释放的字节数。 */
    suspend fun clean(kind: CleanupKind): Long = withContext(Dispatchers.IO) {
        when (kind) {
            // 更新安装包单列分类，清理缓存时不连带删它（由 UpdatePackages 项单独控制）。
            CleanupKind.Caches -> clearDirContentsExcept(context.cacheDir, UPDATE_DIR) +
                clearDirContents(context.codeCacheDir)
            CleanupKind.UpdatePackages -> deleteUpdatePackages(updatePackageDir())
            CleanupKind.Logs -> FileLogger.clearLogs() + AILogger.clearLogs() + JankLogger.clearLogs()
            CleanupKind.ToolOutput -> clearDirContents(toolOutputStore.outputDir)
            CleanupKind.VisionSessions -> clearDirContents(visionSessionStore.sessionDir)
        }
    }

    /** 单个删除更新安装包：只接受更新目录内的 APK 文件名，防路径穿越误删其他文件。 */
    suspend fun deleteUpdatePackage(fileName: String): Long = withContext(Dispatchers.IO) {
        deleteUpdatePackageIn(updatePackageDir(), fileName)
    }

    /** 更新装好后自动清理旧包：版本不高于当前版本的更新 APK 删除。返回释放字节数。 */
    suspend fun cleanInstalledUpdatePackages(currentVersion: String): Long = withContext(Dispatchers.IO) {
        cleanInstalledUpdatePackagesIn(updatePackageDir(), currentVersion)
    }

    // 已下载但尚未成功安装的更新包清单，供检查更新时复用，避免重复下载。
    // 只列文件不做有效性判定，包名、签名与版本自检由调用方完成。
    suspend fun downloadedUpdatePackages(): List<File> = withContext(Dispatchers.IO) {
        listUpdatePackages(updatePackageDir())
    }

    private fun updatePackageDir(): File = File(context.cacheDir, UPDATE_DIR)

    // ── 各分类 ──────────────────────────────────────────────────────────────

    /** 聊天记录：应用数据目录下的整个 databases 目录（本项目只有一个 Room 库，WAL 的 -wal/-shm 也在其中）。 */
    private suspend fun chatEntry(): StorageEntry {
        val dbDir = context.filesDir.parentFile?.let { File(it, DATABASES_DIR) }
        val bytes = dbDir?.let { dirSize(it) } ?: 0L
        val details = runCatching { messageRepository.sessionStorageUsage(TOP_SESSIONS) }
            .getOrDefault(emptyList())
            .filter { it.bytes > 0 }
            .map { usage ->
                StorageDetail(
                    label = usage.title?.takeIf { it.isNotBlank() }
                        ?: context.getString(R.string.storage_untitled_session),
                    bytes = usage.bytes,
                    note = context.getString(R.string.storage_chat_messages, usage.messageCount)
                )
            }
        return StorageEntry(StorageCategory.Chat, bytes, details)
    }

    /**
     * 容器：`filesDir/rootfs`（内置）与 `filesDir/rootfs_<profileId>`（自定义本地镜像）。
     *
     * 直接按目录扫而不是按 profile 列表扫，profile 删了但目录还在的残留也能露出来；profile 列表只用来取显示名。
     * 远程 SSH 的 profile 没有本地 rootfs，天然不会出现在这里。
     */
    private suspend fun containerEntry(cancelled: () -> Boolean): StorageEntry {
        val nameById = runCatchingNonFatal { containerSettingsRepository.customProfilesFlow.first() }
            .getOrDefault(emptyList())
            .associate { it.id to it.name }
        val dirs = context.filesDir.listFiles { f: File ->
            f.isDirectory && (f.name == ROOTFS_DIR || f.name.startsWith("${ROOTFS_DIR}_")) && f.name != IMAGES_DIR
        }?.sortedBy { it.name } ?: emptyList()

        val details = mutableListOf<StorageDetail>()
        var total = 0L
        var largest: Pair<File, Long>? = null
        dirs.forEach { dir ->
            val id = if (dir.name == ROOTFS_DIR) ContainerProfile.BUILTIN_ID else dir.name.removePrefix("${ROOTFS_DIR}_")
            val size = dirSize(dir, cancelled)
            total += size
            val label = nameById[id]
                ?: if (id == ContainerProfile.BUILTIN_ID) ContainerProfile.BUILTIN_ALPINE.name else dir.name
            details += StorageDetail(label = label, bytes = size, note = dir.name)
            if (size > (largest?.second ?: 0L)) largest = dir to size
        }

        // 占用最大的那个容器再下钻一层：容器里吃掉几个 G 的通常是 /usr 与 /root 下的构建缓存，
        // 只看总量看不出来。
        largest?.let { (dir, _) ->
            dir.listFiles { f: File -> f.isDirectory }
                ?.map { it.name to dirSize(it, cancelled) }
                ?.filter { it.second > 0 }
                ?.sortedByDescending { it.second }
                ?.take(TOP_SUBDIRS)
                ?.forEach { (name, size) ->
                    details += StorageDetail(label = "/$name", bytes = size, indent = true)
                }
        }
        return StorageEntry(StorageCategory.Container, total, details)
    }

    /** 容器镜像包：已下载或导入的 rootfs 压缩包，逐个文件列出。 */
    private fun imagesEntry(): StorageEntry {
        val dir = File(context.filesDir, IMAGES_DIR)
        val files = dir.listFiles { f: File -> f.isFile }?.sortedByDescending { it.length() } ?: emptyList()
        return StorageEntry(
            category = StorageCategory.ContainerImages,
            bytes = files.sumOf { it.length() },
            details = files.map { StorageDetail(label = it.name, bytes = it.length()) }
        )
    }

    /** 工作区：App 内置的 `filesDir/projects`，按项目列出，并标出其中的聊天附件。 */
    private fun workspacesEntry(cancelled: () -> Boolean): StorageEntry {
        val root = File(context.filesDir, PROJECTS_DIR)
        val projects = root.listFiles { f: File -> f.isDirectory }?.sortedBy { it.name } ?: emptyList()
        val details = projects.map { project ->
            val attachments = dirSize(File(project, ATTACHMENTS_RELATIVE), cancelled)
            StorageDetail(
                label = project.name,
                bytes = dirSize(project, cancelled),
                note = attachments.takeIf { it > 0 }?.let {
                    context.getString(R.string.storage_workspace_attachments, formatStorageSize(it))
                }
            )
        }
        val looseFiles = root.listFiles { f: File -> f.isFile }?.sumOf { it.length() } ?: 0L
        return StorageEntry(StorageCategory.Workspaces, details.sumOf { it.bytes } + looseFiles, details)
    }

    /** AI 配置与产物：`filesDir/hulicode`，按子目录拆开（工具输出与识图会话可清理）。 */
    private fun aiConfigEntry(cancelled: () -> Boolean): StorageEntry {
        val root = containerInstaller.hulicodeDir
        val cleanableKeys = mapOf(
            toolOutputStore.outputDir.name to StorageDetailKey.TOOL_OUTPUT,
            visionSessionStore.sessionDir.name to StorageDetailKey.VISION_SESSIONS
        )
        val details = root.listFiles { f: File -> f.isDirectory }
            ?.map {
                StorageDetail(
                    label = it.name,
                    bytes = dirSize(it, cancelled),
                    key = cleanableKeys[it.name]
                )
            }
            ?.filter { it.bytes > 0 }
            ?.sortedByDescending { it.bytes }
            ?: emptyList()
        return StorageEntry(StorageCategory.AiConfig, dirSize(root, cancelled), details)
    }

    private fun checkpointsEntry(cancelled: () -> Boolean): StorageEntry =
        StorageEntry(StorageCategory.Checkpoints, dirSize(File(context.filesDir, CHECKPOINTS_DIR), cancelled))

    /**
     * 日志：直接问两个 logger 要文件清单，而不是猜目录——它们优先写外部私有目录，
     * 外部不可用时回退到内部，路径由 logger 自己决定。
     */
    private fun logsEntry(): StorageEntry {
        val appLogs = runCatching { FileLogger.listLogFiles().sumOf { it.length() } }.getOrDefault(0L)
        val aiLogs = runCatching { AILogger.listLogFiles().sumOf { it.length() } }.getOrDefault(0L)
        val jankLogs = runCatching { JankLogger.listLogFiles().sumOf { it.length() } }.getOrDefault(0L)
        val details = buildList {
            if (appLogs > 0) add(StorageDetail(context.getString(R.string.storage_logs_app), appLogs))
            if (aiLogs > 0) add(StorageDetail(context.getString(R.string.storage_logs_ai), aiLogs))
            if (jankLogs > 0) add(StorageDetail(context.getString(R.string.log_source_jank), jankLogs))
        }
        return StorageEntry(StorageCategory.Logs, appLogs + aiLogs + jankLogs, details)
    }

    private fun cacheEntry(cancelled: () -> Boolean): StorageEntry {
        // 更新安装包在 cacheDir/update，单列分类，这里扣除避免重复计数。
        val cacheBytes = dirSize(context.cacheDir, cancelled) - dirSize(updatePackageDir(), cancelled)
        return StorageEntry(
            category = StorageCategory.Caches,
            bytes = cacheBytes.coerceAtLeast(0L) + dirSize(context.codeCacheDir, cancelled)
        )
    }

    /** 更新安装包：应用内下载落 cacheDir/update 的 APK，逐个列版本/大小/时间。 */
    private fun updatePackagesEntry(): StorageEntry {
        val files = listUpdatePackages(updatePackageDir())
        val dateFormat = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
        return StorageEntry(
            category = StorageCategory.UpdatePackages,
            bytes = files.sumOf { it.length() },
            details = files.map { file ->
                StorageDetail(
                    label = file.name,
                    bytes = file.length(),
                    note = context.getString(
                        R.string.storage_update_package_note,
                        parseUpdatePackageVersion(file.name)
                            ?: context.getString(R.string.storage_update_package_unknown_version),
                        dateFormat.format(java.util.Date(file.lastModified()))
                    ),
                    key = StorageDetailKey.UPDATE_PACKAGE_PREFIX + file.name
                )
            }
        )
    }

    /** 其他数据：filesDir 里未被上述分类覆盖的部分（DataStore、背景图、字体、SSH 私钥等）加 shared_prefs。 */
    private fun otherDataEntry(cancelled: () -> Boolean): StorageEntry {
        val rest = context.filesDir.listFiles()?.filterNot { file ->
            file.name in CLASSIFIED_DIRS || file.name == ROOTFS_DIR || file.name.startsWith("${ROOTFS_DIR}_")
        }?.sumOf { dirSize(it, cancelled) } ?: 0L
        val prefs = context.filesDir.parentFile?.let { dirSize(File(it, PREFS_DIR), cancelled) } ?: 0L
        return StorageEntry(StorageCategory.OtherData, rest + prefs)
    }

    /** 应用安装包本体（base APK 与各 split）。 */
    private fun apkEntry(): StorageEntry {
        val info = context.applicationInfo
        val paths = (listOf(info.sourceDir) + (info.splitSourceDirs?.toList() ?: emptyList()))
            .filterNotNull()
            .distinct()
        return StorageEntry(StorageCategory.Apk, paths.sumOf { runCatching { File(it).length() }.getOrDefault(0L) })
    }

    // ── 工具 ────────────────────────────────────────────────────────────────

    /** 删除目录下所有内容但保留目录本身，返回释放字节数。 */
    private fun clearDirContents(dir: File): Long {
        if (!dir.isDirectory) return 0L
        var freed = 0L
        dir.listFiles()?.forEach { child ->
            val size = dirSize(child)
            if (runCatching { child.deleteRecursively() }.getOrDefault(false)) freed += size
        }
        return freed
    }

    private fun clearDirContentsExcept(dir: File, keepName: String): Long {
        if (!dir.isDirectory) return 0L
        var freed = 0L
        dir.listFiles()?.filter { it.name != keepName }?.forEach { child ->
            val size = dirSize(child)
            if (runCatching { child.deleteRecursively() }.getOrDefault(false)) freed += size
        }
        return freed
    }

    companion object {
        /** 更新包下载目录名（cacheDir 下），与 ApkDownloader 一致。 */
        const val UPDATE_DIR = "update"

        private const val TAG = "StorageUsageScanner"

        private const val ROOTFS_DIR = "rootfs"
        private const val IMAGES_DIR = "rootfs_images"
        private const val PROJECTS_DIR = "projects"
        private const val CHECKPOINTS_DIR = "checkpoints"
        private const val DATABASES_DIR = "databases"
        private const val HULICODE_DIR = "hulicode"
        private const val PREFS_DIR = "shared_prefs"
        private const val ATTACHMENTS_RELATIVE = ".hulicode/attachments"

        /** 已被其它分类覆盖的 filesDir 子项，不再计入「其他数据」。 */
        private val CLASSIFIED_DIRS = setOf(
            PROJECTS_DIR, HULICODE_DIR, IMAGES_DIR, CHECKPOINTS_DIR, "logs", "ai-logs"
        )

        private const val TOP_SESSIONS = 5
        private const val TOP_SUBDIRS = 5


        /** 更新目录内的 APK 清单（只认 .apk 文件，不跟随符号链接），按修改时间倒序。 */
        internal fun listUpdatePackages(dir: File): List<File> =
            dir.listFiles { f: File ->
                f.isFile && f.name.endsWith(".apk", ignoreCase = true) &&
                    !runCatching { Files.isSymbolicLink(f.toPath()) }.getOrDefault(true)
            }?.sortedByDescending { it.lastModified() } ?: emptyList()

        /** 从更新包文件名解析版本：hulicode-v1.22.2-rc.103.apk / hulicode-v1.22.2-rc.103-arm64.apk。 */
        internal fun parseUpdatePackageVersion(fileName: String): String? {
            // 先剥架构后缀：否则正式版 -x86_64 会被正则截成预发布段 -x86，误判为旧包
            val base = fileName.removeSuffix(".apk").removeSuffix(".APK")
                .removeSuffix("-arm64").removeSuffix("-x86_64").removeSuffix("-universal")
            val match = Regex("""v?\d+\.\d+\.\d+(?:-[0-9A-Za-z.]+)?""").find(base) ?: return null
            return match.value
        }

        /** 版本比较：统一走 core 的 SemVer 比较（rc 小于同号正式版），不再自维护一份。 */
        internal fun compareVersions(a: String, b: String): Int = compareCoreVersions(a, b)

        /** 删除更新目录内全部 APK，返回释放字节数。只删该目录内的 .apk。 */
        internal fun deleteUpdatePackages(dir: File): Long {
            var freed = 0L
            listUpdatePackages(dir).forEach { file ->
                val size = file.length()
                if (runCatching { file.delete() }.getOrDefault(false)) freed += size
            }
            return freed
        }

        /** 单个删除：文件名必须无路径分隔且解析后父目录正是更新目录。 */
        internal fun deleteUpdatePackageIn(dir: File, fileName: String): Long {
            if (fileName.isBlank() || fileName.contains('/') || fileName.contains('\\')) return 0L
            val target = File(dir, fileName)
            val canonicalDir = runCatching { dir.canonicalFile }.getOrNull() ?: return 0L
            val canonicalTarget = runCatching { target.canonicalFile }.getOrNull() ?: return 0L
            if (canonicalTarget.parentFile != canonicalDir) return 0L
            if (!canonicalTarget.name.endsWith(".apk", ignoreCase = true)) return 0L
            val size = canonicalTarget.length()
            return if (runCatching { canonicalTarget.delete() }.getOrDefault(false)) size else 0L
        }

        // 可复用更新包候选：文件名版本不低于 minVersion 的包，按版本从高到低排，
        // 同版本按修改时间倒序。文件名解析不出版本、或 minVersion 本身不是版本号时不给候选，
        // 宁可重新下载也不猜。返回文件与文件名里解析出的版本（带 v 前缀原样保留）。
        internal fun reusableUpdateCandidates(
            files: List<File>,
            minVersion: String
        ): List<Pair<File, String>> {
            if (parseVersionTag(minVersion) == null) return emptyList()
            return files.mapNotNull { file ->
                val version = parseUpdatePackageVersion(file.name) ?: return@mapNotNull null
                if (parseVersionTag(version) == null) return@mapNotNull null
                if (compareVersions(version, minVersion) < 0) return@mapNotNull null
                file to version
            }.sortedWith { a, b ->
                // 版本按 SemVer 比（rc.110 高于 rc.99），不能按字符串排
                val byVersion = compareVersions(b.second, a.second)
                if (byVersion != 0) byVersion
                else b.first.lastModified().compareTo(a.first.lastModified())
            }
        }

        /** 装好后清理：版本不高于当前版本的更新包视为已装/旧包，删除。 */
        internal fun cleanInstalledUpdatePackagesIn(dir: File, currentVersion: String): Long {
            var freed = 0L
            listUpdatePackages(dir).forEach { file ->
                val version = parseUpdatePackageVersion(file.name) ?: return@forEach
                if (compareVersions(version, currentVersion) <= 0) {
                    val size = file.length()
                    if (runCatching { file.delete() }.getOrDefault(false)) freed += size
                }
            }
            return freed
        }

        /**
         * 目录占用求和。
         *
         * 走 [Files.walkFileTree]（默认不跟随符号链接）：rootfs 与 node_modules 里到处是 symlink，
         * 跟随会重复计数甚至陷入环。单个条目读失败一律跳过，不让整次统计失败。
         */
        internal fun dirSize(target: File, cancelled: () -> Boolean = { false }): Long {
            if (!target.exists()) return 0L
            val path = target.toPath()
            if (runCatching { Files.isSymbolicLink(path) }.getOrDefault(false)) return 0L
            if (target.isFile) return target.length()
            var total = 0L
            runCatching {
                Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isRegularFile) total += attrs.size()
                        return if (cancelled()) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                        FileVisitResult.CONTINUE

                    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult =
                        if (cancelled()) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
                })
            }.onFailure { FileLogger.w(TAG, "统计目录占用失败: ${target.absolutePath}", it) }
            return total
        }
    }
}
