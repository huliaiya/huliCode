package com.hulicode.feature.plugin.domain

import com.hulicode.core.theme.PreparedThemePack
import com.hulicode.core.theme.ThemePackSlot
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.plugin.data.PluginPackageReader
import com.hulicode.feature.plugin.data.PluginRecord
import com.hulicode.feature.plugin.data.PluginRegistryStore
import com.hulicode.feature.plugin.data.SOURCE_PACKAGE
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class LoadedRegistry(
    val records: List<PluginRecord>,
    val failed: Boolean
)

internal suspend fun PluginManager.setPluginEnabled(
    id: String,
    enabled: Boolean,
    capabilities: Set<PluginCapability>? = null
): Boolean = mutateRecords { current ->
    val target = current.firstOrNull { it.id == id } ?: return@mutateRecords null
    if (!enabled) {
        if (!target.record.enabled) return@mutateRecords current
        val updated = target.copy(record = target.record.copy(enabled = false))
        return@mutateRecords current.map { if (it.id == id) updated else it }.also { next ->
            saveRecords(next.map { it.record }, id.takeIf { target.record.hasThemes })
        }
    }
    // 启用前复核内容指纹：启动后、启用前被篡改的文件不得带着授权运行；
    // 状态异常或无指纹的旧记录同样拒绝启用（重装后恢复）。
    if (target.status != PluginStatus.OK || !verifyContentFingerprint(target)) {
        return@mutateRecords null
    }
    // 启用确认：只授真实声明的能力。显式清单（capabilities 非空参数）以清单为准，
    // 高危未勾选即关；未传清单时保留同包已有授权（停用再启用不丢详情里开的高危开关），
    // 无已有授权时高危默认关。
    val declared = declaredCapabilities(target.content).toSet()
    val granted = (capabilities
        ?: (declared.filterNot { it.highRisk }.toSet() + target.grantedCapabilities()))
        .filter { it in declared }
    val record = target.record.copy(
        enabled = true,
        grantedCapabilities = granted.map { it.key }.sorted(),
        capabilityArchiveSha256 = target.record.archiveSha256,
        capabilityInstallRevision = target.record.installRevision
    )
    if (record == target.record) return@mutateRecords current
    val updated = target.copy(record = record)
    current.map { if (it.id == id) updated else it }.also { next ->
        saveRecords(next.map { it.record }, id.takeIf { target.record.hasThemes })
    }
}

/** 单独开关一项能力；未声明的能力拒绝写入，授权始终绑定当前包摘要与代际。 */
internal suspend fun PluginManager.setPluginCapabilityGranted(
    id: String,
    capability: PluginCapability,
    granted: Boolean
): Boolean = mutateRecords { current ->
    val target = current.firstOrNull { it.id == id } ?: return@mutateRecords null
    if (capability !in declaredCapabilities(target.content)) return@mutateRecords null
    val next = target.grantedCapabilities().toMutableSet()
    if (granted) next += capability else next -= capability
    val record = target.record.copy(
        grantedCapabilities = next.map { it.key }.sorted(),
        capabilityArchiveSha256 = target.record.archiveSha256,
        capabilityInstallRevision = target.record.installRevision
    )
    if (record == target.record) return@mutateRecords current
    current.map { if (it.id == id) target.copy(record = record) else it }.also { list ->
        saveRecords(list.map { it.record }, id.takeIf { target.record.hasThemes })
    }
}

internal suspend fun PluginManager.applyPluginTheme(theme: PluginTheme, slots: Set<ThemePackSlot>): Boolean =
    withContext(Dispatchers.IO) {
        mutex.withLock {
            val repository = themePackRepository ?: return@withLock false
            val revision = theme.installRevision ?: return@withLock false
            if (slots.isEmpty()) return@withLock false
            ensureLoaded()
            val plugin = _plugins.value.firstOrNull {
                it.id == theme.pluginId && it.isActive && it.record.sourceKind == SOURCE_PACKAGE &&
                    it.record.installRevision == revision
            } ?: return@withLock false
            if (theme !in plugin.content.themes) return@withLock false
            val pack = repository.loadPrepared(theme.pluginId, revision, theme.localId) ?: return@withLock false
            if (!slots.all(pack.spec::supplies)) return@withLock false
            try {
                repository.apply(pack, slots)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                FileLogger.w(PluginManager.TAG, "应用主题包失败: ${theme.key}", e)
                false
            }
        }
    }

