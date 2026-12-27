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
 * 群聊数据仓库：智能体/群聊/设置落在 state.json，消息按群拆到
 * messages/<groupId>.jsonl 追加写（二轮审查：此前每条消息都整包重写
 * 全部群的全部消息，O(n²) 且文件越大越卡）。旧版 state.json 内嵌的
 * messages 在首次加载时迁移到 JSONL。流式增量只存在内存，最终消息才落盘。
 */
@Singleton
class GroupChatRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private companion object {
        const val TAG = "GroupChatRepository"
        const val DIR_NAME = "group_chat"
        const val FILE_NAME = "state.json"
        const val MESSAGES_DIR_NAME = "messages"
        /** JSONL 行数超过保留上限的倍数时重写该群文件做压缩。 */
        const val MESSAGE_FILE_COMPACT_FACTOR = 2
        const val MAX_ANNOUNCEMENT_CHARS = 4000
        const val FILES_DIR_NAME = "group_chat_files"
        /** 每群保留消息上限：无上限会让 JSONL 与内存快照无界增长。 */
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
    private val messagesDir = File(File(context.filesDir, DIR_NAME), MESSAGES_DIR_NAME)
    /** 每群 JSONL 当前行数（加载/追加时维护），决定何时压缩重写。 */
    private val messageFileLines = mutableMapOf<String, Int>()
    /** 上次落盘失败的脏标记：下一次写入时先重试，避免内存/磁盘静默分叉。 */
    private var stateDirty = false
    private val dirtyMessageGroups = mutableSetOf<String>()
    /** 旧版内嵌消息待迁移到 JSONL。 */
    private var legacyMessagesPending = false
    /** 已删除群墓碑：删群后迟到的 saveGroup/公告/文件写入不得把群复活。 */
    private val deletedGroupIds = mutableSetOf<String>()

    private fun messageFile(groupId: String): File {
        // 清洗+截断会让不同 groupId 撞同一文件（a/b 与 a_b、超长 id 前缀相同），
        // 追加 id 摘要后缀保证一群一文件。
        val safe = groupId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(64)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(groupId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(12)
        return File(messagesDir, "$safe-$digest.jsonl")
    }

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
            if (!file.isFile || legacyMessagesPending) {
                // 首次创建或旧版迁移：消息先写 JSONL，全部成功后 state 才
                // 清掉内嵌副本；任一失败保留内嵌消息与待迁移标记，下次
                // 启动/写入重试，绝不先清内嵌再发现 JSONL 没写进去。
                val allPersisted = initial.messages.keys
                    .map { persistMessagesLocked(it, initial.messages[it].orEmpty()) }
                    .all { it }
                if (allPersisted) {
                    if (persistLocked(initial)) legacyMessagesPending = false
                } else {
                    persistLocked(initial, preserveEmbeddedMessages = true)
                }
            }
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
            // 已删群的迟到保存（编辑页残留）不得以原 id 复活：换新 id 建新群，
            // 旧群消息文件已删，不会串回来。
            id = input.id.takeIf { it.isNotBlank() && it !in deletedGroupIds }
                ?: UUID.randomUUID().toString(),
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
        deletedGroupIds += id
        val next = current.copy(
            groups = current.groups.filterNot { it.id == id },
            messages = current.messages - id
        )
        _snapshot.value = next
        // state 没落盘成功就回滚内存快照且不删消息文件：否则重启后群还在、
        // 消息却没了（删群竞态下的数据不一致）。
        if (!persistLocked(next)) {
            _snapshot.value = current
            deletedGroupIds -= id
            FileLogger.w(TAG, "删除群聊落盘失败，已回滚 group=$id")
            return@ensureLoadedAndLock
        }
        withContext(Dispatchers.IO) {
            runCatching { messageFile(id).delete() }
            messageFileLines.remove(id)
            dirtyMessageGroups.remove(id)
        }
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
        appendMessageLineLocked(capped)
        // 行数远超保留上限时压缩重写该群文件，避免 JSONL 无界增长。
        val lines = messageFileLines[message.groupId] ?: 0
        if (lines > MAX_MESSAGES_PER_GROUP * MESSAGE_FILE_COMPACT_FACTOR) {
            persistMessagesLocked(message.groupId, messages[message.groupId].orEmpty())
        }
        // 不再每条消息整包重写 state.json：updatedAt 可由 JSONL 末条消息
        // 时间在加载时还原。只有此前有脏数据待重试时才补写。
        if (stateDirty || dirtyMessageGroups.isNotEmpty()) {
            persistLocked(next)
        }
    }

