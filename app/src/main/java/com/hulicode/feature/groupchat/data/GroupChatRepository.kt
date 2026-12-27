package com.hulicode.feature.groupchat.data

import android.content.Context
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.groupchat.domain.GroupAgentProfile
import com.hulicode.feature.groupchat.domain.GroupChat
import com.hulicode.feature.groupchat.domain.GroupChatFile
import com.hulicode.feature.groupchat.domain.GroupChatMessage
import com.hulicode.feature.groupchat.domain.GroupChatSettings
import com.hulicode.feature.groupchat.domain.GroupChatSnapshot
import com.hulicode.feature.groupchat.domain.GroupChatUserProfile
import com.hulicode.feature.groupchat.domain.LOCAL_USER_SENDER_ID
import com.hulicode.feature.groupchat.domain.GroupMessageRole
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * 群聊数据仓库：智能体、群聊与消息统一落在 App 私有目录的 JSON 文件中。
 * 流式增量只存在 ViewModel 内存里，最终消息才写入仓库，避免流式逐字落盘。
 */
@Singleton
class GroupChatRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private companion object {
        const val TAG = "GroupChatRepository"
        const val DIR_NAME = "group_chat"
        const val FILE_NAME = "state.json"
        const val MAX_ANNOUNCEMENT_CHARS = 4000
        const val FILES_DIR_NAME = "group_chat_files"
        /** 每群保留消息上限：整包 JSON 每次追加全量重写，无上限会 O(n²) 且文件无界增长。 */
        const val MAX_MESSAGES_PER_GROUP = 1_000
        const val MAX_MESSAGE_CHARS = 64 * 1024
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    /** 磁盘数据解析失败时为 true：首次写入前先把原文件备份，绝不直接覆盖丢历史。 */
    @Volatile
    private var loadCorrupted = false
    private val mutex = Mutex()
    private val file = File(File(context.filesDir, DIR_NAME), FILE_NAME)

    private val _snapshot = MutableStateFlow(GroupChatSnapshot())
    val snapshot: StateFlow<GroupChatSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var loaded = false

    suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock {
            if (loaded) return
            val initial = withContext(Dispatchers.IO) { readFromDisk() }
            _snapshot.value = initial
            loaded = true
            if (!file.isFile) persistLocked(initial)
        }
    }

    suspend fun saveAgent(input: GroupAgentProfile): GroupAgentProfile = ensureLoadedAndLock {
        val now = System.currentTimeMillis()
        val profile = input.copy(
            id = input.id.ifBlank { UUID.randomUUID().toString() },
            name = input.name.trim(),
            avatar = input.avatar.trim(),
            avatarImagePath = input.avatarImagePath?.trim()?.takeIf { it.isNotEmpty() },
            description = input.description.trim(),
            systemPrompt = input.systemPrompt.trim(),
            skills = input.skills.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            createdAt = input.createdAt.takeIf { it > 0L } ?: now,
            updatedAt = now
        )
        val current = _snapshot.value
        val exists = current.agents.any { it.id == profile.id }
        val agents = if (exists) {
            current.agents.map { if (it.id == profile.id) profile else it }
        } else {
            current.agents + profile
        }
        val next = current.copy(agents = agents)
        _snapshot.value = next
        persistLocked(next)
        profile
    }

    suspend fun deleteAgent(id: String) = ensureLoadedAndLock {
        val current = _snapshot.value
        val target = current.agents.firstOrNull { it.id == id } ?: return@ensureLoadedAndLock
        if (target.builtin) return@ensureLoadedAndLock
        val agents = current.agents.filterNot { it.id == id }
        val groups = current.groups.map { group ->
            if (id !in group.memberIds) group
            else {
                val memberIds = group.memberIds.filterNot { it == id }
                val commanderId = if (group.commanderId == id) {
                    memberIds.firstOrNull().orEmpty()
                } else {
                    group.commanderId.takeIf { it in memberIds } ?: memberIds.firstOrNull().orEmpty()
                }
                group.copy(memberIds = memberIds, commanderId = commanderId)
            }
        }
        val next = current.copy(agents = agents, groups = groups)
        _snapshot.value = next
        persistLocked(next)
    }

    suspend fun saveGroup(input: GroupChat): GroupChat = ensureLoadedAndLock {
        val now = System.currentTimeMillis()
        val current = _snapshot.value
        val existingIds = current.agents.mapTo(HashSet()) { it.id }
        val memberIds = input.memberIds.filter { it in existingIds }.distinct()
        val commanderId = input.commanderId.takeIf { it in memberIds }
            ?: memberIds.firstOrNull().orEmpty()
        val group = input.copy(
            id = input.id.ifBlank { UUID.randomUUID().toString() },
            name = input.name.trim(),
            avatar = input.avatar.trim(),
            avatarImagePath = input.avatarImagePath?.trim()?.takeIf { it.isNotEmpty() },
            memberIds = memberIds,
            commanderId = commanderId,
            createdAt = input.createdAt.takeIf { it > 0L } ?: now,
            updatedAt = now
        )
        val exists = current.groups.any { it.id == group.id }
        val mergedGroup = current.groups.firstOrNull { it.id == group.id }?.let { existing ->
            group.copy(
                announcement = if (existing.announcementUpdatedAt > group.announcementUpdatedAt) existing.announcement else group.announcement,
                announcementUpdatedAt = maxOf(existing.announcementUpdatedAt, group.announcementUpdatedAt),
                files = (existing.files + group.files).distinctBy { it.id }
            )
        } ?: group
        val groups = if (exists) {
            current.groups.map { if (it.id == group.id) mergedGroup else it }
        } else {
            current.groups + group
        }
        val next = current.copy(groups = groups)
        _snapshot.value = next
        persistLocked(next)
        mergedGroup
    }

    suspend fun updateAnnouncement(groupId: String, announcement: String): GroupChat? = ensureLoadedAndLock {
        val now = System.currentTimeMillis()
        val current = _snapshot.value
        val existing = current.groups.firstOrNull { it.id == groupId } ?: return@ensureLoadedAndLock null
        val updated = existing.copy(
            announcement = announcement.trim().take(MAX_ANNOUNCEMENT_CHARS),
            announcementUpdatedAt = now,
            updatedAt = now
        )
        val next = current.copy(groups = current.groups.map { if (it.id == groupId) updated else it })
        _snapshot.value = next
        persistLocked(next)
        updated
    }

    suspend fun addFiles(groupId: String, files: List<GroupChatFile>): GroupChat? = ensureLoadedAndLock {
        if (files.isEmpty()) return@ensureLoadedAndLock _snapshot.value.groups.firstOrNull { it.id == groupId }
        val now = System.currentTimeMillis()
        val current = _snapshot.value
        val existing = current.groups.firstOrNull { it.id == groupId } ?: return@ensureLoadedAndLock null
        val knownIds = existing.files.mapTo(HashSet()) { it.id }
        val merged = existing.files + files.filter { knownIds.add(it.id) }
        val updated = existing.copy(files = merged, updatedAt = now)
        val next = current.copy(groups = current.groups.map { if (it.id == groupId) updated else it })
        _snapshot.value = next
        persistLocked(next)
        updated
    }

    suspend fun removeFile(groupId: String, fileId: String): GroupChat? = ensureLoadedAndLock {
        val now = System.currentTimeMillis()
        val current = _snapshot.value
        val existing = current.groups.firstOrNull { it.id == groupId } ?: return@ensureLoadedAndLock null
        val target = existing.files.firstOrNull { it.id == fileId } ?: return@ensureLoadedAndLock existing
        val updated = existing.copy(
            files = existing.files.filterNot { it.id == fileId },
            updatedAt = now
        )
        val next = current.copy(groups = current.groups.map { if (it.id == groupId) updated else it })
        _snapshot.value = next
        persistLocked(next)
        runCatching {
            val root = groupFilesDir(groupId).canonicalFile
            val file = File(target.path).canonicalFile
            if (file.path.startsWith(root.path + File.separator)) file.delete()
        }
        updated
    }

    fun groupFilesDir(groupId: String): File =
        File(File(File(context.filesDir, "hulicode"), FILES_DIR_NAME), groupId)

    suspend fun deleteGroup(id: String) = ensureLoadedAndLock {
        val current = _snapshot.value
        if (current.groups.none { it.id == id }) return@ensureLoadedAndLock
        val next = current.copy(
            groups = current.groups.filterNot { it.id == id },
            messages = current.messages - id
        )
        _snapshot.value = next
        persistLocked(next)
        runCatching { groupFilesDir(id).deleteRecursively() }
    }

    suspend fun saveSettings(settings: GroupChatSettings): GroupChatSettings = ensureLoadedAndLock {
        val normalized = settings.normalized()
        val next = _snapshot.value.copy(settings = normalized)
        _snapshot.value = next
        persistLocked(next)
        normalized
    }

    /** 变换式更新设置，避免连点时整包快照互相覆盖。 */
    suspend fun updateSettings(transform: (GroupChatSettings) -> GroupChatSettings): GroupChatSettings =
        ensureLoadedAndLock {
            val normalized = transform(_snapshot.value.settings).normalized()
            val next = _snapshot.value.copy(settings = normalized)
            _snapshot.value = next
            persistLocked(next)
            normalized
        }

    suspend fun saveUserProfile(input: GroupChatUserProfile): GroupChatUserProfile = ensureLoadedAndLock {
        val profile = input.copy(
            name = input.name.trim().take(40),
            avatar = input.avatar.trim().ifBlank { "🙂" }.take(8),
            avatarImagePath = input.avatarImagePath?.trim()?.takeIf { it.isNotEmpty() }
        )
        val current = _snapshot.value
        val next = current.copy(userProfile = profile)
        _snapshot.value = next
        persistLocked(next)
        profile
    }

    suspend fun appendMessage(message: GroupChatMessage) = ensureLoadedAndLock {
        val current = _snapshot.value
        if (current.groups.none { it.id == message.groupId }) return@ensureLoadedAndLock
        val capped = message.copy(
            content = message.content.take(MAX_MESSAGE_CHARS),
            reasoning = message.reasoning?.take(MAX_MESSAGE_CHARS)
        )
        val existing = current.messages[message.groupId].orEmpty()
        val messages = current.messages + (message.groupId to (existing + capped).takeLast(MAX_MESSAGES_PER_GROUP))
        val groups = current.groups.map {
            if (it.id == message.groupId) it.copy(updatedAt = message.timestamp) else it
        }
        val next = current.copy(groups = groups, messages = messages)
        _snapshot.value = next
        persistLocked(next)
    }

    /** 更新一条已存在消息的内容（用于进群自我介绍的模型生成结果回填）。不存在则忽略。 */
    suspend fun updateMessageContent(messageId: String, content: String) = ensureLoadedAndLock {
        val current = _snapshot.value
        var found = false
        val messages = current.messages.mapValues { (_, list) ->
            list.map { message ->
                if (message.id == messageId) {
                    found = true
                    message.copy(content = content.take(MAX_MESSAGE_CHARS))
                } else message
            }
        }
        if (!found) return@ensureLoadedAndLock
        val next = current.copy(messages = messages)
        _snapshot.value = next
        persistLocked(next)
    }

    private suspend fun <T> ensureLoadedAndLock(block: suspend () -> T): T {
        ensureLoaded()
        return mutex.withLock { block() }
    }

    private suspend fun readFromDisk(): GroupChatSnapshot = withContext(Dispatchers.IO) {
        val builtins = GroupChatBuiltins.seedAgents(context)
        if (!file.isFile) {
            return@withContext GroupChatSnapshot(
                agents = builtins,
                groups = listOf(GroupChatBuiltins.defaultGroup(context)),
                messages = emptyMap()
            )
        }
        var corrupted = false
        // 解析失败时保留磁盘原文件：回退的内置快照一旦被 persistLocked 覆盖写回，
        // 用户的群、成员与历史消息会全部丢失。改为回退显示但绝不落盘，等下次成功读取自愈。
        val parsed = runCatching {
            json.decodeFromString(GroupChatSnapshot.serializer(), file.readText())
        }.getOrElse {
            FileLogger.e(TAG, "读取群聊数据失败，本次使用内置初始数据且不覆盖磁盘文件", it)
            GroupChatSnapshot(
                agents = builtins,
                groups = listOf(GroupChatBuiltins.defaultGroup(context)),
                messages = emptyMap()
            ).also { corrupted = true; loadCorrupted = true }
        }
        if (corrupted) return@withContext parsed
        // 新版本新增的内置智能体补进已有数据；用户对已有内置智能体的改名/改设定保持不变。
        val existingIds = parsed.agents.mapTo(HashSet()) { it.id }
        val missingBuiltins = builtins.filterNot { it.id in existingIds }
        val agents = parsed.agents + missingBuiltins
        // 旧版默认 emoji 头像迁移为留空，留空由 UI 显示软件图标头像。
        val normalizedAgents = agents.map { agent ->
            val legacy = if (agent.id in GroupChatBuiltins.LEGACY_DEFAULT_AVATARS) {
                agent.avatar == GroupChatBuiltins.LEGACY_DEFAULT_AVATARS[agent.id]
            } else {
                agent.avatar == "🤖"
            }
            if (legacy) agent.copy(avatar = "") else agent
        }
        val normalizedGroups = parsed.groups.map { group ->
            if (group.avatar == "👥") group.copy(avatar = "") else group
        }
        // 旧版本本地用户消息发送者叫「你」，统一成新文案「我」；旧默认智能体消息头像同步迁移。
        val userLabel = context.getString(R.string.group_chat_you)
        val messages = parsed.messages.mapValues { (_, list) ->
            list.map { message ->
                if (message.role == GroupMessageRole.AGENT) {
                    val legacyBuiltin = message.senderId?.let { GroupChatBuiltins.LEGACY_DEFAULT_AVATARS[it] }
                    val legacyAvatar = if (legacyBuiltin != null) {
                        message.senderAvatar == legacyBuiltin
                    } else {
                        message.senderAvatar == "🤖"
                    }
                    if (legacyAvatar) return@map message.copy(senderAvatar = "")
                }
                if (message.role != GroupMessageRole.USER) return@map message
                val localName = message.senderName == "你" || message.senderName == "You" ||
                    message.senderName == "我" || message.senderName == "Me"
                if (localName) {
                    message.copy(
                        senderName = userLabel,
                        senderId = message.senderId ?: LOCAL_USER_SENDER_ID
                    )
                } else {
                    message
                }
            }
        }
        parsed.copy(
            agents = if (normalizedAgents.isEmpty()) builtins else normalizedAgents,
            groups = normalizedGroups,
            messages = messages.mapValues { (_, list) ->
                list.takeLast(MAX_MESSAGES_PER_GROUP).map { m ->
                    if (m.content.length <= MAX_MESSAGE_CHARS) m
                    else m.copy(content = m.content.take(MAX_MESSAGE_CHARS), reasoning = m.reasoning?.take(MAX_MESSAGE_CHARS))
                }
            }
        )
    }

    private suspend fun persistLocked(snapshot: GroupChatSnapshot) {
        withContext(Dispatchers.IO) {
            runCatching {
                if (loadCorrupted && file.isFile) {
                    val backup = File(file.parentFile, "$FILE_NAME.bak-${System.currentTimeMillis()}")
                    file.copyTo(backup, overwrite = false)
                    loadCorrupted = false
                    FileLogger.w(TAG, "群聊数据曾解析失败，原文件已备份到 ${backup.name} 后再写入")
                }
                file.parentFile?.mkdirs()
                val text = json.encodeToString(GroupChatSnapshot.serializer(), snapshot)
                val tmp = File(file.parentFile, "$FILE_NAME.tmp")
                tmp.writeText(text)
                if (!tmp.renameTo(file)) {
                    file.writeText(text)
                    tmp.delete()
                }
            }.onFailure {
                FileLogger.e(TAG, "写入群聊数据失败", it)
            }
        }
    }
}