internal suspend fun PluginManager.saveRecords(
    records: List<PluginRecord>,
    themePluginId: String?,
    available: Map<String, PreparedThemePack> = emptyMap()
) {
    if (themePluginId == null) {
        store.save(records)
        return
    }
    val repository = themePackRepository ?: throw IOException("主题包存储不可用")
    // registry 提交后必须继续发布插件视图，取消不能把已提交的操作变成回滚。
    withContext(NonCancellable) {
        repository.commitPluginChange(themePluginId, available) { store.save(records) }
    }
}

/** 串行执行一次变更；[block] 返回新的插件列表，返回 null 表示目标不存在。IO 失败返回 false。 */
internal suspend fun PluginManager.mutateRecords(block: suspend (List<InstalledPlugin>) -> List<InstalledPlugin>?): Boolean =
    withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoaded()
            try {
                val next = block(_plugins.value) ?: return@withLock false
                if (next != _plugins.value) publish(next)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                FileLogger.e(PluginManager.TAG, "更新插件记录失败", e)
                false
            }
        }
    }

/** 将旧版安装目录内的依赖迁移到独立缓存；迁移失败时保留旧目录，等待下次启动重试。 */
internal fun PluginManager.migrateLegacyDependencies() {
    val current = _plugins.value
    val updated = current.map { plugin ->
        val runtime = plugin.content.runtime ?: return@map plugin
        val output = dependencyStore.dependencyOutput(runtime.installDir)
        if (!output.exists() || java.nio.file.Files.isSymbolicLink(output.toPath())) return@map plugin
        val fingerprint = runCatching { dependencyStore.fingerprint(runtime) }.getOrNull()
            ?: return@map plugin
        val ready = runCatching {
            if (!dependencyStore.isReady(plugin.id, fingerprint)) {
                dependencyStore.capture(runtime, fingerprint)
            }
            dependencyStore.link(runtime.installDir, fingerprint, plugin.id)
            dependencyStore.isReady(plugin.id, fingerprint)
        }.getOrDefault(false)
        if (!ready) plugin else plugin.copy(
            record = plugin.record.copy(
                dependenciesReady = true,
                dependenciesHash = runtime.dependencies?.let { PluginPackageReader.sha256Hex(it.file.readBytes()) },
                dependencyFingerprint = fingerprint
            ),
            content = loadInstalled(plugin.record.copy(
                dependenciesReady = true,
                dependenciesHash = runtime.dependencies?.let { PluginPackageReader.sha256Hex(it.file.readBytes()) },
                dependencyFingerprint = fingerprint
            )).content
        )
    }
    if (updated != current) {
        runCatching { store.save(updated.map { it.record }) }
            .onSuccess { publish(updated) }
            .onFailure { FileLogger.w(PluginManager.TAG, "迁移插件依赖记录失败", it) }
    }
}

/**
 * 旧版本把插件放在 `filesDir/plugins`，安装记录也在包目录内。迁移后包进容器，记录留宿主私有。
 * 迁移失败时保留旧目录，下次启动重试；这里不删除尚未确认搬走的数据。
 */
