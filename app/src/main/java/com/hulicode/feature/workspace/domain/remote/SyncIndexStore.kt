package com.hulicode.feature.workspace.domain.remote

import com.hulicode.core.util.FileLogger
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 单个文件上次成功同步后的指纹。索引按挂载持久化，用于「跳过未变文件」——远程 SFTP/FTP
 * 拿不到远端内容哈希，故只能靠本地记录的指纹做比对（对标的 rsync quick-check 思路）。
 */
@Serializable
data class FileFingerprint(
    val size: Long,
    val mtimeMs: Long,
    /** 内容 SHA-256（十六进制小写）；每次成功同步都计算，增量判定靠它识别同尺寸同 mtime 改动。 */
    val sha256: String? = null
)

/**
 * 同步指纹索引的持久化：每个挂载一个 JSON 文件（`<dir>/<mountId>.json`），key 为相对挂载根的路径。
 *
 * 用相对路径而非绝对路径作 key，挂载的本地路径被修改后索引仍可复用。文件读写均为 app 私有目录，
 * 与当前执行模式（本地/远程）无关。写入走「临时文件 + rename」原子落盘，避免写一半崩溃损坏索引。
 */
class SyncIndexStore(private val dir: File) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun safeId(mountId: String): String = mountId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(128).ifBlank { "mount" }
    private fun fileOf(mountId: String): File = File(dir, "${safeId(mountId)}.json")

    /** 读取索引；文件不存在或损坏时返回空（视为全部需要上传，保守）。 */
    fun load(mountId: String): Map<String, FileFingerprint> {
        val file = fileOf(mountId)
        if (!file.isFile) return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, FileFingerprint>>(file.readText())
        }.getOrElse { e ->
            FileLogger.w(TAG, "读取同步索引失败，按空索引处理（将全量上传）: ${file.name}: ${e.message}")
            emptyMap()
        }
    }

    fun save(mountId: String, fingerprints: Map<String, FileFingerprint>) {
        runCatching {
            dir.mkdirs()
            val payload = json.encodeToString(fingerprints)
            val tmp = File.createTempFile(safeId(mountId) + "-", ".tmp", dir)
            tmp.writeText(payload)
            val target = fileOf(mountId)
            if (!tmp.renameTo(target)) {
                // rename 失败（罕见）回退直接写，避免丢索引
                if (java.nio.file.Files.isSymbolicLink(target.toPath())) target.delete()
                target.writeText(payload)
                tmp.delete()
            }
        }.onFailure { FileLogger.w(TAG, "保存同步索引失败: $mountId", it) }
    }

    /** 删除某挂载的索引（「清除同步记录」）；下次上传将视为全部未同步。 */
    fun clear(mountId: String) {
        runCatching { fileOf(mountId).delete() }
    }

    private companion object {
        const val TAG = "SyncIndexStore"
    }
}

/** 单文件是否需要上传的纯判定逻辑（与网络/磁盘副作用解耦，便于单测）。 */
object SyncDecision {

    enum class Action { UPLOAD, SKIP_UNCHANGED }

    /**
     * 决定是否上传。**保守原则：任何不确定都判 [Action.UPLOAD]**，绝不误跳过导致远端缺文件。
     *
     * @param stored 上次成功同步的指纹；null 表示无记录
     * @param size 当前本地文件大小
     * @param mtime 当前本地文件修改时间（ms）
     * @param currentSha 惰性计算当前文件 SHA-256 的函数；size 相同就需要时调用
     */
    fun decide(
        stored: FileFingerprint?,
        size: Long,
        mtime: Long,
        currentSha: () -> String?
    ): Action {
        if (stored == null) return Action.UPLOAD
        if (stored.size != size) return Action.UPLOAD
        // 旧索引无 hash：无法证明内容未变（同尺寸同 mtime 改动会被漏传），
        // 重传一次确立 hash，之后增量判定才可信。
        val oldSha = stored.sha256 ?: return Action.UPLOAD
        // size 相同一律比 hash：mtime 可被保留/回拨、精度可吞掉改动，
        // 只靠 size+mtime 的 quick-check 会永久漏传同尺寸改写。
        val newSha = currentSha() ?: return Action.UPLOAD
        return if (oldSha == newSha) Action.SKIP_UNCHANGED else Action.UPLOAD
    }
}