    /** 更新一条已存在消息的内容（用于进群自我介绍的模型生成结果回填）。不存在则忽略。 */
    suspend fun updateMessageContent(messageId: String, content: String) = ensureLoadedAndLock {
        val current = _snapshot.value
        var foundGroup: String? = null
        val messages = current.messages.mapValues { (groupId, list) ->
            list.map { message ->
                if (message.id == messageId) {
                    foundGroup = groupId
                    message.copy(content = content.take(MAX_MESSAGE_CHARS))
                } else message
            }
        }
        val groupId = foundGroup ?: return@ensureLoadedAndLock
        val next = current.copy(messages = messages)
        _snapshot.value = next
        // 追加一条同 id 的取代行（读取时按 id 后写胜出），不再整群重写
        // JSONL；压缩重写时会清掉旧行。追加失败则整群补写兜底。
        val updated = messages[groupId].orEmpty().firstOrNull { it.id == messageId }
        if (updated != null) {
            appendMessageLineLocked(updated)
            if (groupId in dirtyMessageGroups) {
                persistMessagesLocked(groupId, messages[groupId].orEmpty())
            }
        }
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
        // 内嵌消息与 JSONL 按 id 合并（JSONL 后写胜出）：此前 JSONL 文件
        // 只要存在（哪怕空文件/只写了一半）就遮蔽全部内嵌消息，随后迁移
        // 清掉内嵌副本，历史被整段清掉。合并后才允许清内嵌。
        val mergedMessages = mutableMapOf<String, List<GroupChatMessage>>()
        parsed.groups.forEach { group ->
            val embedded = parsed.messages[group.id].orEmpty()
            val fromFile = readMessageFile(group.id).orEmpty()
            if (embedded.isNotEmpty()) legacyMessagesPending = true
            val merged = mergeGroupMessages(embedded, fromFile)
            if (merged.isNotEmpty()) mergedMessages[group.id] = merged
        }
        // 内嵌消息所属群已不在 groups 里（孤儿）：同样保留待迁移，
        // 不随 state 重写被静默清掉。
        parsed.messages.forEach { (groupId, list) ->
            if (list.isNotEmpty() && mergedMessages[groupId] == null &&
                parsed.groups.none { it.id == groupId }
            ) {
                mergedMessages[groupId] = list
                legacyMessagesPending = true
            }
        }
        // 旧版本本地用户消息发送者叫「你」，统一成新文案「我」；旧默认智能体消息头像同步迁移。
        val userLabel = context.getString(R.string.group_chat_you)
        val messages = mergedMessages.mapValues { (_, list) ->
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
            groups = normalizedGroups.map { group ->
                val lastMessageAt = mergedMessages[group.id]?.maxOfOrNull { it.timestamp } ?: 0L
                if (lastMessageAt > group.updatedAt) group.copy(updatedAt = lastMessageAt) else group
            },
            messages = messages.mapValues { (_, list) ->
                list.takeLast(MAX_MESSAGES_PER_GROUP).map { m ->
                    if (m.content.length <= MAX_MESSAGE_CHARS) m
                    else m.copy(content = m.content.take(MAX_MESSAGE_CHARS), reasoning = m.reasoning?.take(MAX_MESSAGE_CHARS))
                }
            }
        )
    }