internal fun PluginManager.migrateLegacyRoot() {
    val legacy = legacyRootDir ?: return
    // renameTo 要求目标父目录存在，插件可能先于容器初始化被访问。
    rootDir.parentFile?.mkdirs()
    if (!rootDir.exists() && legacy.isDirectory) {
        if (!legacy.renameTo(rootDir)) {
            FileLogger.w(PluginManager.TAG, "插件目录迁移失败，继续使用旧目录: ${legacy.absolutePath}")
            return
        }
    }
    val insideRegistry = File(rootDir, "registry.json")
    val source = when {
        insideRegistry.isFile -> insideRegistry
        File(legacy, "registry.json").isFile -> File(legacy, "registry.json")
        else -> null
    }
    if (!registryFile.exists() && source != null) {
        registryFile.parentFile?.mkdirs()
        if (!source.renameTo(registryFile)) {
            // 目标目录不可写或跨挂载点时 rename 会失败；先保证记录还能读到，再等下次清理。
            runCatching { source.copyTo(registryFile, overwrite = true) }
                .onFailure { FileLogger.w(PluginManager.TAG, "插件安装记录迁移失败: ${source.absolutePath}", it) }
        }
    }
    // 迁移后包目录不该再留一份记录，否则容器内进程可以改写它。
    if (registryFile.exists() && insideRegistry.isFile) insideRegistry.delete()
    if (legacy.isDirectory && legacy.listFiles().isNullOrEmpty()) legacy.delete()
}

/**
 * 记录尚未搬到宿主私有目录时（迁移未完成），退回到包目录里的副本读取，
 * 避免把已安装插件当成孤儿清掉。
 */
internal fun PluginManager.loadRecords(): LoadedRegistry {
    if (registryFile.isFile) {
        val records = store.load()
        val failed = store.loadFailed || hasCorruptRegistryBackup() || hasLegacyCorruptBackup()
        return LoadedRegistry(records, failed)
    }
    val inside = File(rootDir, "registry.json")
    if (!inside.isFile) {
        return LoadedRegistry(emptyList(), failed = hasCorruptRegistryBackup() || hasLegacyCorruptBackup())
    }
    val legacyStore = PluginRegistryStore(inside)
    return LoadedRegistry(
        legacyStore.load(),
        legacyStore.loadFailed || hasCorruptRegistryBackup() || hasLegacyCorruptBackup()
    )
}

/** 上一次读取失败会留下备份；此时 registry 文件已不存在，但安装目录不能当孤儿清理。 */
private fun PluginManager.hasCorruptRegistryBackup(): Boolean =
    registryFile.parentFile?.listFiles().orEmpty().any {
        it.name.startsWith("${registryFile.name}.corrupt-")
    }

private fun PluginManager.hasLegacyCorruptBackup(): Boolean {
    val backupPrefix = "registry.json.corrupt-"
    return rootDir.listFiles().orEmpty().any { it.name.startsWith(backupPrefix) }
}

/**
 * 安装/升级在“旧目录已移走、新目录尚未就位或 registry 尚未落盘”之间崩溃时，
 * 按 registry 仍指向的版本恢复，避免下一次 sweep 把备份当孤儿删掉。
 */
internal fun PluginManager.recoverInterruptedInstall(records: List<PluginRecord>): Boolean = cleanup {
    val transaction = store.loadInstallTransaction()
    if (transaction != null) {
        val target = File(installedDir, transaction.id)
        val backup = File(installedDir, "${transaction.id}${PluginManager.REPLACED_SUFFIX}")
        val committed = records.any {
            it.id == transaction.id && it.installRevision == transaction.revision
        }
        when {
            committed -> deleteTree(backup)
            transaction.hadPrevious && entryExists(backup) -> {
                deleteTree(target)
                moveDirectory(backup, target)
            }
            !transaction.hadPrevious -> deleteTree(target)
            !entryExists(target) -> throw IOException("安装事务的旧目录已丢失: ${transaction.id}")
        }
        store.clearInstallTransaction()
    }
    // 兼容尚未写事务记录的旧安装：清单相同时优先保留 registry 对应的备份。
    records.forEach { record ->
        val target = File(installedDir, record.id)
        val backup = File(installedDir, "${record.id}${PluginManager.REPLACED_SUFFIX}")
        if (!Files.isDirectory(backup.toPath(), NOFOLLOW_LINKS)) return@forEach
        when {
            !entryExists(target) -> moveDirectory(backup, target)
            manifestMatches(backup, record) -> {
                deleteTree(target)
                moveDirectory(backup, target)
            }
            manifestMatches(target, record) -> deleteTree(backup)
            else -> throw IOException("无法确定中断安装的旧目录: ${record.id}")
        }
    }
}

