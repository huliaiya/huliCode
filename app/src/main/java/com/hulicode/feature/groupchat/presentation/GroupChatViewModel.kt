package com.hulicode.feature.groupchat.presentation

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hulicode.R
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.repository.AIProviderRepository
import com.hulicode.feature.agent.domain.skill.SkillRepository
import com.hulicode.feature.groupchat.data.GroupChatRepository
import com.hulicode.feature.groupchat.domain.GroupAgentProfile
import com.hulicode.feature.groupchat.domain.GroupChat
import com.hulicode.feature.groupchat.domain.GroupChatFile
import com.hulicode.feature.groupchat.domain.GroupChatCoordinator
import com.hulicode.feature.groupchat.domain.GroupChatEngine
import com.hulicode.feature.groupchat.domain.GroupAgentRunEvent
import com.hulicode.feature.groupchat.domain.GroupChatMessage
import com.hulicode.feature.groupchat.domain.GroupChatSnapshot
import com.hulicode.feature.groupchat.domain.GroupChatUserProfile
import com.hulicode.feature.groupchat.domain.LOCAL_USER_SENDER_ID
import com.hulicode.feature.groupchat.domain.GroupMessageRole
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

data class GroupAgentStreamingState(
    val agentId: String,
    val name: String,
    val avatar: String,
    val avatarImagePath: String? = null,
    val colorArgb: Int,
    val content: String = "",
    val reasoning: String = "",
    val activity: String? = null
)

data class GroupSkillOption(
    val name: String,
    val description: String
)