    /** 读单群 JSONL；文件不存在返回 null，坏行（撕裂的尾行）跳过不丢整群。 */
    private fun readMessageFile(groupId: String): List<GroupChatMessage>? {
        val f = messageFile(groupId)
        if (!f.isFile) {
            // 旧版文件名（无摘要后缀）迁移：改名到新名再读，避免升级丢历史；
            // 改名失败则直接读旧文件（下次整群重写会落到新名）。
            val legacy = File(
                messagesDir,
                groupId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80) + ".jsonl"
            )
            if (legacy.isFile && legacy.path != f.path) {
                runCatching {
                    messagesDir.mkdirs()
                    if (!legacy.renameTo(f)) legacy.copyTo(f, overwrite = false)
                }
            }
        }
        val target = if (f.isFile) f else File(
            messagesDir,
            groupId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80) + ".jsonl"
        )
        if (!target.isFile) return null
        val f2 = target
        val lines = runCatching { f2.readLines() }.getOrNull() ?: return null
        messageFileLines[groupId] = lines.count { it.isNotBlank() }
        val parsedLines = lines.mapNotNull { line ->
            if (line.isBlank()) null
            else runCatching {
                json.decodeFromString(GroupChatMessage.serializer(), line)
            }.getOrNull()
        }
        return dedupeMessagesById(parsedLines).takeLast(MAX_MESSAGES_PER_GROUP)
    }

    /** 原子写文本：临时文件 fsync 后 rename，失败保留原文件不半写覆盖。 */
    private fun writeAtomically(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        java.io.FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        runCatching {
            java.nio.file.Files.move(
                tmp.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
        }.getOrElse {
            java.nio.file.Files.move(
                tmp.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
        }
    }

    /** 追加一条消息到该群 JSONL（O(1)，不再整包重写全部消息）。 */
    private suspend fun appendMessageLineLocked(message: GroupChatMessage) {
        withContext(Dispatchers.IO) {
            runCatching {
                messagesDir.mkdirs()
                val line = json.encodeToString(GroupChatMessage.serializer(), message)
                java.io.FileOutputStream(messageFile(message.groupId), true).use { out ->
                    out.write((line + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                    out.fd.sync()
                }
                messageFileLines[message.groupId] =
                    (messageFileLines[message.groupId] ?: 0) + 1
                // 不清脏标记：脏可能来自此前失败的整群重写，本次追加成功不代表
                // 旧消息已落盘；由紧随的 persistLocked 用内存快照整群补写后清除。
            }.onFailure {
                dirtyMessageGroups += message.groupId
                FileLogger.e(TAG, "追加群聊消息失败 group=${message.groupId}", it)
            }
        }
    }

    /** 重写单群 JSONL（迁移/压缩/改单条消息时）。 */
    private suspend fun persistMessagesLocked(groupId: String, messages: List<GroupChatMessage>): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val text = messages.joinToString("\n") {
                    json.encodeToString(GroupChatMessage.serializer(), it)
                }.let { if (it.isEmpty()) it else it + "\n" }
                writeAtomically(messageFile(groupId), text)
                messageFileLines[groupId] = messages.size
                dirtyMessageGroups.remove(groupId)
            }.onFailure {
                dirtyMessageGroups += groupId
                FileLogger.e(TAG, "写入群聊消息文件失败 group=$groupId", it)
            }.isSuccess
        }

    /**
     * 落盘结构数据（不含消息，消息走 JSONL）。失败记脏，下一次写入先重试
     * 脏群消息文件再写 state，避免内存/磁盘静默分叉后被下一次整包覆盖。
     */
    private suspend fun persistLocked(
        snapshot: GroupChatSnapshot,
        preserveEmbeddedMessages: Boolean = false
    ): Boolean {
        if (stateDirty) FileLogger.i(TAG, "重试此前失败的群聊状态落盘")
        // 先补写此前失败的群消息文件（用当前内存快照为准）。
        if (dirtyMessageGroups.isNotEmpty()) {
            dirtyMessageGroups.toList().forEach { groupId ->
                persistMessagesLocked(groupId, snapshot.messages[groupId].orEmpty())
            }
        }
        return withContext(Dispatchers.IO) {
            runCatching {
                if (loadCorrupted && file.isFile) {
                    val backup = File(file.parentFile, "$FILE_NAME.bak-${System.currentTimeMillis()}")
                    file.copyTo(backup, overwrite = false)
                    loadCorrupted = false
                    FileLogger.w(TAG, "群聊数据曾解析失败，原文件已备份到 ${backup.name} 后再写入")
                }
                // 消息文件仍有脏群（没写进 JSONL）时，state 必须保留这些群
                // 的内嵌消息副本，否则重启后这部分历史永久丢失。
                val embeddedToKeep = when {
                    preserveEmbeddedMessages -> snapshot.messages
                    dirtyMessageGroups.isNotEmpty() ->
                        snapshot.messages.filterKeys { it in dirtyMessageGroups }
                    else -> emptyMap()
                }
                val text = json.encodeToString(
                    GroupChatSnapshot.serializer(),
                    snapshot.copy(messages = embeddedToKeep)
                )
                writeAtomically(file, text)
                stateDirty = false
            }.onFailure {
                stateDirty = true
                FileLogger.e(TAG, "写入群聊数据失败（已记脏，下次写入重试）", it)
            }.isSuccess
        }
    }
}

/** 内嵌消息与 JSONL 合并：按 id 去重，[fromFile] 同 id 胜出，按时间稳定排序。 */
internal fun mergeGroupMessages(
    embedded: List<GroupChatMessage>,
    fromFile: List<GroupChatMessage>
): List<GroupChatMessage> {
    if (embedded.isEmpty()) return dedupeMessagesById(fromFile)
    if (fromFile.isEmpty()) return dedupeMessagesById(embedded)
    val byId = LinkedHashMap<String, GroupChatMessage>()
    embedded.forEach { byId[it.id] = it }
    fromFile.forEach { byId[it.id] = it }
    return byId.values.sortedBy { it.timestamp }
}

/** 同 id 多行时后写胜出、保留首次出现位置（追加取代行语义）。 */
internal fun dedupeMessagesById(messages: List<GroupChatMessage>): List<GroupChatMessage> {
    val byId = LinkedHashMap<String, GroupChatMessage>()
    messages.forEach { byId[it.id] = it }
    return byId.values.toList()
}
