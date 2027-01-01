package com.hulicode.feature.plugin.domain

import com.hulicode.core.theme.PreparedThemePack
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.plugin.data.ExtractedPackage
import com.hulicode.feature.plugin.data.PackageReadResult
import com.hulicode.feature.plugin.data.PluginInstallTransaction
import com.hulicode.feature.plugin.data.PluginPackageReader
import com.hulicode.feature.plugin.data.PluginRecord
import com.hulicode.feature.plugin.data.SOURCE_DEVELOPMENT
import com.hulicode.feature.plugin.data.SOURCE_PACKAGE
import com.hulicode.feature.plugin.runtime.PluginDependencyResult
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class PluginRollbackException(val installed: String, val candidate: String) : Exception()

internal class StagedPackage(
    val pkg: ExtractedPackage,
    val manifest: PluginManifest,
    val content: PluginContent
)

internal suspend fun PluginManager.preparePluginDependencies(id: String): PluginDependencyResult = withContext(Dispatchers.IO) {
    ensureLoaded()
    val plugin = mutex.withLock { _plugins.value.firstOrNull { it.id == id } }
        ?: return@withContext PluginDependencyResult.Failed("插件不存在")
    // 准备依赖会在容器内执行包管理器安装：必须已启用且运行时能力已获授，
    // 未确认能力的停用插件不得借此先跑供应链代码。
    if (!plugin.hasCapability(PluginCapability.RUNTIME)) {
        return@withContext PluginDependencyResult.Failed(
            "插件未启用或运行时能力未获授，不能准备依赖",
            code = "CAPABILITY_NOT_GRANTED"
        )
    }
    val runtime = plugin.content.runtime
        ?: return@withContext PluginDependencyResult.Failed("插件没有运行时，无需依赖")
    val preparer = dependencyPreparer
        ?: return@withContext PluginDependencyResult.Failed("依赖准备不可用")
    val fingerprint = dependencyStore.fingerprint(runtime)
    val result = preparer.prepare(runtime)
    val dependencyContentFingerprint = if (result is PluginDependencyResult.Ready) {
        runCatching {
            dependencyStore.contentFingerprint(dependencyStore.dependencyOutput(runtime.installDir))
        }.getOrNull()
    } else null
    val cacheSaved = if (result is PluginDependencyResult.Ready) {
        runCatching {
            val output = dependencyStore.dependencyOutput(runtime.installDir)
            if (!dependencyStore.isReady(id, fingerprint) && output.exists()) {
                dependencyStore.capture(runtime, fingerprint)
            }
            if (dependencyStore.isReady(id, fingerprint)) {
                dependencyStore.link(runtime.installDir, fingerprint, id)
            }
            dependencyStore.isReady(id, fingerprint)
        }.getOrDefault(false)
    } else false
    val prepared = result
    val saved = mutateRecords { current ->
        val installed = current.firstOrNull { it.id == id } ?: return@mutateRecords null
        if (!sameInstallation(installed.record, plugin.record)) return@mutateRecords null
        current.map { installed ->
            if (installed.id != id) installed else {
                val record = when (prepared) {
                    is PluginDependencyResult.Ready -> installed.record.copy(
                        dependenciesReady = true,
                        dependenciesHash = prepared.hash,
                        dependencyFingerprint = fingerprint.takeIf { cacheSaved },
                        dependencyContentFingerprint = dependencyContentFingerprint
                    )
                    else -> installed.record.copy(
                        dependenciesReady = false,
                        dependenciesHash = null,
                        dependencyFingerprint = null,
                        dependencyContentFingerprint = null
                    )
                }
                installed.copy(record = record)
            }
        }.also { next -> store.save(next.map { it.record }) }
    }
    if (saved) prepared else PluginDependencyResult.Failed(
        "Plugin changed or dependency state could not be saved",
        code = "STATE_NOT_SAVED"
    )
}

