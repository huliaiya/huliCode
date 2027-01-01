package com.hulicode.feature.groupchat.presentation

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hulicode.R
import com.hulicode.core.util.runCatchingNonFatal
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.repository.AIProviderRepository
import com.hulicode.feature.agent.domain.skill.SkillRepository
import com.hulicode.feature.groupchat.data.GroupChatRepository
import com.hulicode.feature.groupchat.domain.GroupAgentProfile
import com.hulicode.feature.groupchat.domain.GroupChat
import com.hulicode.feature.groupchat.domain.GroupChatFile
import com.hulicode.feature.groupchat.presentation.GroupChatRunManager
import com.hulicode.feature.groupchat.domain.GroupChatSettings
import com.hulicode.feature.groupchat.domain.GroupChatSnapshot
import com.hulicode.feature.groupchat.domain.GroupChatUserProfile
import com.hulicode.feature.groupchat.domain.LOCAL_USER_SENDER_ID
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class GroupAgentStreamingState(
    val groupId: String = "",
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
    private val runManager: GroupChatRunManager,
    private val skillRepository: SkillRepository,
    private val aiProviderRepository: AIProviderRepository,
    @param:ApplicationContext private val context: Context
) : ViewModel() {

    val snapshot: StateFlow<GroupChatSnapshot> = repository.snapshot

    private val _selectedGroupId = MutableStateFlow<String?>(null)
    val selectedGroupId: StateFlow<String?> = _selectedGroupId.asStateFlow()

    private val _inputText = MutableStateFlow("")
    val inputText: StateFlow<String> = _inputText.asStateFlow()

    // 运行态挂在进程级 GroupChatRunManager 上，界面退出后运行继续，回来自动接上。
    val streaming: StateFlow<Map<String, GroupAgentStreamingState>> = runManager.streaming

    val busy: StateFlow<Boolean> = runManager.busy
    val queuedCount: StateFlow<Int> = runManager.queuedCount
    val busyGroups: StateFlow<Set<String>> = runManager.busyGroups
    val queuedByGroup: StateFlow<Map<String, Int>> = runManager.queuedByGroup

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _skills = MutableStateFlow<List<GroupSkillOption>>(emptyList())
    val skills: StateFlow<List<GroupSkillOption>> = _skills.asStateFlow()

    private val _providers = MutableStateFlow<List<AIProviderConfig>>(emptyList())
    val providers: StateFlow<List<AIProviderConfig>> = _providers.asStateFlow()

    init {
        viewModelScope.launch {
            repository.ensureLoaded()
            loadSkills()
            loadProviders()
        }
        // 运行期间的错误在界面不在时暂存在 RunManager 里，回来后补发 Toast。
        viewModelScope.launch {
            runManager.message.collect { text ->
                if (text != null) {
                    _message.value = text
                    runManager.clearMessage()
                }
            }
        }
    }

    private val drafts = mutableMapOf<String, String>()

    fun selectGroup(id: String?) {
        _selectedGroupId.value?.let { drafts[it] = _inputText.value }
        _selectedGroupId.value = id
        _inputText.value = id?.let { drafts[it].orEmpty() }.orEmpty()
    }

    fun updateInput(text: String) {
        _inputText.value = text
        _selectedGroupId.value?.let { drafts[it] = text }
    }

    fun appendMention(name: String) {
        val current = _inputText.value
        val token = "@$name "
        // 已 @ 过同一成员/@全体 不重复插入：连点 chip 会堆出「@全体 @全体」，
        // 派发解析虽能容错，输入框观感与指挥官派发判断都受影响。
        if (current.contains("@$name ") || current.endsWith("@$name")) return
        val atIndex = current.lastIndexOf('@')
        val partial = if (atIndex >= 0) current.substring(atIndex + 1) else null
        _inputText.value = when {
            // 输入 @ 片段后点选成员：替换片段而不是再追加一个 @。
            partial != null && !partial.contains(' ') && !partial.contains('\n') &&
                (atIndex == 0 || current[atIndex - 1] == ' ' || current[atIndex - 1] == '\n') ->
                current.substring(0, atIndex) + token
            current.isBlank() || current.endsWith(" ") || current.endsWith("\n") -> current + token
            else -> "$current $token"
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
            runCatchingNonFatal { aiProviderRepository.getAllProviders().first() }.getOrDefault(emptyList())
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
            // 仓储在数量达上限时拒绝新增但仍返回入参对象：回读快照确认
            // 真的落盘才回调成功，否则编辑器会假报保存并关闭、内容丢失。
            if (snapshot.value.agents.none { it.id == saved.id }) {
                _message.value = context.getString(R.string.group_chat_agent_limit)
                return@launch
            }
            onSaved(saved)
        }
    }

    fun deleteAgent(id: String) {
        viewModelScope.launch { repository.deleteAgent(id) }
    }

    fun saveSettings(settings: GroupChatSettings) {
        viewModelScope.launch { repository.saveSettings(settings) }
    }

    fun updateSettings(transform: (GroupChatSettings) -> GroupChatSettings) {
        viewModelScope.launch { repository.updateSettings(transform) }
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
            // 同 saveAgent：达上限被拒时不选中不存在的群、不回调成功。
            if (snapshot.value.groups.none { it.id == saved.id }) {
                _message.value = context.getString(R.string.group_chat_group_limit)
                return@launch
            }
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
                agents[id]?.let { runManager.generateJoinIntro(saved, it) }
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
            runManager.generateJoinIntro(saved, agent)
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

    fun deleteGroup(id: String) {
        // 先清选中与草稿再删：删最后一个群时快照 groups 变空，界面层
        // 靠 groups 非空才清残留的兜底不会触发，selectedGroupId 会
        // 残留指向已删群（详情态/输入草稿都挂在它上面）。
        if (_selectedGroupId.value == id) {
            _selectedGroupId.value = null
            _inputText.value = ""
        }
        drafts.remove(id)
        viewModelScope.launch {
            runManager.deleteGroup(id)
            if (_selectedGroupId.value == id) _selectedGroupId.value = null
        }
    }

    fun updateGroupAnnouncement(groupId: String, announcement: String, onDone: () -> Unit = {}) {
        // 公告进同一队列，忙碌时排队处理，不拒绝。
        runManager.updateAnnouncement(groupId, announcement, onDone)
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
        // 有界拷贝：超限立即停，不先把几 GB 写满磁盘再靠事后检查删除。
        val copied = runCatching {
            resolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_GROUP_FILE_BYTES) return@use -1L
                        output.write(buffer, 0, read)
                    }
                    total
                }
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
            // 目录名已清洗+摘要（防 groupId 穿越），containerPath 必须与实际目录一致。
            containerPath = "~/.hulicode/group_chat_files/${dir.name}/${target.name}",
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
        if (text.isEmpty()) return // 运行中也可发送，RunManager 排队顺序处理
        val groupId = _selectedGroupId.value ?: return
        val snap = snapshot.value
        val group = snap.groups.firstOrNull { it.id == groupId } ?: return
        val members = group.memberIds.mapNotNull { id -> snap.agents.firstOrNull { it.id == id } }
        if (members.isEmpty()) {
            _message.value = context.getString(R.string.group_chat_no_members)
            return
        }
        _inputText.value = ""
        drafts.remove(group.id)
        runManager.sendUserMessage(
            groupId = group.id,
            text = text,
            senderName = snap.userProfile.name.ifBlank { context.getString(R.string.group_chat_you) },
            senderId = LOCAL_USER_SENDER_ID
        )
    }

    fun stop() {
        val groupId = _selectedGroupId.value
        if (groupId != null) runManager.stop(groupId) else runManager.stop()
    }

    private companion object {
        const val MAX_GROUP_FILE_BYTES = 100L * 1024 * 1024
    }
}
