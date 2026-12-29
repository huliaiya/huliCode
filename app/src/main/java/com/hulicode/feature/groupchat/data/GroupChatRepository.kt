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
import com.hulicode.feature.groupchat.domain.sanitizeGroupAvatarPath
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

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
        /** state.json 读取上限：超限视为损坏且不覆盖原文件，防无界读爆内存。 */
        const val MAX_STATE_BYTES = 64L * 1024 * 1024
        /** 单群 JSONL 只读尾部这么多字节（保留上限 1000 条，足够覆盖）。 */
        const val MAX_MESSAGE_FILE_TAIL_BYTES = 32L * 1024 * 1024
        const val MAX_MESSAGE_LINE_CHARS = 1024 * 1024
        // 写入上限（与读取上限对齐）：此前只有消息正文/公告有上限，
        // 智能体设定、群文件、发送者字段等可无界写入，state.json 能被
        // 写到超过读取上限（64MB），下次启动整包不可恢复；消息行也能
        // 超过单行上限被加载时跳过。写入侧先封顶，读得回才写得进。
        const val MAX_AGENTS = 256
        const val MAX_GROUPS = 256
        const val MAX_FILES_PER_GROUP = 512
        const val MAX_NAME_CHARS = 80
        const val MAX_DESCRIPTION_CHARS = 4_000
        const val MAX_SYSTEM_PROMPT_CHARS = 32_000
        const val MAX_RULES_CHARS = 8_000
        const val MAX_SKILLS_PER_AGENT = 64
        const val MAX_SKILL_CHARS = 128
        const val MAX_AVATAR_CHARS = 16
        const val MAX_PATH_CHARS = 4_096
        const val MAX_DELETED_GROUP_TOMBSTONES = 512
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    /** 磁盘数据解析失败时为 true：首次写入前先把原文件备份，绝不直接覆盖丢历史。 */
    @Volatile
    private var loadCorrupted = false

    /**
     * state.json 损坏且逐条抢救也救不回任何群/智能体时为 true：
     * 内存里是默认快照，任何落盘都会把原群覆盖成孤儿（P1-13），
     * 故彻底禁止写入、原文件原样保留待人工恢复。
     */
    @Volatile
    private var loadUnrecoverable = false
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
    private val deletedGroupIds = LinkedHashSet<String>()

    private fun messageFile(groupId: String): File =
        File(messagesDir, "${safeGroupDirName(groupId)}.jsonl")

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

    /**
     * 头像文件孤儿清理：换头像/删智能体/删群后，旧头像图片若不再被任何
     * 智能体/群/用户资料引用就删掉文件（此前只改路径，图片永久驻留，
     * 含用户照片的 PII 文件删不掉）。只删 group_chat/avatars 目录内的
     * 文件，路径被篡改指向目录外一律不碰；历史消息里的发送者头像快照
     * 路径不算引用（文件删后 UI 回退 emoji/软件图标）。
     */
    private fun deleteOrphanAvatar(path: String?, snapshot: GroupChatSnapshot) {
        val clean = path?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val referenced = snapshot.agents.any { it.avatarImagePath == clean } ||
            snapshot.groups.any { it.avatarImagePath == clean } ||
            snapshot.userProfile.avatarImagePath == clean
        if (referenced) return
        val avatarsDir = File(File(context.filesDir, DIR_NAME), "avatars")
        if (!isPathUnderRoot(clean, avatarsDir)) return
        runCatching { File(clean).canonicalFile.delete() }
    }

    suspend fun saveAgent(input: GroupAgentProfile): GroupAgentProfile = ensureLoadedAndLock {
        val now = System.currentTimeMillis()
        val profile = input.copy(
            id = input.id.ifBlank { UUID.randomUUID().toString() },
            name = input.name.trim().take(MAX_NAME_CHARS),
            avatar = input.avatar.trim().take(MAX_AVATAR_CHARS),
            avatarImagePath = sanitizeAvatar(input.avatarImagePath?.take(MAX_PATH_CHARS)),
            description = input.description.trim().take(MAX_DESCRIPTION_CHARS),
            systemPrompt = input.systemPrompt.trim().take(MAX_SYSTEM_PROMPT_CHARS),
            providerId = input.providerId?.trim()?.take(256)?.takeIf { it.isNotEmpty() },
            model = input.model?.trim()?.take(256)?.takeIf { it.isNotEmpty() },
            skills = input.skills.map { it.trim().take(MAX_SKILL_CHARS) }
                .filter { it.isNotEmpty() }.distinct().take(MAX_SKILLS_PER_AGENT),
            createdAt = input.createdAt.takeIf { it > 0L } ?: now,
            updatedAt = now
        )
        val current = _snapshot.value
        val exists = current.agents.any { it.id == profile.id }
        if (!exists && current.agents.size >= MAX_AGENTS) {
            FileLogger.w(TAG, "群聊智能体数量已达上限 $MAX_AGENTS，拒绝新增")
            return@ensureLoadedAndLock profile
        }
        val agents = if (exists) {
            current.agents.map { if (it.id == profile.id) profile else it }
        } else {
            current.agents + profile
        }
        val next = current.copy(agents = agents)
        _snapshot.value = next
        persistLocked(next)
        deleteOrphanAvatar(
            current.agents.firstOrNull { it.id == profile.id }?.avatarImagePath,
            next
        )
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
        deleteOrphanAvatar(target.avatarImagePath, next)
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
            name = input.name.trim().take(MAX_NAME_CHARS),
            avatar = input.avatar.trim().take(MAX_AVATAR_CHARS),
            avatarImagePath = sanitizeAvatar(input.avatarImagePath?.take(MAX_PATH_CHARS)),
            memberIds = memberIds,
            announcement = input.announcement.trim().take(MAX_ANNOUNCEMENT_CHARS),
            rules = input.rules.trim().take(MAX_RULES_CHARS),
            files = capGroupChatFiles(input.files),
            commanderId = commanderId,
            createdAt = input.createdAt.takeIf { it > 0L } ?: now,
            updatedAt = now
        )
        val exists = current.groups.any { it.id == group.id }
        if (!exists && current.groups.size >= MAX_GROUPS) {
            FileLogger.w(TAG, "群聊数量已达上限 $MAX_GROUPS，拒绝新增")
            return@ensureLoadedAndLock group
        }
        val mergedGroup = current.groups.firstOrNull { it.id == group.id }?.let { existing ->
            group.copy(
                announcement = (if (existing.announcementUpdatedAt > group.announcementUpdatedAt) existing.announcement else group.announcement).take(MAX_ANNOUNCEMENT_CHARS),
                announcementUpdatedAt = maxOf(existing.announcementUpdatedAt, group.announcementUpdatedAt),
                files = capGroupChatFiles((existing.files + group.files).distinctBy { it.id })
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
        deleteOrphanAvatar(
            current.groups.firstOrNull { it.id == group.id }?.avatarImagePath,
            next
        )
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
        val merged = capGroupChatFiles(existing.files + files.filter { knownIds.add(it.id) })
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
            // 只删本群目录（新清洗名 + 旧原始名）内的文件：state 里的
            // path 可被篡改/恢复包污染，指向目录外一律不删。
            val roots = listOfNotNull(groupFilesDir(groupId), legacyGroupFilesDir(groupId))
            if (roots.any { isPathUnderRoot(target.path, it) }) {
                File(target.path).canonicalFile.delete()
            }
        }
        updated
    }

    fun groupFilesRoot(): File =
        File(File(context.filesDir, "hulicode"), FILES_DIR_NAME)

    /**
     * 群文件目录：安全单段 id（UUID 等）保持原始目录名，已存文件的
     * 绝对路径/containerPath 不失效；含穿越字符的 id 清洗+摘要，
     * 原始 id 直接拼路径时 `../../x` 能穿越到任意目录，删群
     * deleteRecursively 更会递归删掉目录外文件。
     */
    fun groupFilesDir(groupId: String): File =
        File(groupFilesRoot(), groupFilesDirName(groupId))

    /** 旧版原始名目录；groupId 不是单段安全名（穿越嫌疑）时返回 null，绝不碰。 */
    private fun legacyGroupFilesDir(groupId: String): File? {
        if (groupId.isBlank() || groupId == "." || groupId == ".." ||
            groupId.contains('/') || groupId.contains('\\')
        ) {
            return null
        }
        val root = groupFilesRoot().canonicalFile
        val legacy = File(root, groupId).canonicalFile
        return legacy.takeIf { it.parentFile == root }
    }

    suspend fun deleteGroup(id: String) = ensureLoadedAndLock {
        val current = _snapshot.value
        if (current.groups.none { it.id == id }) return@ensureLoadedAndLock
        deletedGroupIds += id
        // 墓碑只防迟到写入复活，保留最近若干个即可，不能随删群次数无界增长。
        while (deletedGroupIds.size > MAX_DELETED_GROUP_TOMBSTONES) {
            deletedGroupIds.remove(deletedGroupIds.first())
        }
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
        deleteOrphanAvatar(
            current.groups.firstOrNull { it.id == id }?.avatarImagePath,
            next
        )
        runCatching { groupFilesDir(id).deleteRecursively() }
        // 旧原始名目录迁移失败时可能还留着，一并清（穿越嫌疑的 id 返回 null 不碰）。
        runCatching { legacyGroupFilesDir(id)?.deleteRecursively() }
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

    /**
     * 提供商被删除时清掉群聊侧全部引用（默认模型 + 各智能体绑定模型），
     * 在同一把锁内一次落盘；返回被清理的智能体数量。
     * 此前只清默认模型，智能体仍指向已删提供商、运行时才失败。
     */
    suspend fun clearProviderReferences(providerId: String): Int = ensureLoadedAndLock {
        val current = _snapshot.value
        val affectedAgents = current.agents.count { it.providerId == providerId }
        val settingsHit = current.settings.defaultProviderId == providerId
        if (affectedAgents == 0 && !settingsHit) return@ensureLoadedAndLock 0
        val next = current.copy(
            agents = current.agents.map { agent ->
                if (agent.providerId == providerId) agent.copy(providerId = null, model = null) else agent
            },
            settings = if (settingsHit) {
                current.settings.copy(defaultProviderId = null, defaultModel = null)
            } else {
                current.settings
            }
        )
        _snapshot.value = next
        persistLocked(next)
        affectedAgents
    }

    suspend fun saveUserProfile(input: GroupChatUserProfile): GroupChatUserProfile = ensureLoadedAndLock {
        val profile = input.copy(
            name = input.name.trim().take(40),
            avatar = input.avatar.trim().ifBlank { "🙂" }.take(8),
            avatarImagePath = sanitizeAvatar(input.avatarImagePath)
        )
        val current = _snapshot.value
        val next = current.copy(userProfile = profile)
        _snapshot.value = next
        persistLocked(next)
        deleteOrphanAvatar(current.userProfile.avatarImagePath, next)
        profile
    }

    /** 头像路径只认 group_chat 目录内文件，目录外/符号链接逃逸一律清空。 */
    private fun sanitizeAvatar(path: String?): String? =
        sanitizeGroupAvatarPath(path, File(context.filesDir, DIR_NAME))

    suspend fun appendMessage(message: GroupChatMessage) = ensureLoadedAndLock {
        if (loadUnrecoverable) {
            FileLogger.e(TAG, "群聊数据损坏且不可恢复，拒绝写入消息以免覆盖原数据")
            return@ensureLoadedAndLock
        }
        val current = _snapshot.value
        if (current.groups.none { it.id == message.groupId }) return@ensureLoadedAndLock
        val capped = capGroupChatMessage(message).copy(
            senderAvatarImagePath = sanitizeAvatar(message.senderAvatarImagePath)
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
        if (loadUnrecoverable) return@ensureLoadedAndLock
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

    /**
     * 仓储锁可重入防自锁：Mutex 不可重入，持锁期间的回调/变换函数若
     * 再调用本仓储的写入方法会永久自锁（整仓写入全部挂起）。用协程
     * 上下文标记识别同协程重入，重入时直接执行（外层已持锁，仍互斥）。
     */
    private object RepoLockMarker :
        kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        object Key : kotlin.coroutines.CoroutineContext.Key<RepoLockMarker>
    }

    private suspend fun <T> ensureLoadedAndLock(block: suspend () -> T): T {
        if (kotlinx.coroutines.currentCoroutineContext()[RepoLockMarker.Key] != null) {
            return block()
        }
        ensureLoaded()
        return mutex.withLock {
            kotlinx.coroutines.withContext(RepoLockMarker) { block() }
        }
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
        // 解析失败绝不能回退默认快照后任由首次写入覆盖原文件：原群会
        // 变成孤儿、消息文件再也挂不回去（P1-13）。先逐条抢救（坏的
        // 一条不拖垮整包），抢救出的群继续走下方合并并恢复孤儿消息群；
        // 彻底救不回才回退默认快照显示，并置 loadUnrecoverable 禁止
        // 一切落盘，原文件原样保留。读取有上限，超限同样按不可恢复处理。
        val text = readTextBounded(file, MAX_STATE_BYTES)
        val parsed = if (text == null) {
            corrupted = true
            loadCorrupted = true
            loadUnrecoverable = true
            FileLogger.e(TAG, "群聊数据文件过大或读取失败，禁止写入以免覆盖原数据")
            GroupChatSnapshot(
                agents = builtins,
                groups = listOf(GroupChatBuiltins.defaultGroup(context)),
                messages = emptyMap()
            )
        } else {
            runCatching {
                json.decodeFromString(GroupChatSnapshot.serializer(), text)
            }.getOrElse { error ->
                corrupted = true
                loadCorrupted = true
                val salvaged = salvageGroupChatSnapshot(json, text)
                if (salvaged != null) {
                    FileLogger.e(
                        TAG,
                        "群聊数据解析失败，已逐条抢救 agents=${salvaged.agents.size} groups=${salvaged.groups.size}",
                        error
                    )
                    salvaged
                } else {
                    loadUnrecoverable = true
                    FileLogger.e(TAG, "群聊数据解析失败且无法抢救，禁止写入以免覆盖原数据", error)
                    GroupChatSnapshot(
                        agents = builtins,
                        groups = listOf(GroupChatBuiltins.defaultGroup(context)),
                        messages = emptyMap()
                    )
                }
            }
        }
        if (loadUnrecoverable) return@withContext parsed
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
        var normalizedGroups = parsed.groups.map { group ->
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
        if (corrupted) {
            // 抢救路径下 groups 可能缺了几条：扫描消息文件，把挂不回
            // 任何群的历史消息恢复成占位群，而不是让它们成孤儿被下一次
            // 写入彻底埋掉。正常路径不扫（删群残留文件不应复活已删群）。
            val knownIds = normalizedGroups.mapTo(HashSet()) { it.id }
            val knownFileNames = knownIds.mapTo(HashSet()) { messageFile(it).name }
            messagesDir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }
                ?.filter { it.name !in knownFileNames }
                ?.forEach { f ->
                    parseMessageLines(f).groupBy { it.groupId }.forEach { (groupId, list) ->
                        if (groupId.isNotBlank() && groupId !in knownIds &&
                            mergedMessages[groupId] == null
                        ) {
                            mergedMessages[groupId] =
                                dedupeMessagesById(list).takeLast(MAX_MESSAGES_PER_GROUP)
                        }
                    }
                }
            val memberIds = normalizedAgents.map { it.id }
            val recovered = mergedMessages.keys
                .filter { it !in knownIds }
                .map { groupId ->
                    val list = mergedMessages[groupId].orEmpty()
                    GroupChat(
                        id = groupId,
                        name = context.getString(R.string.group_chat_recovered_group_name),
                        commanderId = memberIds.firstOrNull().orEmpty(),
                        memberIds = memberIds,
                        createdAt = list.minOfOrNull { it.timestamp } ?: 0L,
                        updatedAt = list.maxOfOrNull { it.timestamp } ?: 0L
                    )
                }
            if (recovered.isNotEmpty()) {
                FileLogger.w(TAG, "群聊数据恢复：为孤儿消息重建 ${recovered.size} 个占位群")
                normalizedGroups = normalizedGroups + recovered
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
            // 旧版文件名迁移：无摘要后缀版、以及清洗未 trim 点的上一版
            // （.hidden 之类 id）。改名到新名再读，避免升级丢历史；
            // 改名失败则直接读旧文件（下次整群重写会落到新名）。
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(groupId.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }.take(12)
            val cleaned = groupId.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val legacyNames = listOf(
                cleaned.take(80) + ".jsonl",
                cleaned.take(64) + "-" + digest + ".jsonl"
            )
            val legacy = legacyNames
                .map { File(messagesDir, it) }
                .firstOrNull { it.isFile && it.path != f.path }
            if (legacy != null) {
                runCatching {
                    messagesDir.mkdirs()
                    if (!legacy.renameTo(f)) legacy.copyTo(f, overwrite = false)
                }
            }
            if (!f.isFile && legacy != null) {
                val parsedLines = parseMessageLines(legacy) { lineCount ->
                    messageFileLines[groupId] = lineCount
                }
                return dedupeMessagesById(parsedLines).takeLast(MAX_MESSAGES_PER_GROUP)
            }
        }
        if (!f.isFile) return null
        val target = f
        val parsedLines = parseMessageLines(target) { lineCount ->
            messageFileLines[groupId] = lineCount
        }
        return dedupeMessagesById(parsedLines).takeLast(MAX_MESSAGES_PER_GROUP)
    }

    /**
     * 解析 JSONL 消息文件（有界）：只读尾部 [MAX_MESSAGE_FILE_TAIL_BYTES]，
     * 超长单行跳过，坏行跳过。文件被写爆/篡改成几百 MB 时不会无界读爆内存；
     * 保留上限只有 1000 条，尾部窗口足够。截断时行数按上限计，触发压缩重写。
     */
    private fun parseMessageLines(
        target: File,
        onLineCount: (Int) -> Unit = {}
    ): List<GroupChatMessage> {
        val length = runCatching { target.length() }.getOrDefault(0L)
        val truncated = length > MAX_MESSAGE_FILE_TAIL_BYTES
        val text = runCatching {
            java.io.FileInputStream(target).use { input ->
                if (truncated) {
                    var remaining = length - MAX_MESSAGE_FILE_TAIL_BYTES
                    while (remaining > 0) {
                        val skipped = input.skip(remaining)
                        if (skipped <= 0) break
                        remaining -= skipped
                    }
                }
                readBytesBounded(input, MAX_MESSAGE_FILE_TAIL_BYTES)
                    ?.toString(Charsets.UTF_8)
            }
        }.getOrNull() ?: return emptyList()
        val lines = text.split('\n')
        // 截断读到的第一行大概率是半行，丢弃。
        val usable = if (truncated && lines.isNotEmpty()) lines.drop(1) else lines
        onLineCount(
            if (truncated) MAX_MESSAGES_PER_GROUP * MESSAGE_FILE_COMPACT_FACTOR + 1
            else usable.count { it.isNotBlank() }
        )
        return usable.mapNotNull { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_MESSAGE_LINE_CHARS) null
            else runCatching {
                json.decodeFromString(GroupChatMessage.serializer(), trimmed)
            }.getOrNull()
        }
    }

    /** 有界读文本：超限/失败返回 null，绝不无界 readText。 */
    private fun readTextBounded(target: File, maxBytes: Long): String? =
        runCatching {
            java.io.FileInputStream(target).use { input ->
                readBytesBounded(input, maxBytes)?.toString(Charsets.UTF_8)
            }
        }.getOrNull()

    private fun readBytesBounded(input: java.io.InputStream, maxBytes: Long): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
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
        if (loadUnrecoverable) {
            // 默认快照落盘会把原群覆盖成孤儿（P1-13）：宁可本次修改不
            // 落盘、重启回退，也不动原文件。
            stateDirty = true
            FileLogger.e(TAG, "群聊数据损坏且不可恢复，拒绝落盘以免覆盖原数据")
            return false
        }
        if (stateDirty) FileLogger.i(TAG, "重试此前失败的群聊状态落盘")
        // 先补写此前失败的群消息文件（用当前内存快照为准）。快照里已
        // 不存在的群（删群进行中）绝不能补写：snapshot.messages 查不到
        // 会被当成空列表把消息文件截断，state 再落盘失败回滚时历史已
        // 永久丢失（P1-11）。这类脏标记保留，删群成功后由 deleteGroup
        // 清理、失败回滚后下次写入按恢复的快照补写。
        dirtyGroupsToRetry(
            dirty = dirtyMessageGroups,
            groupIds = snapshot.groups.mapTo(HashSet()) { it.id },
            messageGroupIds = snapshot.messages.keys
        ).forEach { groupId ->
            persistMessagesLocked(groupId, snapshot.messages[groupId].orEmpty())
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
                // 写得进必须读得回：超过读取上限的 state 下次启动会被判
                // 不可恢复，宁可本次拒绝落盘保留旧文件。
                check(text.toByteArray(Charsets.UTF_8).size <= MAX_STATE_BYTES) {
                    "群聊状态超过 ${MAX_STATE_BYTES / 1024 / 1024}MB 上限，拒绝落盘"
                }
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

/**
 * groupId → 安全目录/文件名：清洗非法字符并截断，追加 id 摘要后缀。
 * 清洗+截断 alone 会让不同 id 撞名（a/b 与 a_b、超长前缀相同），
 * 原始 id 直接拼路径则可穿越（../../x）。摘要保证一群一名且不穿越。
 */
/**
 * 群文件目录名：安全单段 id 原样用（兼容已存绝对路径），其余清洗+摘要。
 * 安全 = 字母数字开头、只含字母数字/._-、无连续点、长度有限。
 */
internal fun groupFilesDirName(groupId: String): String =
    if (groupId.length in 1..128 &&
        groupId.first().isLetterOrDigit() &&
        groupId.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' } &&
        !groupId.contains("..")
    ) {
        groupId
    } else {
        safeGroupDirName(groupId)
    }

internal fun safeGroupDirName(groupId: String): String {
    val safe = groupId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(64)
        .replace(Regex("\\.{2,}"), "_").trim('.').ifBlank { "group" }
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(groupId.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }.take(12)
    return "$safe-$digest"
}

/** [path] 的规范路径是否严格位于 [root] 之内（防 ../ 穿越与符号链接外跳）。 */
internal fun isPathUnderRoot(path: String, root: File): Boolean = runCatching {
    val rootPath = root.canonicalFile.path
    val filePath = File(path).canonicalFile.path
    filePath.startsWith(rootPath + File.separator)
}.getOrDefault(false)

/**
 * 脏消息群中本次可安全补写的子集：群仍在快照 groups 或 messages 里
 * 才补写。已不在快照的群（删群进行中）补写会把消息文件截断成空，
 * state 落盘失败回滚后历史永久丢失（P1-11），必须跳过并保留脏标记。
 */
internal fun dirtyGroupsToRetry(
    dirty: Set<String>,
    groupIds: Set<String>,
    messageGroupIds: Set<String>
): List<String> = dirty.filter { it in groupIds || it in messageGroupIds }

/**
 * state.json 整包解析失败时逐条抢救：agents/groups/messages 逐元素
 * 解码，坏元素跳过，好元素保留；settings/userProfile 单独解码。
 * 一条都救不回返回 null（调用方禁止落盘覆盖原文件）。
 */
internal fun salvageGroupChatSnapshot(json: Json, text: String): GroupChatSnapshot? {
    val root = runCatching {
        json.parseToJsonElement(text) as? JsonObject
    }.getOrNull() ?: return null
    fun <T> decodeArray(key: String, decode: (kotlinx.serialization.json.JsonElement) -> T): List<T> =
        (root[key] as? JsonArray)?.mapNotNull { element ->
            runCatching { decode(element) }.getOrNull()
        }.orEmpty()
    val agents = decodeArray("agents") {
        json.decodeFromJsonElement(GroupAgentProfile.serializer(), it)
    }
    val groups = decodeArray("groups") {
        json.decodeFromJsonElement(GroupChat.serializer(), it)
    }
    val messages = (root["messages"] as? JsonObject)?.entries?.mapNotNull { (groupId, element) ->
        val list = (element as? JsonArray)?.mapNotNull { item ->
            runCatching {
                json.decodeFromJsonElement(GroupChatMessage.serializer(), item)
            }.getOrNull()
        }.orEmpty()
        if (list.isEmpty()) null else groupId to list
    }?.toMap().orEmpty()
    if (agents.isEmpty() && groups.isEmpty() && messages.isEmpty()) return null
    return GroupChatSnapshot(
        agents = agents,
        groups = groups,
        messages = messages,
        userProfile = root["userProfile"]?.let {
            runCatching {
                json.decodeFromJsonElement(GroupChatUserProfile.serializer(), it)
            }.getOrNull()
        } ?: GroupChatUserProfile(),
        settings = root["settings"]?.let {
            runCatching {
                json.decodeFromJsonElement(GroupChatSettings.serializer(), it)
            }.getOrNull()
        } ?: GroupChatSettings()
    )
}

/** 群文件字段封顶+数量封顶（512 个），防 state.json 被无界写爆到读不回。 */
internal fun capGroupChatFiles(files: List<GroupChatFile>): List<GroupChatFile> =
    files.take(512).map { file ->
        file.copy(
            name = file.name.take(256),
            path = file.path.take(4_096),
            containerPath = file.containerPath.take(4_096),
            mimeType = file.mimeType.take(128),
            uploadedBy = file.uploadedBy.take(80)
        )
    }

/** 消息全部文本字段封顶，保证单行 JSON 不超过加载单行上限（1M 字符）。 */
internal fun capGroupChatMessage(message: GroupChatMessage): GroupChatMessage =
    message.copy(
        senderName = message.senderName.take(80),
        senderAvatar = message.senderAvatar.take(16),
        senderAvatarImagePath = message.senderAvatarImagePath?.take(4_096),
        content = message.content.take(64 * 1024),
        reasoning = message.reasoning?.take(64 * 1024),
        mentions = message.mentions.distinct().take(256)
    )