private fun PluginManager.preserveExistingDependencies(
    existing: InstalledPlugin?,
    pending: StagedPackage
): String? {
    val oldRuntime = existing?.content?.runtime ?: return null
    val newRuntime = pending.content.runtime ?: return null
    val newFingerprint = runCatching { dependencyStore.fingerprint(newRuntime) }.getOrNull() ?: return null
    val recorded = existing.record.dependencyFingerprint
    if (recorded == newFingerprint && dependencyStore.isReady(existing.id, recorded)) return recorded
    val oldOutput = dependencyStore.dependencyOutput(oldRuntime.installDir)
    if (!oldOutput.exists() || java.nio.file.Files.isSymbolicLink(oldOutput.toPath())) return null
    val oldFingerprint = runCatching { dependencyStore.fingerprint(oldRuntime) }.getOrNull() ?: return null
    if (oldFingerprint != newFingerprint) return null
    return runCatching {
        if (!dependencyStore.isReady(existing.id, oldFingerprint)) {
            dependencyStore.capture(oldRuntime, oldFingerprint)
        }
        oldFingerprint.takeIf { dependencyStore.isReady(existing.id, it) }
    }.getOrNull()
}

private fun PluginManager.sameInstallation(current: PluginRecord, prepared: PluginRecord): Boolean =
    if (prepared.installRevision != null) current.installRevision == prepared.installRevision
    else current.installRevision == null && current.installedAt == prepared.installedAt &&
        current.archiveSha256 == prepared.archiveSha256 && current.manifestSha256 == prepared.manifestSha256

/** 读取并校验 [input] 中的插件包，通过后暂存等待 [install]。同一时刻只保留一个待确认的暂存包。 */
internal suspend fun PluginManager.stagePreview(input: InputStream, development: Boolean): PluginPreviewResult = withContext(Dispatchers.IO) {
    try {
        mutex.withLock {
            ensureLoaded()
            discardAll()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        FileLogger.w(PluginManager.TAG, "清理插件暂存包失败", e)
        return@withContext PluginPreviewResult.Failed(listOf(PluginError(PluginErrorCode.STORAGE_FAILED)))
    }
    val token = UUID.randomUUID().toString()
    val dir = File(stagingDir, token)
    when (val read = reader.read(input, dir)) {
        is PackageReadResult.Failed -> PluginPreviewResult.Failed(listOf(read.error))
        is PackageReadResult.Ok -> previewExtracted(token, read.pkg, development)
    }
}

private fun PluginManager.previewExtracted(token: String, pkg: ExtractedPackage, development: Boolean): PluginPreviewResult {
    val manifest = when (val parsed = PluginManifestParser.parse(pkg.manifestText, hostApi)) {
        is ManifestParseResult.Failure -> return rejected(pkg, parsed.errors)
        is ManifestParseResult.Success -> parsed.manifest
    }
    if (development && manifest.themes.isNotEmpty()) {
        return rejected(pkg, listOf(PluginError(PluginErrorCode.THEME_DEV_UNSUPPORTED)))
    }
    val content = when (val loadedContent = PluginContentLoader.load(pkg.dir, manifest)) {
        is ContentLoadResult.Failed -> return rejected(pkg, loadedContent.errors)
        is ContentLoadResult.Ok -> loadedContent.content
    }
    staged[token] = StagedPackage(pkg, manifest, content)
    val existingPlugin = _plugins.value.firstOrNull { it.id == manifest.id }
    val existing = existingPlugin?.record
    return PluginPreviewResult.Ready(
        PluginPreview(
            token = token,
            manifest = manifest,
            content = content,
            installedVersion = existing?.version,
            installedSourceId = existing?.sourceId,
            installedRepository = existing?.repository,
            installedOfficial = existing?.official,
            installedSourceIdentity = existing?.let {
                it.dataSourceIdentity ?: it.sourceIdentity(existingPlugin.manifest?.repository)
            },
            archiveSha256 = pkg.archiveSha256
        )
    )
}

private fun PluginManager.rejected(pkg: ExtractedPackage, errors: List<PluginError>): PluginPreviewResult {
    val cleaned = cleanup { deleteTree(pkg.dir) }
    return PluginPreviewResult.Failed(
        if (cleaned) errors else errors + PluginError(PluginErrorCode.STORAGE_FAILED)
    )
}

/** 放弃一个待确认的暂存包。 */
internal suspend fun PluginManager.discardStaged(token: String): Boolean = withContext(Dispatchers.IO) {
    mutex.withLock {
        val pending = staged[token] ?: return@withLock false
        if (!cleanup { deleteTree(pending.pkg.dir) }) return@withLock false
        staged.remove(token)
        true
    }
}

private fun PluginManager.discardAll() {
    staged.entries.forEach { (token, pending) ->
        deleteTree(pending.pkg.dir)
        staged.remove(token)
    }
}

/**
 * 安装暂存包。插件清单里的贡献随启用生效，安装不再逐项授权。
 * 新装与同 ID 替换一律默认停用：换包不继承旧包的启用状态，使用者确认新包后
 * 再手动启用；调用方同时撤销旧包的全部授权（见 PluginGrantsState.revokeAll）。
 * 来源记录为本次安装的来源。
 */
internal suspend fun PluginManager.commitStagedInstall(
    token: String,
    origin: PluginInstallOrigin
): PluginInstallResult =
    withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureLoaded()
            val pending = staged[token]
                ?: return@withLock PluginInstallResult.Failed(PluginError(PluginErrorCode.PREVIEW_EXPIRED))
            val manifest = pending.manifest
            try {
                commitInstall(token, pending, origin)
                PluginInstallResult.Installed(manifest.id)
            } catch (e: PluginRollbackException) {
                PluginInstallResult.Failed(
                    PluginError(PluginErrorCode.VERSION_ROLLBACK, "${e.installed} -> ${e.candidate}")
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                FileLogger.e(PluginManager.TAG, "安装插件失败: ${manifest.id}", e)
                PluginInstallResult.Failed(PluginError(PluginErrorCode.STORAGE_FAILED, e.javaClass.simpleName))
            }
        }
    }

