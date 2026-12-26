package com.hulicode.feature.agent.domain.session

import android.content.Context
import com.hulicode.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 会话产物登记：本会话新建的文件/脚本路径（每行一条）存在 filesDir 下，
 * 删除会话时据此级联删除。只登记「创建时不存在」的文件，用户/外部已有文件不登记、不误删。
 */
@Singleton
class SessionArtifactStore @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private fun fileFor(sessionId: String): File {
        val safe = sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
        return File(File(context.filesDir, "session-artifacts"), "$safe.txt")
    }

    @Synchronized
    fun record(sessionId: String?, path: String) {
        if (sessionId.isNullOrBlank() || path.isBlank() || path.contains('\n')) return
        runCatching {
            val file = fileFor(sessionId)
            file.parentFile?.mkdirs()
            val existing = if (file.exists()) file.readLines().toSet() else emptySet()
            if (path !in existing) file.appendText(path + "\n")
        }.onFailure { FileLogger.w(TAG, "登记会话产物失败 session=$sessionId path=$path", it) }
    }

    fun list(sessionId: String): List<String> = runCatching {
        val file = fileFor(sessionId)
        if (file.exists()) file.readLines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        else emptyList()
    }.getOrDefault(emptyList())

    @Synchronized
    fun clear(sessionId: String) {
        runCatching { fileFor(sessionId).delete() }
    }

    private companion object { const val TAG = "SessionArtifactStore" }
}
