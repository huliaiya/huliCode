package com.hulicode.feature.backup.data

import com.hulicode.core.util.FileLogger
import com.hulicode.feature.plugin.runtime.PluginBackupArchiveService
import com.hulicode.core.workspace.FileReadTooLargeException
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.MAX_PLUGIN_FILE_BYTES
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.MAX_PLUGIN_TOTAL_BYTES
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.PLUGIN_PREFIX
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.TAG

/** 把插件写入的暂存目录打包为 `plugins/<pluginId>/…` 区段。 */
internal fun BackupManagerImpl.writePluginArchiveSections(
    tar: TarArchiveOutputStream,
    sections: List<PluginBackupArchiveService.Section>
) {
    sections.forEach { section ->
        var total = 0L
        for (relative in pluginArchive.listExportFiles(section)) {
            if (!pluginArchive.isValidSectionPath(relative)) throw IllegalStateException("插件备份路径不合法：$relative")
            val remaining = MAX_PLUGIN_TOTAL_BYTES - total
            if (remaining == 0L) throw IllegalStateException("插件备份超过总量上限，已取消导出以免静默截断")
            val limit = minOf(MAX_PLUGIN_FILE_BYTES, remaining)
            val bytes = try {
                pluginArchive.readExportFile(section, relative, limit)
            } catch (e: FileReadTooLargeException) {
                throw IllegalStateException("插件文件超过备份上限：${section.pluginId}/$relative", e)
            }
            writeTarEntry(tar, "$PLUGIN_PREFIX${section.pluginId}/$relative", bytes)
            total += bytes.size
        }
    }
}

/**
 * 还原 `plugins/<pluginId>/<相对路径>` 区段：只写入选中的插件数据目录，
 * 由插件在 `backup.import.finished` 中自行写回真实路径。
 */
internal suspend fun BackupManagerImpl.restorePluginEntry(
    tar: TarArchiveInputStream,
    entry: TarArchiveEntry,
    imported: MutableSet<String>,
    dirs: MutableMap<String, String?>,
    bytesByPlugin: MutableMap<String, Long>,
    conflictPolicy: com.hulicode.feature.backup.domain.ConflictPolicy =
        com.hulicode.feature.backup.domain.ConflictPolicy.OVERWRITE
): TarEntryRestoreOutcome {
    if (entry.isDirectory) return TarEntryRestoreOutcome.SKIPPED
    val segments = entry.name.split("/", limit = 3)
    if (segments.size != 3) return TarEntryRestoreOutcome.FAILED
    val pluginId = segments[1]
    val relative = segments[2]
    if (!pluginArchive.isValidSectionPath(relative)) return TarEntryRestoreOutcome.FAILED
    // MERGE 只补充缺失：本地已安装插件的数据不被备份覆盖。此前插件段
    // 无视 conflictPolicy，MERGE 也会暂存并在 import.finished 时由插件
    // 写回覆盖现有数据。已装插件整段跳过（不触发 finishImport）；
    // 未装插件按新增导入。
    if (conflictPolicy ==
        com.hulicode.feature.backup.domain.ConflictPolicy.MERGE &&
        pluginManager.plugins.value.any { it.id == pluginId }
    ) return TarEntryRestoreOutcome.SKIPPED
    val dir = if (dirs.containsKey(pluginId)) {
        dirs[pluginId]
    } else {
        pluginArchive.importTarget(pluginId).also { dirs[pluginId] = it }
    } ?: return TarEntryRestoreOutcome.FAILED
    val size = entry.size
    if (size < 0 || size > MAX_PLUGIN_FILE_BYTES) return TarEntryRestoreOutcome.FAILED
    val used = bytesByPlugin[pluginId] ?: 0L
    if (used + size > MAX_PLUGIN_TOTAL_BYTES) return TarEntryRestoreOutcome.FAILED
    val bytes = readEntryCapped(tar, MAX_PLUGIN_FILE_BYTES)
    if (bytes.size.toLong() != size) return TarEntryRestoreOutcome.FAILED
    pluginArchive.writeImportFile(dir, relative, bytes)
    bytesByPlugin[pluginId] = used + bytes.size
    imported += pluginId
    return TarEntryRestoreOutcome.RESTORED
}