private suspend fun PluginManager.commitInstall(token: String, pending: StagedPackage, origin: PluginInstallOrigin) {
    val manifest = pending.manifest
    if (!recoverInterruptedInstall(_plugins.value.map { it.record })) {
        throw IOException("上次安装事务尚未恢复")
    }
    installedDir.mkdirs()
    val target = File(installedDir, manifest.id)
    val backup = File(installedDir, "${manifest.id}${PluginManager.REPLACED_SUFFIX}")
    deleteTree(backup)

    val existing = _plugins.value.firstOrNull { it.id == manifest.id }
    // 索引防回滚：在线来源不得把已安装插件降到更低版本（旧漏洞版重放）。
    // 本地导入保留使用者显式降级路径，仍走预览确认与换包清授权。
    if (existing != null && origin.kind == PluginInstallOrigin.KIND_INDEX) {
        val installedVersion = SemVer.parse(existing.record.version)
        if (installedVersion != null && manifest.version < installedVersion) {
            throw PluginRollbackException(existing.record.version, manifest.version.toString())
        }
    }
    val newSourceIdentity = pluginSourceIdentity(
        origin.kind, origin.sourceId, origin.indexUrl, origin.repository,
        origin.official, manifest.repository, pending.pkg.archiveSha256
    )
    val existingSourceIdentity = existing?.record?.let {
        it.dataSourceIdentity ?: it.sourceIdentity(existing.manifest?.repository)
    }
    val sourceChanged = existing != null && existingSourceIdentity != newSourceIdentity
    if (existing == null) deleteTree(dataDirFor(manifest.id))
    val installRevision = UUID.randomUUID().toString()
    val preservedDependency = preserveExistingDependencies(existing, pending)
    val hasThemes = manifest.themes.isNotEmpty()
    var record = PluginRecord(
        id = manifest.id,
        version = manifest.version.toString(),
        // 同 ID 替换不继承启用：新包未经使用者再次确认前不得运行（含主题包）。
        enabled = false,
        installedAt = clock(),
        origin = origin.kind,
        archiveSha256 = pending.pkg.archiveSha256,
        manifestSha256 = pending.pkg.manifestSha256,
        sourceId = origin.sourceId,
        sourceName = origin.sourceName,
        indexUrl = origin.indexUrl,
        repository = origin.repository,
        official = origin.official,
        dependenciesReady = preservedDependency != null,
        dependenciesHash = preservedDependency,
        dependencyFingerprint = preservedDependency,
        dependencyContentFingerprint = existing?.record?.dependencyContentFingerprint
            .takeIf { preservedDependency != null },
        sourceKind = SOURCE_PACKAGE,
        devDirName = null,
        installRevision = installRevision,
        hasThemes = hasThemes,
        // 换包清授权原子化：新记录落盘即无任何能力授权，旧授权绑旧摘要/代际自动失效。
        grantedCapabilities = emptyList(),
        capabilityArchiveSha256 = null,
        capabilityInstallRevision = null,
        dataSourceIdentity = newSourceIdentity
    )
    val themePluginId = manifest.id.takeIf { record.hasThemes || existing?.record?.hasThemes == true }
    val prepared = if (record.hasThemes) {
        val repository = themePackRepository ?: throw IOException("主题包存储不可用")
        checkCleanupParents(pending.pkg.dir)
        if (!Files.isDirectory(pending.pkg.dir.toPath(), NOFOLLOW_LINKS)) {
            throw IOException("主题包暂存目录无效")
        }
        repository.prepare(manifest.id, installRevision, pending.pkg.dir, pending.content.themes.associate { it.localId to it.spec })
    } else emptyMap()

    var transactionSaved = false
    var movedOld = false
    var movedNew = false
    val others = _plugins.value.filter { it.id != manifest.id }
    val installed: InstalledPlugin
    try {
        val transaction = PluginInstallTransaction(manifest.id, installRevision, entryExists(target))
        store.saveInstallTransaction(transaction)
        transactionSaved = true
        if (transaction.hadPrevious) {
            moveDirectory(target, backup)
            movedOld = true
        }
        moveDirectory(pending.pkg.dir, target)
        movedNew = true
        // 内容指纹在落位后计算并随记录落盘，加载时复核防文件漂移。
        // 包内自带根级 node_modules/.venv（未声明依赖）同样捕获依赖内容
        // 指纹，否则自带依赖是内容指纹盲区。
        val bundledOutput = listOf("node_modules", ".venv")
            .map { File(target, it) }
            .firstOrNull { it.exists() && !Files.isSymbolicLink(it.toPath()) }
        record = record.copy(
            contentFingerprint = directoryFingerprint(target),
            dependencyContentFingerprint = record.dependencyContentFingerprint
                ?: bundledOutput?.let {
                    runCatching { dependencyStore.contentFingerprint(it) }.getOrNull()
                }
        )
        if (preservedDependency != null) {
            dependencyStore.link(target, preservedDependency, manifest.id)
        }
        installed = loadInstalled(record, prepared)
        if (themePluginId != null && installed.status != PluginStatus.OK) {
            throw IOException("无法读取将要安装的插件: ${manifest.id}")
        }
        // 同 ID 换来源：先清旧数据再落新记录；崩溃/回滚时宁可数据已清，
        // 也不让新来源包读到旧来源的数据（secrets 由调用方在安装前先清）。
        if (sourceChanged) deleteTree(dataDirFor(manifest.id))
        saveRecords(others.map { it.record } + record, themePluginId, if (record.enabled) prepared else emptyMap())
    } catch (e: Throwable) {
        // 只在 registry 提交前回滚；恢复失败时保留私有事务与备份供下次重试。
        // Error 与取消也先尝试回滚，再原样抛出由外层转安装失败/取消。
        try {
            if (movedNew) moveDirectory(target, pending.pkg.dir)
            if (movedOld) moveDirectory(backup, target)
            if (transactionSaved) store.clearInstallTransaction()
        } catch (rollback: Throwable) {
            FileLogger.e(PluginManager.TAG, "插件安装回滚失败: ${manifest.id}", rollback)
            e.addSuppressed(rollback)
        }
        if (record.hasThemes) {
            runCatching { themePackRepository?.prunePrepared(manifest.id, existing?.record?.installRevision) }
                .onFailure { FileLogger.w(PluginManager.TAG, "清理插件主题暂存失败: ${manifest.id}", it) }
        }
        throw e
    }
    staged.remove(token)
    publish(others + installed)
    cleanup {
        deleteTree(backup)
        store.clearInstallTransaction()
    }
    if (themePluginId != null) {
        themePackRepository?.prunePrepared(themePluginId, installRevision.takeIf { record.hasThemes })
    }
}

