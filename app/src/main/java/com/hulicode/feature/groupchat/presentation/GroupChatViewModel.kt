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
import com.hulicode.feature.groupchat.domain.GroupAgentRunEvent
import com.hulicode.feature.groupchat.domain.GroupChat
import com.hulicode.feature.groupchat.domain.GroupChatEngine
import com.hulicode.feature.groupchat.domain.GroupChatMentions
import com.hulicode.feature.groupchat.domain.GroupChatMessage
import com.hulicode.feature.groupchat.domain.GroupChatSnapshot
import com.hulicode.feature.groupchat.domain.GroupMessageRole
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
        val userMessage = GroupChatMessage(
            id = UUID.randomUUID().toString(),
            groupId = group.id,
            role = GroupMessageRole.USER,
            senderName = context.getString(R.string.group_chat_you),
            content = text,
            timestamp = System.currentTimeMillis()
        )
        _busy.value = true
        runJob = viewModelScope.launch {
            try {
                repository.appendMessage(userMessage)
                handleUserMessage(group, members, text)
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    repository.appendMessage(
                        systemMessage(group.id, context.getString(R.string.group_chat_stopped))
                    )
                }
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

    private suspend fun handleUserMessage(
        group: GroupChat,
        members: List<GroupAgentProfile>,
        text: String
    ) {
        val mention = GroupChatMentions.parse(text, members)
        val commander = members.firstOrNull { it.id == group.commanderId } ?: members.firstOrNull()
        val explicit = mention.memberIds.mapNotNull { id -> members.firstOrNull { it.id == id } }

        when {
            mention.all -> {
                members.forEach { member ->
                    val transcript = currentMessages(group.id)
                    val task = buildString {
                        appendLine("用户在群里 @全体 发言：")
                        appendLine(text)
                        appendLine()
                        appendLine("请作为「${member.name}」直接给出你的专业回复。")
                    }
                    runOne(group, member, members, transcript, task)
                }
            }

            explicit.isNotEmpty() && explicit.any { it.id != commander?.id } -> {
                explicit.forEach { member ->
                    val transcript = currentMessages(group.id)
                    val task = buildString {
                        appendLine("用户在群里 @了你：")
                        appendLine(text)
                        appendLine()
                        appendLine("请作为「${member.name}」回复。")
                    }
                    runOne(group, member, members, transcript, task)
                }
            }

            else -> {
                val cmd = commander ?: members.first()
                val dispatchTask = buildString {
                    appendLine("你是本群指挥官。用户刚刚在群里说：")
                    appendLine(text)
                    appendLine()
                    appendLine("请判断是否需要派发：")
                    appendLine("- 如果需要成员协作，请在回复中使用 @成员名 给对应成员分配具体任务，可一次点名多个成员；")
                    appendLine("- 如果不需要派发，直接给用户最终答复；")
                    appendLine("- 不要替成员编造回复。可派发成员：")
                    members.filter { it.id != cmd.id }.forEach { member ->
                        appendLine("- ${member.name}：${member.description.ifBlank { "群成员" }}")
                    }
                }
                val commanderReply = runOne(
                    group, cmd, members, currentMessages(group.id), dispatchTask
                ) ?: return
                val dispatchMentions = GroupChatMentions.parse(commanderReply.content, members)
                val targets = if (dispatchMentions.all) {
                    members.filter { it.id != cmd.id }
                } else {
                    dispatchMentions.memberIds
                        .mapNotNull { id -> members.firstOrNull { it.id == id } }
                        .filter { it.id != cmd.id }
                }
                if (targets.isEmpty()) return
                targets.forEach { member ->
                    val transcript = currentMessages(group.id)
                    val task = buildString {
                        appendLine("用户原始需求：")
                        appendLine(text)
                        appendLine()
                        appendLine("指挥官 ${cmd.name} 的派发：")
                        appendLine(commanderReply.content)
                        appendLine()
                        appendLine("请你作为「${member.name}」完成分配给你的部分，直接输出给群里的结论。")
                    }
                    runOne(group, member, members, transcript, task)
                }
                val synthesisTask = "成员们已完成你派发的任务。请根据群聊记录汇总成给用户的最终答复，合并要点、分歧和下一步；不要编造成员未说过的内容。"
                runOne(group, cmd, members, currentMessages(group.id), synthesisTask)
            }
        }
    }

    private suspend fun runOne(
        group: GroupChat,
        agent: GroupAgentProfile,
        members: List<GroupAgentProfile>,
        transcript: List<GroupChatMessage>,
        task: String
    ): GroupChatMessage? {
        _streaming.update { current ->
            current + (agent.id to GroupAgentStreamingState(
                agentId = agent.id,
                name = agent.name,
                avatar = agent.avatar,
                colorArgb = agent.colorArgb
            ))
        }
        var content = ""
        var reasoning = ""
        var error: String? = null
        try {
            engine.runAgent(group, agent, members, transcript, task).collect { event ->
                when (event) {
                    is GroupAgentRunEvent.Delta -> {
                        content = event.content
                        reasoning = event.reasoning
                        updateStreaming(agent.id) {
                            it.copy(content = content, reasoning = reasoning, activity = null)
                        }
                    }
                    is GroupAgentRunEvent.Activity -> {
                        updateStreaming(agent.id) { it.copy(activity = event.toolName) }
                    }
                    is GroupAgentRunEvent.Finished -> {
                        content = event.content
                        reasoning = event.reasoning
                        updateStreaming(agent.id) {
                            it.copy(content = content, reasoning = reasoning, activity = null)
                        }
                    }
                    is GroupAgentRunEvent.Failed -> error = event.error
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
        } finally {
            _streaming.update { it - agent.id }
        }
        if (error != null) {
            repository.appendMessage(
                systemMessage(
                    group.id,
                    context.getString(R.string.group_chat_reply_failed, agent.name, error)
                )
            )
            return null
        }
        val finalContent = content.trim()
        if (finalContent.isEmpty()) return null
        val message = GroupChatMessage(
            id = UUID.randomUUID().toString(),
            groupId = group.id,
            role = GroupMessageRole.AGENT,
            senderId = agent.id,
            senderName = agent.name,
            senderAvatar = agent.avatar,
            senderColorArgb = agent.colorArgb,
            content = finalContent,
            reasoning = reasoning.trim().takeIf { it.isNotEmpty() },
            timestamp = System.currentTimeMillis()
        )
        repository.appendMessage(message)
        return message
    }

    private fun updateStreaming(
        agentId: String,
        transform: (GroupAgentStreamingState) -> GroupAgentStreamingState
    ) {
        _streaming.update { current ->
            val existing = current[agentId] ?: return@update current
            current + (agentId to transform(existing))
        }
    }

    private fun currentMessages(groupId: String): List<GroupChatMessage> =
        repository.snapshot.value.messages[groupId].orEmpty()

    private fun systemMessage(groupId: String, content: String): GroupChatMessage = GroupChatMessage(
        id = UUID.randomUUID().toString(),
        groupId = groupId,
        role = GroupMessageRole.SYSTEM,
        senderName = context.getString(R.string.group_chat_system),
        content = content,
        timestamp = System.currentTimeMillis()
    )
}