@HiltViewModel
class GroupChatViewModel @Inject constructor(
    private val repository: GroupChatRepository,
    private val coordinator: GroupChatCoordinator,
    private val engine: GroupChatEngine,
    private val skillRepository: SkillRepository,
    private val aiProviderRepository: AIProviderRepository,
    @param:ApplicationContext private val context: Context
) : ViewModel() {

    val snapshot: StateFlow<GroupChatSnapshot> = repository.snapshot

    private val _selectedGroupId = MutableStateFlow<String?>(null)
    val selectedGroupId: StateFlow<String?> = _selectedGroupId.asStateFlow()

    private val _inputText = MutableStateFlow("")
    val inputText: StateFlow<String> = _inputText.asStateFlow()

    private val _streaming = MutableStateFlow<Map<String, GroupAgentStreamingState>>(emptyMap())
    val streaming: StateFlow<Map<String, GroupAgentStreamingState>> = _streaming.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _skills = MutableStateFlow<List<GroupSkillOption>>(emptyList())
    val skills: StateFlow<List<GroupSkillOption>> = _skills.asStateFlow()

    private val _providers = MutableStateFlow<List<AIProviderConfig>>(emptyList())
    val providers: StateFlow<List<AIProviderConfig>> = _providers.asStateFlow()

    private var runJob: Job? = null

    init {
        viewModelScope.launch {
            repository.ensureLoaded()
            loadSkills()
            loadProviders()
        }
    }

    fun selectGroup(id: String?) {
        _selectedGroupId.value = id
        if (id == null) _inputText.value = ""
    }

    fun updateInput(text: String) {
        _inputText.value = text
    }

    fun appendMention(name: String) {
        val current = _inputText.value
        val token = "@$name "
        _inputText.value = if (current.isBlank() || current.endsWith(" ") || current.endsWith("\n")) {
            current + token
        } else {
            "$current $token"
        }
    }

    fun clearMessage() {
        _message.value = null
    }

    fun refreshSkills() {
        viewModelScope.launch { loadSkills() }
    }

    fun refreshProviders() {
        viewModelScope.launch { loadProviders() }
    }

    private suspend fun loadProviders() {
        _providers.value = withContext(Dispatchers.IO) {
            runCatching { aiProviderRepository.getAllProviders().first() }.getOrDefault(emptyList())
        }
    }

    private suspend fun loadSkills() {
        val options = withContext(Dispatchers.IO) {
            runCatching {
                skillRepository.listAllSkills().map { entry ->
                    GroupSkillOption(entry.skill.name, entry.skill.description)
                }
            }.getOrDefault(emptyList())
        }
        _skills.value = options
    }

    fun saveAgent(profile: GroupAgentProfile, onSaved: (GroupAgentProfile) -> Unit = {}) {
        viewModelScope.launch {
            val saved = repository.saveAgent(profile)
            onSaved(saved)
        }
    }

    fun deleteAgent(id: String) {
        viewModelScope.launch { repository.deleteAgent(id) }
    }

    fun saveUserProfile(profile: GroupChatUserProfile, onSaved: (GroupChatUserProfile) -> Unit = {}) {
        viewModelScope.launch {
            val saved = repository.saveUserProfile(profile)
            onSaved(saved)
        }
    }

    fun saveGroup(group: GroupChat, onSaved: (GroupChat) -> Unit = {}) {
        viewModelScope.launch {
            if (group.name.isBlank()) {
                _message.value = context.getString(R.string.group_chat_group_name)
                return@launch
            }
            if (group.memberIds.isEmpty()) {
                _message.value = context.getString(R.string.group_chat_no_members)
                return@launch
            }
            val previous = snapshot.value.groups.firstOrNull { it.id == group.id }
            val saved = repository.saveGroup(group)
            _selectedGroupId.value = saved.id
            onSaved(saved)
            val addedIds = if (previous == null) {
                saved.memberIds
            } else {
                val previousMembers = previous.memberIds.toSet()
                saved.memberIds.filterNot { it in previousMembers }
            }
            val agents = snapshot.value.agents.associateBy { it.id }
            addedIds.forEach { id ->
                agents[id]?.let { appendJoinIntro(saved, it) }
            }
        }
    }

    fun addMemberToGroup(groupId: String, agentId: String) {
        viewModelScope.launch {
            val snap = snapshot.value
            val group = snap.groups.firstOrNull { it.id == groupId } ?: return@launch
            if (agentId in group.memberIds) return@launch
            val agent = snap.agents.firstOrNull { it.id == agentId } ?: return@launch
            val saved = repository.saveGroup(group.copy(memberIds = group.memberIds + agentId))
            appendJoinIntro(saved, agent)
        }
    }

    fun setGroupCommander(groupId: String, agentId: String) {
        viewModelScope.launch {
            val group = snapshot.value.groups.firstOrNull { it.id == groupId } ?: return@launch
            if (agentId !in group.memberIds) return@launch
            repository.saveGroup(group.copy(commanderId = agentId))
        }
    }

    fun removeMemberFromGroup(groupId: String, agentId: String) {
        viewModelScope.launch {
            val group = snapshot.value.groups.firstOrNull { it.id == groupId } ?: return@launch
            val nextMembers = group.memberIds.filterNot { it == agentId }
            if (nextMembers.isEmpty()) {
                _message.value = context.getString(R.string.group_chat_no_members)
                return@launch
            }
            val nextCommander = if (group.commanderId == agentId) nextMembers.first() else group.commanderId
            repository.saveGroup(group.copy(memberIds = nextMembers, commanderId = nextCommander))
        }
    }

    private suspend fun appendJoinIntro(group: GroupChat, agent: GroupAgentProfile) {
        // 一次性占位：模型生成期间 UI 先显示正在介绍，避免进群后长时间无消息。
        val messageId = UUID.randomUUID().toString()
        val placeholder = GroupChatMessage(
            id = messageId,
            groupId = group.id,
            role = GroupMessageRole.AGENT,
            senderId = agent.id,
            senderName = agent.name,
            senderAvatar = agent.avatar,
            senderAvatarImagePath = agent.avatarImagePath,
            senderColorArgb = agent.colorArgb,
            content = context.getString(R.string.group_chat_join_intro_generating),
            timestamp = System.currentTimeMillis()
        )
        repository.appendMessage(placeholder)
        val content = generateJoinIntro(group, agent) ?: buildFallbackJoinIntro(group, agent)
        repository.updateMessageContent(messageId, content)
    }

    /** 用该智能体配置的模型生成进群自我介绍；失败或超时回退固定模板，不阻塞群聊操作。 */
    private suspend fun generateJoinIntro(group: GroupChat, agent: GroupAgentProfile): String? {
        val plainPrompt = buildFallbackJoinIntro(group, agent).replace("\n", " ")
        val task = buildString {
            appendLine("你刚加入 HuliCode AI 群聊「${group.name}」。")
            appendLine("请用第一人称、以「${agent.name}」的身份写一段简短的进群自我介绍（1~3 句话，中文，自然语言，不要 Markdown 标题/列表，不要重复角色设定全文）。")
            appendLine("必须包含以下事实要点，但不要生硬照抄：${plainPrompt}")
            append("只输出介绍正文，不要加引号或前缀。")
        }
        return runCatching {
            withTimeoutOrNull(JOIN_INTRO_TIMEOUT_MS) {
                val events = engine.runAgent(
                    group = group,
                    profile = agent,
                    members = listOf(agent),
                    transcript = emptyList(),
                    task = task
                )
                var content = ""
                var failed = false
                events.collect { event ->
                    when (event) {
                        is GroupAgentRunEvent.Delta -> content = event.content
                        is GroupAgentRunEvent.Finished -> content = event.content
                        is GroupAgentRunEvent.Failed -> failed = true
                        else -> Unit
                    }
                }
                if (failed) null else content.trim().takeIf { it.isNotEmpty() }?.take(MAX_JOIN_INTRO_CHARS)
            }
        }.getOrNull()
    }

    /** 模型不可用时的固定模板，信息内容与原来一致。 */
    private fun buildFallbackJoinIntro(group: GroupChat, agent: GroupAgentProfile): String {
        val description = agent.description.ifBlank {
            context.getString(R.string.group_chat_join_intro_desc_fallback)
        }
        val parts = mutableListOf(description)
        if (agent.id == group.commanderId) {
            parts += context.getString(R.string.group_chat_join_intro_commander)
        }
        if (agent.skills.isNotEmpty()) {
            val separator = context.getString(R.string.common_list_separator)
            parts += context.getString(
                R.string.group_chat_join_intro_skills,
                agent.skills.joinToString(separator)
            )
        }
        return context.getString(
            R.string.group_chat_join_intro,
            agent.name,
            parts.filter { it.isNotBlank() }.joinToString(" ")
        )
    }


    fun deleteGroup(id: String) {
        viewModelScope.launch {
            repository.deleteGroup(id)
            if (_selectedGroupId.value == id) _selectedGroupId.value = null
        }
    }

    fun updateGroupAnnouncement(groupId: String, announcement: String, onDone: () -> Unit = {}) {
        if (_busy.value) {
            _message.value = context.getString(R.string.group_chat_busy)
            return
        }
        _busy.value = true
        runJob = viewModelScope.launch {
            try {
                coordinator.updateAnnouncement(
                    groupId = groupId,
                    announcement = announcement,
                    onStreaming = { agent, content, reasoning, activity ->
                        _streaming.update { current ->
                            current + (agent.id to GroupAgentStreamingState(
                                agentId = agent.id,
                                name = agent.name,
                                avatar = agent.avatar,
                                avatarImagePath = agent.avatarImagePath,
                                colorArgb = agent.colorArgb,
                                content = content,
                                reasoning = reasoning,
                                activity = activity
                            ))
                        }
                    },
                    onStreamingEnd = { agentId -> _streaming.update { it - agentId } }
                )
                onDone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _message.value = e.message ?: context.getString(R.string.group_chat_send_failed)
            } finally {
                _streaming.value = emptyMap()
                _busy.value = false
            }
        }
    }

    fun importGroupFiles(groupId: String, uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val uploader = snapshot.value.userProfile.name.ifBlank { context.getString(R.string.group_chat_you) }
            val saved = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri -> saveGroupFile(groupId, uri, uploader) }
            }
            if (saved.isNotEmpty()) repository.addFiles(groupId, saved)
            if (saved.size < uris.size) _message.value = context.getString(R.string.group_chat_file_upload_failed)
        }
    }

    private fun saveGroupFile(groupId: String, uri: Uri, uploader: String): GroupChatFile? {
        val resolver = context.contentResolver
        val displayName = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: "file"
        val safeName = displayName.replace(Regex("[\\/:*?\"<>|]"), "_").take(80).ifBlank { "file" }
        val dir = repository.groupFilesDir(groupId).apply { mkdirs() }
        val target = File(dir, "${UUID.randomUUID().toString().take(8)}_$safeName")
        val copied = runCatching {
            resolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            } ?: return@runCatching -1L
        }.getOrDefault(-1L)
        if (copied <= 0L || copied > MAX_GROUP_FILE_BYTES) {
            runCatching { target.delete() }
            return null
        }
        return GroupChatFile(
            id = UUID.randomUUID().toString(),
            name = displayName.take(120),
            path = target.absolutePath,
            containerPath = "~/.hulicode/group_chat_files/$groupId/${target.name}",
            size = copied,
            mimeType = resolver.getType(uri).orEmpty(),
            uploadedBy = uploader,
            uploadedAt = System.currentTimeMillis()
        )
    }

    fun removeGroupFile(groupId: String, fileId: String) {
        viewModelScope.launch { repository.removeFile(groupId, fileId) }
    }

    fun sendMessage() {
        val text = _inputText.value.trim()
        if (text.isEmpty() || _busy.value) return
        val groupId = _selectedGroupId.value ?: return
        val snap = snapshot.value
        val group = snap.groups.firstOrNull { it.id == groupId } ?: return
        val members = group.memberIds.mapNotNull { id -> snap.agents.firstOrNull { it.id == id } }
        if (members.isEmpty()) {
            _message.value = context.getString(R.string.group_chat_no_members)
            return
        }
        _inputText.value = ""
        _busy.value = true
        runJob = viewModelScope.launch {
            try {
                coordinator.processUserMessage(
                    groupId = group.id,
                    text = text,
                    senderName = snap.userProfile.name.ifBlank { context.getString(R.string.group_chat_you) },
                    senderId = LOCAL_USER_SENDER_ID,
                    onStreaming = { agent, content, reasoning, activity ->
                        _streaming.update { current ->
                            current + (agent.id to GroupAgentStreamingState(
                                agentId = agent.id,
                                name = agent.name,
                                avatar = agent.avatar,
                                avatarImagePath = agent.avatarImagePath,
                                colorArgb = agent.colorArgb,
                                content = content,
                                reasoning = reasoning,
                                activity = activity
                            ))
                        }
                    },
                    onStreamingEnd = { agentId -> _streaming.update { it - agentId } }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _message.value = e.message ?: context.getString(R.string.group_chat_send_failed)
            } finally {
                _streaming.value = emptyMap()
                _busy.value = false
            }
        }
    }

    fun stop() {
        runJob?.cancel()
    }

    private companion object {
        const val MAX_GROUP_FILE_BYTES = 100L * 1024 * 1024
        const val JOIN_INTRO_TIMEOUT_MS = 30_000L
        const val MAX_JOIN_INTRO_CHARS = 400
    }
}