internal suspend fun PluginManager.removeInstalled(id: String): Boolean = withContext(Dispatchers.IO) {
    mutex.withLock {
        ensureLoaded()
        val current = _plugins.value
        val target = current.firstOrNull { it.id == id } ?: return@withLock false
        val next = current.filter { it.id != id }
        if (!cleanup { saveRecords(next.map { it.record }, id.takeIf { target.record.hasThemes }) }) return@withLock false
        publish(next)
        if (target.record.hasThemes) themePackRepository?.prunePrepared(id, null)
        val installedDeleted = cleanup { deleteTree(File(installedDir, id)) }
        val dataDeleted = cleanup { deleteTree(dataDirFor(id)) }
        val dependenciesDeleted = cleanup { dependencyStore.deleteForPlugin(id) }
        installedDeleted && dataDeleted && dependenciesDeleted
    }
}

/** 把已安装的同 ID 插件绑定到开发目录；代码修改后由 [reloadDevelopment] 直接重读该目录。 */
internal suspend fun PluginManager.bindDevDirectory(id: String, dirName: String): Boolean = withContext(Dispatchers.IO) {
    mutex.withLock {
        ensureLoaded()
        val current = _plugins.value.firstOrNull { it.id == id } ?: return@withLock false
        if (current.record.hasThemes) return@withLock false
        val dir = developmentDir(dirName)
        val manifest = readDevelopmentManifest(dir) ?: return@withLock false
        if (manifest.id != id || manifest.themes.isNotEmpty()) return@withLock false
        val updated = current.record.copy(
            version = manifest.version.toString(),
            sourceKind = SOURCE_DEVELOPMENT,
            devDirName = dirName,
            manifestSha256 = PluginPackageReader.sha256Hex(File(dir, PluginPackageReader.MANIFEST_FILE).readBytes()),
            archiveSha256 = directoryFingerprint(dir),
            contentFingerprint = directoryFingerprint(dir),
            installRevision = UUID.randomUUID().toString()
        ).let { bound ->
            // 开发目录是使用者自己的代码：绑定时把已有能力授权重绑到新摘要/代际。
            bound.copy(
                capabilityArchiveSha256 = bound.archiveSha256.takeIf {
                    current.record.capabilityArchiveSha256 != null
                },
                capabilityInstallRevision = bound.installRevision.takeIf {
                    current.record.capabilityArchiveSha256 != null
                }
            )
        }
        val loaded = loadDevelopment(updated, dir)
        if (loaded.status != PluginStatus.OK) return@withLock false
        val effectiveRecord = loaded.record
        store.save(_plugins.value.filter { it.id != id }.map { it.record } + effectiveRecord)
        publish(_plugins.value.filter { it.id != id } + loaded)
        true
    }
}

