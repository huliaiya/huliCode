package com.hulicode.feature.agent.presentation.input

import com.hulicode.core.util.AppCoroutineExceptionHandler

import android.content.Context
import com.hulicode.core.security.KeystoreCipher
import com.hulicode.feature.agent.domain.model.AgentAttachment
import com.hulicode.feature.agent.presentation.component.PendingUploadAttachment
import com.hulicode.feature.agent.presentation.component.toAgentAttachments
import com.hulicode.feature.agent.presentation.component.toPendingAttachment
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject

/**
 * 输入草稿存储：各会话各自的文本草稿与附件草稿，按会话持久化到磁盘（进程重启后仍保留），
 * 以内存流对外提供当前会话的草稿。文本草稿以前是全局单一一份，在 A 打了半截话切到 B 那半截话会跟着跑过去。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatDraftStore @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val draftPrefs = context.getSharedPreferences("agent_input_drafts", Context.MODE_PRIVATE)

    // 草稿可能含用户粘贴的密钥：落盘一律 Keystore 加密，旧明文读入后
    // 立即回写密文迁移；加密失败时只留内存不落明文。
    private fun encryptForPrefs(plain: String): String? =
        runCatching { KeystoreCipher.encryptStringStrict(plain) }.getOrNull()

    private val _inputDrafts = MutableStateFlow<Map<String, String>>(
        draftPrefs.all.mapNotNull { (k, v) ->
            (v as? String)?.takeIf { it.isNotEmpty() }
                ?.let { k to KeystoreCipher.decryptString(it) }
                ?.takeIf { it.second.isNotEmpty() }
        }.toMap()
    )

    init {
        val editor = draftPrefs.edit()
        var migrated = false
        draftPrefs.all.forEach { (k, v) ->
            val raw = v as? String ?: return@forEach
            if (raw.isNotEmpty() && !KeystoreCipher.isEncryptedString(raw)) {
                encryptForPrefs(raw)?.let { editor.putString(k, it); migrated = true }
            }
        }
        if (migrated) editor.apply()
    }
    val inputDrafts: StateFlow<Map<String, String>> = _inputDrafts.asStateFlow()

    private val attachmentDraftPrefs = context.getSharedPreferences("agent_input_attachment_drafts", Context.MODE_PRIVATE)
    private val attachmentDraftJson = Json { ignoreUnknownKeys = true }
    private val _attachmentDrafts = MutableStateFlow<Map<String, List<PendingUploadAttachment>>>(emptyMap())
    internal val attachmentDrafts: StateFlow<Map<String, List<PendingUploadAttachment>>> = _attachmentDrafts.asStateFlow()

    /** 从磁盘恢复上次进程留下的附件草稿；应在后台调度器上调用一次。 */
    suspend fun restoreAttachmentDrafts() = withContext(Dispatchers.IO) {
        val restored = attachmentDraftPrefs.all.mapNotNull { (k, v) ->
            val raw = (v as? String)?.takeIf { it.isNotBlank() }
                ?.let { KeystoreCipher.decryptString(it) }
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val list = runCatching {
                attachmentDraftJson.decodeFromString<List<AgentAttachment>>(raw)
            }.getOrNull()?.map { it.toPendingAttachment() }
            list?.takeIf { it.isNotEmpty() }?.let { k to it }
        }.toMap()
        if (restored.isNotEmpty()) {
            synchronized(persistLock) {
                // 恢复完成前已被用户更新/清空的会话不回填：此前
                // restored + current 中已清空会话不在 current 里，
                // 磁盘旧附件会被复活。touched 集合记下这些会话。
                val untouched = restored.filterKeys { it !in attachmentTouchedIds }
                if (untouched.isNotEmpty()) {
                    _attachmentDrafts.value = untouched + _attachmentDrafts.value
                }
            }
        }
    }

    fun inputDraft(currentSessionId: StateFlow<String?>): Flow<String> = currentSessionId
        .flatMapLatest { id ->
            if (id == null) flowOf("") else _inputDrafts.map { it[id].orEmpty() }
        }

    internal fun attachmentDraft(currentSessionId: StateFlow<String?>): Flow<List<PendingUploadAttachment>> = currentSessionId
        .flatMapLatest { id ->
            if (id == null) flowOf(emptyList()) else _attachmentDrafts.map { it[id].orEmpty() }
        }

    // 落盘防抖 + 后台加密：以前每敲一字就在主线程同步 Keystore 加密并写 prefs，
    // 语音输入连续上屏时主线程被反复占用，IME composing 更新被拖住甚至打断。
    // 内存流立即更新（界面不受影响），磁盘只写停顿后的最新一份。
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
    private var persistJob: Job? = null

    // 防抖落盘竞态：旧任务过了 delay、正在加密时用户清空草稿，
    // cancel 取消不了已在跑的非挂起段，旧任务随后 apply 会把已删
    // 草稿写回（进程恰在此时被杀，重启即复活）。代次号 + 锁收窄：
    // 每次更新/清空递增代次，落盘 apply 前在锁内核对代次，过期
    // 任务整批丢弃；清空的 remove 也在同一把锁内 apply，顺序确定。
    private val persistLock = Any()
    private var persistGeneration = 0L
    private val attachmentTouchedIds = mutableSetOf<String>()

    private fun schedulePersistText() {
        synchronized(persistLock) {
            val generation = ++persistGeneration
            persistJob?.cancel()
            persistJob = persistScope.launch {
                delay(400)
                val snapshot = _inputDrafts.value
                val editor = draftPrefs.edit()
                // 以最新内存快照为准重写全部键：清空/删除的会话不会被旧任务复活。
                draftPrefs.all.keys.forEach { key ->
                    if (key !in snapshot) editor.remove(key)
                }
                snapshot.forEach { (id, text) ->
                    encryptForPrefs(text)?.let { editor.putString(id, it) } ?: editor.remove(id)
                }
                synchronized(persistLock) {
                    if (generation == persistGeneration) editor.apply()
                }
            }
        }
    }

    fun updateText(sessionId: String, text: String) {
        synchronized(persistLock) {
            _inputDrafts.update { current ->
                if (text.isEmpty()) current - sessionId else current + (sessionId to text)
            }
            schedulePersistText()
        }
    }

    /** 已有内容非空时用空行隔开再追加。 */
    fun appendText(sessionId: String, text: String) {
        synchronized(persistLock) {
            _inputDrafts.update { current ->
                val existing = current[sessionId].orEmpty()
                val next = if (existing.isBlank()) text else existing.trimEnd() + "\n\n" + text
                current + (sessionId to next)
            }
            schedulePersistText()
        }
    }

    fun clearText(sessionId: String) {
        synchronized(persistLock) {
            _inputDrafts.update { it - sessionId }
            // remove 与旧落盘任务的 apply 同锁排序，且 schedule
            // 递增代次使在跑的旧任务整批失效，删除不被复活。
            draftPrefs.edit().remove(sessionId).apply()
            schedulePersistText()
        }
        updateAttachments(sessionId, emptyList())
    }

    internal fun updateAttachments(sessionId: String, attachments: List<PendingUploadAttachment>) {
        val editor = attachmentDraftPrefs.edit()
        if (attachments.isEmpty()) {
            editor.remove(sessionId)
        } else {
            encryptForPrefs(attachmentDraftJson.encodeToString(attachments.toAgentAttachments()))
                ?.let { editor.putString(sessionId, it) }
                ?: editor.remove(sessionId)
        }
        synchronized(persistLock) {
            // 记 touched：磁盘恢复迟到时不回填已更新/清空的会话。
            attachmentTouchedIds += sessionId
            _attachmentDrafts.update { current ->
                if (attachments.isEmpty()) current - sessionId
                else current + (sessionId to attachments)
            }
            editor.apply()
        }
    }

    internal fun addAttachment(sessionId: String, attachment: PendingUploadAttachment) {
        synchronized(persistLock) {
            val next = _attachmentDrafts.value[sessionId].orEmpty() + attachment
            updateAttachments(sessionId, next)
        }
    }

    internal fun removeAttachmentAt(sessionId: String, index: Int) {
        synchronized(persistLock) {
            val current = _attachmentDrafts.value[sessionId].orEmpty()
            if (index !in current.indices) return
            updateAttachments(sessionId, current.filterIndexed { i, _ -> i != index })
        }
    }
}
