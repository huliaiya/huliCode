package com.hulicode.feature.groupchat.presentation

import android.content.Context
import com.hulicode.R
import com.hulicode.feature.groupchat.data.GroupChatRepository
import com.hulicode.feature.groupchat.domain.GroupAgentProfile
import com.hulicode.feature.groupchat.domain.GroupAgentRunEvent
import com.hulicode.feature.groupchat.domain.GroupChat
import com.hulicode.feature.groupchat.domain.GroupChatCoordinator
import com.hulicode.feature.groupchat.domain.GroupChatEngine
import com.hulicode.feature.groupchat.domain.GroupChatMessage
import com.hulicode.feature.groupchat.domain.GroupMessageRole
import com.hulicode.feature.groupchat.domain.effectiveModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 进程级群聊运行器：对话轮、群公告轮与进群介绍的生成协程都挂在本类的应用级 scope 上
 * （与 AgentRunManager 同模式），不随群聊界面的 ViewModel 销毁而取消。用户退出群聊界面后
 * 运行继续，消息照常经 GroupChatRepository 落盘；回到界面时重新收集 busy / streaming /
 * snapshot 即可接上进行中的进度与期间产生的消息。
 *
 * 群聊引擎只注册只读自动放行工具（GroupChatEngine.SAFE_TOOLS），运行中不会等待用户授权；
 * 若未来引入需授权的工具，ToolPermissionManager.awaitApproval 会挂起协程等待用户回来处理，
 * 后续消息在 coordinator 的群锁上排队，整轮受 coordinator 的超时上限兜底，不会无人值守死锁。
 */
@Singleton
class GroupChatRunManager @Inject constructor(
    private val repository: GroupChatRepository,
    private val coordinator: GroupChatCoordinator,
    private val engine: GroupChatEngine,
    @param:ApplicationContext private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _streaming = MutableStateFlow<Map<String, GroupAgentStreamingState>>(emptyMap())
    val streaming: StateFlow<Map<String, GroupAgentStreamingState>> = _streaming.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** 运行中继续发送的消息排队数（不含正在处理的一轮）。 */
    private val _queuedCount = MutableStateFlow(0)
    val queuedCount: StateFlow<Int> = _queuedCount.asStateFlow()

    private data class PendingMessage(
        val groupId: String,
        val text: String,
        val senderName: String,
        val senderId: String?
    )

    private val queueLock = Any()
    private val pendingQueue = ArrayDeque<PendingMessage>()

    /** 运行期错误提示；界面不在时暂存，界面回来后由 ViewModel 转为 Toast 并清除。 */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    /** 当前运行任务（顺序处理排队消息）；[stop] 据此取消并清空排队。 */
    @Volatile
    private var activeJob: Job? = null

    fun clearMessage() {
        _message.value = null
    }

    /**
     * 发起一轮群聊对话；处理在应用级 scope 上进行，界面退出不影响。
     * 运行中继续发送（含 @其他成员/@全体）不拒绝：消息排队，当前轮结束后按顺序处理，
     * 发送键因此不必让位给停止键。
     */
    fun sendUserMessage(groupId: String, text: String, senderName: String, senderId: String?) {
        synchronized(queueLock) {
            pendingQueue.addLast(PendingMessage(groupId, text, senderName, senderId))
            _queuedCount.value = (pendingQueue.size - 1).coerceAtLeast(0)
            if (activeJob?.isActive == true) return
            activeJob = scope.launch { drainQueue() }
        }
    }

    private suspend fun drainQueue() {
        while (true) {
            val next = synchronized(queueLock) {
                val head = pendingQueue.firstOrNull()
                if (head != null) {
                    pendingQueue.removeFirst()
                    _queuedCount.value = pendingQueue.size
                }
                if (head == null) activeJob = null
                head
            } ?: return
            runTurn {
                coordinator.processUserMessage(
                    groupId = next.groupId,
                    text = next.text,
                    senderName = next.senderName,
                    senderId = next.senderId,
                    onStreaming = ::updateStreaming,
                    onStreamingEnd = ::endStreaming
                )
            }
        }
    }

    /** 发布/清空群公告并让成员依次确认；[onDone] 在成功完成后回调（用于关闭编辑弹层）。 */
    fun updateAnnouncement(groupId: String, announcement: String, onDone: () -> Unit = {}) {
        activeJob = scope.launch {
            runTurn {
                coordinator.updateAnnouncement(
                    groupId = groupId,
                    announcement = announcement,
                    onStreaming = ::updateStreaming,
                    onStreamingEnd = ::endStreaming
                )
                onDone()
            }
            drainQueue()
        }
    }

    /** 停止当前轮并清空排队消息，避免停下后排队消息又自动跑起来。 */
    fun stop() {
        synchronized(queueLock) {
            pendingQueue.clear()
            _queuedCount.value = 0
        }
        activeJob?.cancel()
    }

    /** 进群自我介绍：占位消息先行，模型生成回填；应用级 scope 上执行，离开界面不中断。 */
    fun generateJoinIntro(group: GroupChat, agent: GroupAgentProfile) {
        if (!agent.enabled) return
        scope.launch {
            // 一次性占位：模型生成期间 UI 先显示正在介绍，避免进群后长时间无消息。
            val placeholder = GroupChatMessage(
                id = UUID.randomUUID().toString(),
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
            val content = generateJoinIntroContent(group, agent)
                ?: buildFallbackJoinIntro(group, agent)
            repository.updateMessageContent(placeholder.id, content)
        }
    }

    /** 运行期状态编排：busy 互斥、流式状态收集、异常转提示；成功路径不打扰用户。 */
    private suspend fun runTurn(block: suspend () -> Unit) {
        _busy.value = true
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _message.value = e.message ?: context.getString(R.string.group_chat_send_failed)
        } finally {
            _streaming.value = emptyMap()
            // 还有排队消息时保持 busy，避免轮次之间闪烁空闲。
            _busy.value = synchronized(queueLock) { pendingQueue.isNotEmpty() }
        }
    }

    private fun updateStreaming(
        agent: GroupAgentProfile,
        content: String,
        reasoning: String,
        activity: String?
    ) {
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
    }

    private fun endStreaming(agentId: String) {
        _streaming.update { it - agentId }
    }

    /** 用该智能体配置的模型生成进群自我介绍；失败或超时回退固定模板，不阻塞群聊操作。 */
    private suspend fun generateJoinIntroContent(group: GroupChat, agent: GroupAgentProfile): String? {
        val plainPrompt = buildFallbackJoinIntro(group, agent).replace("\n", " ")
        val task = buildString {
            appendLine("你刚加入 HuliCode AI 群聊「${group.name}」。")
            appendLine("请用第一人称、以「${agent.name}」的身份写一段简短的进群自我介绍（1~3 句话，中文，自然语言，不要 Markdown 标题/列表，不要重复角色设定全文）。")
            appendLine("必须包含以下事实要点，但不要生硬照抄：$plainPrompt")
            append("只输出介绍正文，不要加引号或前缀。")
        }
        return runCatching {
            withTimeoutOrNull(JOIN_INTRO_TIMEOUT_MS) {
                val events = engine.runAgent(
                    group = group,
                    profile = agent.effectiveModel(repository.snapshot.value.settings.normalized()),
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

    private companion object {
        const val JOIN_INTRO_TIMEOUT_MS = 30_000L
        const val MAX_JOIN_INTRO_CHARS = 400
    }
}