/** 开发目录保存后直接重读清单与贡献，不重新打包或触碰正式安装目录。 */
internal suspend fun PluginManager.reloadDevDirectory(dirName: String): Boolean = withContext(Dispatchers.IO) {
    mutex.withLock {
        ensureLoaded()
        val dir = developmentDir(dirName)
        val manifest = readDevelopmentManifest(dir) ?: return@withLock false
        if (manifest.themes.isNotEmpty()) return@withLock false
        val current = _plugins.value.firstOrNull {
            it.record.sourceKind == SOURCE_DEVELOPMENT && it.record.devDirName == dirName
        } ?: return@withLock false
        val updated = current.record.copy(
            version = manifest.version.toString(),
            manifestSha256 = PluginPackageReader.sha256Hex(File(dir, PluginPackageReader.MANIFEST_FILE).readBytes()),
            archiveSha256 = directoryFingerprint(dir),
            contentFingerprint = directoryFingerprint(dir),
            dependenciesReady = current.record.dependenciesReady,
            dependenciesHash = current.record.dependenciesHash,
            dependencyFingerprint = current.record.dependencyFingerprint,
            installRevision = UUID.randomUUID().toString()
        ).let { bound ->
            bound.copy(
                capabilityArchiveSha256 = bound.archiveSha256.takeIf {
                    current.record.capabilityArchiveSha256 != null
                },
                capabilityInstallRevision = bound.installRevision.takeIf {
                    current.record.capabilityArchiveSha256 != null
                }
            )
        }
        val loaded = loadDevelopment(updated, dir)
        if (loaded.status != PluginStatus.OK) return@withLock false
        val effectiveRecord = loaded.record
        store.save(_plugins.value.filter { it.id != current.id }.map { it.record } + effectiveRecord)
        publish(_plugins.value.filter { it.id != current.id } + loaded)
        true
    }
}