private fun PluginManager.manifestMatches(dir: File, record: PluginRecord): Boolean {
    val manifestFile = File(dir, PluginPackageReader.MANIFEST_FILE)
    if (!manifestFile.isFile || manifestFile.length() > PluginManifestParser.MAX_MANIFEST_BYTES) {
        return false
    }
    val bytes = runCatching { manifestFile.readBytes() }.getOrNull() ?: return false
    if (PluginPackageReader.sha256Hex(bytes) != record.manifestSha256) return false
    val parsed = PluginManifestParser.parse(String(bytes, Charsets.UTF_8), hostApi)
    val manifest = (parsed as? ManifestParseResult.Success)?.manifest ?: return false
    return manifest.id == record.id && manifest.version.toString() == record.version
}

/** 没有安装记录的目录不具备任何授权，直接清掉（多半是安装中途崩溃留下的）。 */
internal fun PluginManager.sweepOrphans(records: List<PluginRecord>) {
    val knownIds = records.mapTo(HashSet()) { it.id }
    cleanup {
        if (Files.isSymbolicLink(installedDir.toPath())) {
            deleteTree(installedDir)
        } else if (entryExists(installedDir)) {
            Files.newDirectoryStream(installedDir.toPath()).use { entries ->
                entries.filter { it.fileName.toString() !in knownIds }.forEach { deleteTree(it.toFile()) }
            }
        }
    }
    themePackRepository?.pruneStalePrepared(records.mapNotNull { record ->
        record.installRevision?.takeIf { record.hasThemes }?.let { record.id to it }
    }.toMap())
}

internal fun PluginManager.entryExists(file: File): Boolean = try {
    Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    true
} catch (_: NoSuchFileException) {
    false
} catch (e: Throwable) {
    // 存在性不明时不能当不存在（会误判事务/备份），转 IO 错误走回滚与失败路径。
    FileLogger.e(PluginManager.TAG, "检查插件目录存在性失败: ${file.name}", e)
    throw IOException("无法检查插件目录: ${file.name}", e)
}

internal fun PluginManager.checkCleanupParents(file: File) {
    val path = file.toPath().toAbsolutePath().normalize()
    val installedRoot = rootDir.toPath().toAbsolutePath().normalize()
    val stagingRoot = stagingDir.toPath().toAbsolutePath().normalize()
    val root = when {
        path.startsWith(installedRoot) -> installedRoot
        path.startsWith(stagingRoot) -> stagingRoot
        else -> throw IOException("清理路径不在插件目录内")
    }
    var parent = path.parent
    while (parent != null && parent.startsWith(root)) {
        if (Files.isSymbolicLink(parent)) throw IOException("清理路径的父目录是符号链接: $parent")
        parent = parent.parent
    }
}

internal fun PluginManager.deleteTree(file: File) {
    checkCleanupParents(file)
    if (!entryExists(file)) return
    // walkFileTree 默认不跟随链接，目录链接（包括悬空链接）只作为文件删除。
    Files.walkFileTree(file.toPath(), object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            Files.deleteIfExists(file)
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
            if (exc != null) throw exc
            Files.deleteIfExists(dir)
            return FileVisitResult.CONTINUE
        }
    })
}

internal inline fun PluginManager.cleanup(block: () -> Unit): Boolean = try {
    block()
    true
} catch (e: Throwable) {
    FileLogger.w(PluginManager.TAG, "插件存储操作失败", e)
    false
}

internal fun PluginManager.moveDirectory(from: File, to: File) {
    checkCleanupParents(from)
    checkCleanupParents(to)
    if (!from.renameTo(to)) throw IOException("无法移动 ${from.name} 到 ${to.name}")
}
