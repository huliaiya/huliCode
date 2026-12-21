package com.hulicode.feature.groupchat.presentation

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hulicode.R
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.repository.AIProviderRepository
import com.hulicode.feature.agent.domain.skill.SkillRepository
import com.hulicode.feature.groupchat.data.GroupChatRepository
import com.hulicode.feature.groupchat.domain.GroupAgentProfile
import com.hulicode.feature.groupchat.domain.GroupChat
import com.hulicode.feature.groupchat.domain.GroupChatCoordinator
import com.hulicode.feature.groupchat.domain.GroupChatMessage
import com.hulicode.feature.groupchat.domain.GroupChatSnapshot
import com.hulicode.feature.groupchat.domain.GroupChatUserProfile
import com.hulicode.feature.groupchat.domain.LOCAL_USER_SENDER_ID
import com.hulicode.feature.groupchat.domain.GroupMessageRole
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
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

    private suspend fun appendJoinIntro(group: GroupChat, agent: GroupAgentProfile) {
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
        val content = context.getString(
            R.string.group_chat_join_intro,
            agent.name,
            parts.filter { it.isNotBlank() }.joinToString(" ")
        )
        repository.appendMessage(
            GroupChatMessage(
                id = UUID.randomUUID().toString(),
                groupId = group.id,
                role = GroupMessageRole.AGENT,
                senderId = agent.id,
                senderName = agent.name,
                senderAvatar = agent.avatar,
                senderAvatarImagePath = agent.avatarImagePath,
                senderColorArgb = agent.colorArgb,
                content = content,
                timestamp = System.currentTimeMillis()
            )
        )
    }

    fun deleteGroup(id: String) {
        viewModelScope.launch {
            repository.deleteGroup(id)
            if (_selectedGroupId.value == id) _selectedGroupId.value = null
        }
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
}