private fun PluginManager.loadDevelopment(record: PluginRecord, dir: File): InstalledPlugin {
    val manifest = readDevelopmentManifest(dir)
        ?: return InstalledPlugin(record, PluginStatus.MISSING, null, PluginContent())
    if (manifest.themes.isNotEmpty()) {
        return InstalledPlugin(record, PluginStatus.INVALID, manifest, PluginContent(), listOf(PluginError(PluginErrorCode.THEME_DEV_UNSUPPORTED)))
    }
    return when (val content = PluginContentLoader.load(dir, manifest, record.installRevision)) {
        is ContentLoadResult.Failed -> InstalledPlugin(record, PluginStatus.CORRUPTED, manifest, PluginContent(), content.errors)
        is ContentLoadResult.Ok -> InstalledPlugin(
            refreshDependencyState(record, content.content),
            PluginStatus.OK,
            manifest,
            content.content
        )
    }
}

private fun PluginManager.developmentDir(dirName: String): File {
    val root = devDir.canonicalFile
    val dir = File(root, dirName).canonicalFile
    if (!dir.toPath().startsWith(root.toPath())) throw IOException("开发目录越界")
    return dir
}

private fun PluginManager.readDevelopmentManifest(dir: File): PluginManifest? {
    val file = File(dir, PluginPackageReader.MANIFEST_FILE)
    if (!file.isFile || file.length() > PluginManifestParser.MAX_MANIFEST_BYTES) return null
    return (PluginManifestParser.parse(file.readText(), hostApi) as? ManifestParseResult.Success)?.manifest
}

private fun PluginManager.directoryFingerprint(dir: File): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    dir.walkTopDown()
        // 只排除根级依赖输出（node_modules/.venv，由依赖内容指纹单独复核）；
        // .cache/.git/嵌套 node_modules 等一律纳入，运行时入口藏进排除
        // 目录篡改必须报警。
        .filter {
            val firstPart = it.relativeTo(dir).invariantSeparatorsPath.split('/').firstOrNull()
            it.isFile && firstPart !in setOf("node_modules", ".venv")
        }
        .sortedBy { it.relativeTo(dir).invariantSeparatorsPath }
        .forEach { file ->
            digest.update(file.relativeTo(dir).invariantSeparatorsPath.toByteArray(Charsets.UTF_8))
            digest.update(file.readBytes())
        }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun PluginManager.loadInstalled(
    record: PluginRecord,
    prepared: Map<String, PreparedThemePack>? = null
): InstalledPlugin {
    fun broken(status: PluginStatus, errors: List<PluginError> = emptyList()) =
        InstalledPlugin(record, status, manifest = null, content = PluginContent(), errors = errors)

    val dir = if (record.sourceKind == SOURCE_DEVELOPMENT && record.devDirName != null) {
        runCatching { developmentDir(record.devDirName) }.getOrNull() ?: File(devDir, "__invalid__")
    } else File(installedDir, record.id)
    val manifestFile = File(dir, PluginPackageReader.MANIFEST_FILE)
    if (!manifestFile.isFile) return broken(PluginStatus.MISSING)
    if (manifestFile.length() > PluginManifestParser.MAX_MANIFEST_BYTES) return broken(PluginStatus.CORRUPTED)

    val bytes = manifestFile.readBytes()
    if (PluginPackageReader.sha256Hex(bytes) != record.manifestSha256) return broken(PluginStatus.CORRUPTED)
    // 文件漂移校验：manifest 之外的运行时/页面/技能文件被改动同样判损坏，
    // 不能让已授权能力跑在被篡改的代码上。开发目录由 reload 显式更新指纹。
    if (record.sourceKind == SOURCE_PACKAGE && record.contentFingerprint != null &&
        runCatching { directoryFingerprint(dir) }.getOrNull() != record.contentFingerprint
    ) {
        return broken(PluginStatus.CORRUPTED)
    }

    val manifest = when (val parsed = PluginManifestParser.parse(String(bytes, Charsets.UTF_8), hostApi)) {
        is ManifestParseResult.Failure -> return broken(PluginStatus.INVALID, parsed.errors)
        is ManifestParseResult.Success -> parsed.manifest
    }
    if (manifest.id != record.id || manifest.version.toString() != record.version) {
        return broken(PluginStatus.CORRUPTED)
    }
    if (manifest.themes.isNotEmpty() && record.sourceKind != SOURCE_PACKAGE) {
        return broken(PluginStatus.INVALID, listOf(PluginError(PluginErrorCode.THEME_DEV_UNSUPPORTED)))
    }
    val content = PluginContentLoader.load(dir, manifest, record.installRevision) { ref ->
        val preparedSpec = if (prepared != null) prepared[ref.id]?.spec
        else record.installRevision?.let { revision ->
            themePackRepository?.loadPrepared(record.id, revision, ref.id)?.spec
        }
        // prepared 数据缺失（旧版升级/被清理）时回退已装目录宽松读取，
        // 对比度只警告不拒绝，存量主题不静默消失；硬校验失败仍判损坏。
        preparedSpec ?: runCatching {
            com.hulicode.core.theme.ThemePackAssetReader.read(dir, ref.file, strictContrast = false)
        }.getOrNull()
    }
    return when (content) {
        is ContentLoadResult.Failed -> InstalledPlugin(record, PluginStatus.CORRUPTED, manifest, PluginContent(), content.errors)
        is ContentLoadResult.Ok -> InstalledPlugin(
            refreshDependencyState(record, content.content),
            PluginStatus.OK,
            manifest,
            content.content
        )
    }
}

/** 依赖文件被改动后，准备状态失效；这里只修正视图，不写盘。 */
internal fun PluginManager.refreshDependencyState(record: PluginRecord, content: PluginContent): PluginRecord {
    val runtime = content.runtime ?: return record.copy(dependenciesReady = true)
    val dependency = runtime.dependencies ?: return record.copy(dependenciesReady = true)
    val hash = runCatching {
        PluginPackageReader.sha256Hex(dependency.file.readBytes())
    }.getOrNull() ?: return record.copy(dependenciesReady = false)
    val fingerprint = runCatching { dependencyStore.fingerprint(runtime) }.getOrNull()
    val ready = fingerprint != null && dependencyStore.isReady(record.id, fingerprint)
    val legacyReady = record.dependenciesReady && record.dependencyFingerprint == null && record.dependenciesHash == hash
    return if (ready || legacyReady) {
        record.copy(dependenciesReady = true, dependencyFingerprint = fingerprint.takeIf { ready })
    } else {
        record.copy(dependenciesReady = false)
    }
}


// 启用与进程启动前的内容复核：旧记录无指纹一律不通过（重装后生成），
// 不把当前可能已被篡改的内容当可信基线。开发目录是使用者自己的代码，跳过。
internal fun PluginManager.verifyContentFingerprint(plugin: InstalledPlugin): Boolean {
    if (plugin.record.sourceKind != SOURCE_PACKAGE) return true
    val expected = plugin.record.contentFingerprint ?: return false
    val dir = File(installedDir, plugin.id)
    if (runCatching { directoryFingerprint(dir) }.getOrNull() != expected) return false
    // 依赖输出若是符号链接，目标必须落在该插件自己的依赖缓存内，
    // 防止链接被换到其它插件或攻击者目录后绕过内容指纹盲区。
    for (name in listOf("node_modules", ".venv")) {
        val output = File(dir, name)
        if (!Files.isSymbolicLink(output.toPath())) continue
        val target = runCatching { output.canonicalFile }.getOrNull() ?: return false
        val cacheRoot = runCatching {
            File(rootDir, "dependencies/" + plugin.id).canonicalFile
        }.getOrNull() ?: return false
        if (target.path != cacheRoot.path && !target.path.startsWith(cacheRoot.path + File.separator)) {
            return false
        }
    }
    return true
}

// 依赖代码复核：只要根级依赖输出存在（声明依赖准备的或包内自带的）
// 就必须有宿主记录的内容指纹且一致；无指纹（旧版准备/自带依赖）
// 要求重新准备或重装，不直接信任现有目录。
internal fun PluginManager.verifyDependencyFingerprint(plugin: InstalledPlugin): Boolean {
    val runtime = plugin.content.runtime ?: return true
    val output = dependencyStore.dependencyOutput(runtime.installDir)
    if (!output.exists()) return true
    val expected = plugin.record.dependencyContentFingerprint ?: return false
    return runCatching { dependencyStore.contentFingerprint(output) }.getOrNull() == expected
}
