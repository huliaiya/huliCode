package com.hulicode.feature.groupchat.presentation

import com.hulicode.core.util.AppCoroutineExceptionHandler

import android.content.Context
import com.hulicode.R
import com.hulicode.feature.agent.domain.run.RunKeepalive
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val runKeepalive: RunKeepalive,
    @param:ApplicationContext private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + AppCoroutineExceptionHandler())

    /**
     * 群聊轮次与普通会话共用运行保活（前台服务 + 唤醒锁，引用计数）：
     * 退后台/息屏时整轮不被系统冻结中断。登记时同步 acquire、job 完成配对
     * release；接续新 drain 先 acquire 后旧 job 才 release，无保活空档。
     */
    private fun launchDrain(groupId: String): Job {
        runKeepalive.acquire()
        val job = scope.launch { drainQueue(groupId) }
        job.invokeOnCompletion { runKeepalive.release() }
        return job
    }

    private val _streaming = MutableStateFlow<Map<String, GroupAgentStreamingState>>(emptyMap())
    val streaming: StateFlow<Map<String, GroupAgentStreamingState>> = _streaming.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** 运行中继续发送的消息排队数（不含正在处理的一轮）。 */
    private val _queuedCount = MutableStateFlow(0)
    val queuedCount: StateFlow<Int> = _queuedCount.asStateFlow()

    private val _busyGroups = MutableStateFlow<Set<String>>(emptySet())
    val busyGroups: StateFlow<Set<String>> = _busyGroups.asStateFlow()

    private val _queuedByGroup = MutableStateFlow<Map<String, Int>>(emptyMap())
    val queuedByGroup: StateFlow<Map<String, Int>> = _queuedByGroup.asStateFlow()

    private sealed interface PendingTask { val groupId: String }
    private data class PendingMessage(
        override val groupId: String,
        val text: String,
        val senderName: String,
        val senderId: String?
    ) : PendingTask
    private data class PendingAnnouncement(
        override val groupId: String,
        val announcement: String,
        val onDone: () -> Unit
    ) : PendingTask

    private val queueLock = Any()
    private val pendingQueues = mutableMapOf<String, ArrayDeque<PendingTask>>()
    private val groupJobs = mutableMapOf<String, Job>()
    // stop 时被丢弃公告的异步落盘任务：新一轮 drain 前先等它完成，
    // 避免公告晚于 stop 后新发的消息生效（顺序竞态）。
    private val announcementPersistJobs = mutableMapOf<String, Job>()

    private fun refreshQueueCountsLocked() {
        _queuedByGroup.value = pendingQueues.mapValues { (_, q) -> (q.size).coerceAtLeast(0) }
            .filterValues { it > 0 }
        _queuedCount.value = _queuedByGroup.value.values.sum()
        _busyGroups.value = groupJobs.filterValues { it.isActive }.keys.toSet()
        _busy.value = _busyGroups.value.isNotEmpty()
    }

    private fun enqueueLocked(task: PendingTask) {
        val queue = pendingQueues.getOrPut(task.groupId) { ArrayDeque() }
        // 公告只保留最新一份：队列里已有待处理公告时原地替换内容（保留位置与
        // 全部 onDone 回调），队列满也不能把公告丢掉——公告是状态不是消息。
        if (task is PendingAnnouncement) {
            val index = queue.indexOfFirst { it is PendingAnnouncement }
            if (index >= 0) {
                val old = queue[index] as PendingAnnouncement
                queue[index] = task.copy(
                    onDone = { old.onDone(); task.onDone() }
                )
                refreshQueueCountsLocked()
                return
            }
        }
        // 排队上限：运行中无限发送会让队列（及每条的整轮模型调用）无界堆积。
        // 公告不受上限拒绝（每群至多一份，已在上方合并）。
        if (task !is PendingAnnouncement && queue.size >= MAX_QUEUED_PER_GROUP) {
            _message.value = context.getString(R.string.group_chat_queue_full)
            refreshQueueCountsLocked()
            return
        }
        queue.addLast(task)
        val existing = groupJobs[task.groupId]
        if (existing?.isActive != true) {
            groupJobs[task.groupId] = launchDrain(task.groupId)
        }
        // 排队数不含正在处理的一条：队列里首条即待处理，展示时减一由 UI 语义决定，这里报待处理总数-运行中
        refreshQueueCountsLocked()
    }

    /** 运行期错误提示；界面不在时暂存，界面回来后由 ViewModel 转为 Toast 并清除。 */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    fun clearMessage() {
        _message.value = null
    }

    /**
     * 发起一轮群聊对话；处理在应用级 scope 上进行，界面退出不影响。
     * 运行中继续发送（含 @其他成员/@全体）不拒绝：消息排队，当前轮结束后按顺序处理，
     * 发送键因此不必让位给停止键。
     */
    fun sendUserMessage(groupId: String, text: String, senderName: String, senderId: String?) {
        // 排队文本封顶（与仓储单条消息上限一致）：队列条数有上限但
        // 每条无上限时，20 条超大文本照样能把内存/落盘写爆。
        val capped = text.take(MAX_QUEUED_TEXT_CHARS)
        synchronized(queueLock) {
            enqueueLocked(PendingMessage(groupId, capped, senderName.take(80), senderId))
        }
    }

    private suspend fun drainQueue(groupId: String) {
        try {
            // 先等 stop 丢弃公告的落盘完成，保证公告先于本轮新消息生效。
            synchronized(queueLock) { announcementPersistJobs[groupId] }?.join()
            while (true) {
                val next = synchronized(queueLock) {
                    val queue = pendingQueues[groupId]
                    val head = queue?.firstOrNull()
                    if (head != null) queue.removeFirst()
                    refreshQueueCountsLocked()
                    head
                } ?: break
                when (next) {
                    is PendingMessage -> runTurn(groupId) {
                        coordinator.processUserMessage(
                            groupId = next.groupId,
                            text = next.text,
                            senderName = next.senderName,
                            senderId = next.senderId,
                            onStreaming = { a, c, r, act -> updateStreaming(groupId, a, c, r, act) },
                            onStreamingEnd = { agentId -> endStreaming(groupId, agentId) }
                        )
                    }
                    is PendingAnnouncement -> try {
                        runTurn(groupId) {
                            coordinator.updateAnnouncement(
                                groupId = next.groupId,
                                announcement = next.announcement,
                                onStreaming = { a, c, r, act -> updateStreaming(groupId, a, c, r, act) },
                                onStreamingEnd = { agentId -> endStreaming(groupId, agentId) }
                            )
                        }
                    } finally {
                        // 失败/超时/停止也要回调，UI 草稿状态不能悬空。
                        next.onDone()
                    }
                }
            }
        } finally {
            val self = currentCoroutineContext()[Job]
            synchronized(queueLock) {
                // 仅当登记的仍是自己时才收尾；stop 后新发送已登记新 job 时不要误杀/重复 drain。
                if (groupJobs[groupId] == self) {
                    val queue = pendingQueues[groupId]
                    if (!queue.isNullOrEmpty()) {
                        groupJobs[groupId] = launchDrain(groupId)
                    } else {
                        groupJobs.remove(groupId)
                    }
                }
                refreshQueueCountsLocked()
            }
        }
    }

    /** 发布/清空群公告：进同一队列顺序处理，忙碌不拒绝。 */
    fun updateAnnouncement(groupId: String, announcement: String, onDone: () -> Unit = {}) {
        synchronized(queueLock) {
            enqueueLocked(PendingAnnouncement(groupId, announcement.take(4_000), onDone))
        }
    }

    /**
     * 停止指定群当前轮并清空其排队；不传则停全部。
     * 排队中的公告不能随队列一起丢：停止只取消成员回复轮，公告本身先落盘
     * （不触发成员确认回复），onDone 照常回调。
     */
    fun stop(groupId: String? = null) {
        val droppedAnnouncements = mutableListOf<PendingAnnouncement>()
        val jobs = synchronized(queueLock) {
            if (groupId == null) {
                pendingQueues.values.forEach { q ->
                    q.filterIsInstance<PendingAnnouncement>().forEach { droppedAnnouncements += it }
                }
                pendingQueues.clear()
                groupJobs.values.toList().also { groupJobs.clear() }
            } else {
                pendingQueues.remove(groupId)
                    ?.filterIsInstance<PendingAnnouncement>()
                    ?.forEach { droppedAnnouncements += it }
                listOfNotNull(groupJobs.remove(groupId))
            }.also { refreshQueueCountsLocked() }
        }
        jobs.forEach { it.cancel() }
        synchronized(queueLock) {
            if (groupId == null) {
                joinIntroJobs.values.forEach { it.cancel() }
                joinIntroJobs.clear()
            } else {
                // 键为 groupId:agentId，只取消本群的介绍任务，不误伤其他群。
                val keys = joinIntroJobs.keys.filter { it.startsWith("$groupId:") }
                keys.forEach { joinIntroJobs.remove(it)?.cancel() }
            }
        }
        droppedAnnouncements.forEach { announcement ->
            runKeepalive.acquire()
            val job = scope.launch {
                runCatching {
                    repository.ensureLoaded()
                    repository.updateAnnouncement(announcement.groupId, announcement.announcement)
                }
                announcement.onDone()
            }
            synchronized(queueLock) {
                announcementPersistJobs[announcement.groupId] = job
            }
            job.invokeOnCompletion {
                runKeepalive.release()
                synchronized(queueLock) {
                    if (announcementPersistJobs[announcement.groupId] == job) {
                        announcementPersistJobs.remove(announcement.groupId)
                    }
                }
            }
        }
        if (groupId != null) {
            _streaming.update { current -> current.filterValues { it.groupId != groupId } }
        } else {
            _streaming.value = emptyMap()
        }
    }

    /** 进群自我介绍：占位消息先行，模型生成回填；应用级 scope 上执行，离开界面不中断。 */
    // 按群串行介绍生成（同群防刷屏），不同群互不阻塞；占位消息在锁外先行发出。
    private val joinIntroMutexes = mutableMapOf<String, Mutex>()
    private fun joinIntroMutex(groupId: String): Mutex =
        synchronized(queueLock) { joinIntroMutexes.getOrPut(groupId) { Mutex() } }
    /** 进群介绍任务按群登记，删群/停止时一并取消，不再游离于 groupJobs 之外。 */
    private val joinIntroJobs = mutableMapOf<String, Job>()

    fun generateJoinIntro(group: GroupChat, agent: GroupAgentProfile) {
        if (!agent.enabled) return
        // 按群+成员登记：同群多成员同时进群时后登记者不得覆盖先登记者，
        // 否则 stop/删群只能取消最后一个，其余介绍任务游离继续跑。
        val introKey = "${group.id}:${agent.id}"
        runKeepalive.acquire()
        val job = scope.launch {
            // 一次性占位：模型生成期间 UI 先显示正在介绍，避免进群后长时间无消息。
            // 占位在锁外发出，其他群的介绍生成不会让本群长时间无反馈。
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
            var filled = false
            try {
              joinIntroMutex(group.id).withLock {
                val content = generateJoinIntroContent(group, agent)
                    ?: buildFallbackJoinIntro(group, agent)
                repository.updateMessageContent(placeholder.id, content)
                filled = true
              }
            } finally {
                // 取消/异常时占位不得悬空停在「正在介绍」：回填兜底介绍
                // （删群后 updateMessageContent 找不到消息自然无操作，
                // 不会复活已删群或误改其他群消息）。
                if (!filled) {
                    withContext(NonCancellable) {
                        runCatching {
                            repository.updateMessageContent(
                                placeholder.id, buildFallbackJoinIntro(group, agent)
                            )
                        }
                    }
                }
            }
        }
        synchronized(queueLock) { joinIntroJobs[introKey]?.cancel(); joinIntroJobs[introKey] = job }
        job.invokeOnCompletion {
            runKeepalive.release()
            synchronized(queueLock) {
                if (joinIntroJobs[introKey] == job) joinIntroJobs.remove(introKey)
            }
        }
    }

    /**
     * 删群：先停该群运行/排队/进群介绍，再删数据。只停不删或只删不停
     * 都会让在途轮次在删后继续跑、迟到消息被丢弃且回调仍通知桥接。
     */
    suspend fun deleteGroup(groupId: String) {
        stop(groupId)
        repository.deleteGroup(groupId)
    }

    /** 运行期状态编排：busy 互斥、流式状态收集、异常转提示；成功路径不打扰用户。 */
    private suspend fun runTurn(groupId: String, block: suspend () -> Unit) {
        synchronized(queueLock) { refreshQueueCountsLocked() }
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _message.value = e.message ?: context.getString(R.string.group_chat_send_failed)
        } finally {
            _streaming.update { current -> current.filterValues { it.groupId != groupId } }
            synchronized(queueLock) { refreshQueueCountsLocked() }
        }
    }

    private fun updateStreaming(
        groupId: String,
        agent: GroupAgentProfile,
        content: String,
        reasoning: String,
        activity: String?
    ) {
        _streaming.update { current ->
            current + ("$groupId:${agent.id}" to GroupAgentStreamingState(
                groupId = groupId,
                agentId = agent.id,
                name = agent.name,
                avatar = agent.avatar,
                avatarImagePath = agent.avatarImagePath,
                colorArgb = agent.colorArgb,
                // 流式状态只供 UI 预览，封顶防模型超长输出无界占内存。
                content = content.take(MAX_QUEUED_TEXT_CHARS),
                reasoning = reasoning.take(MAX_QUEUED_TEXT_CHARS),
                activity = activity?.take(512)
            ))
        }
    }

    // 按群+成员清流式预览：同一智能体在两群同时流式时，一群结束不得清掉另一群。
    private fun endStreaming(groupId: String, agentId: String) {
        _streaming.update { current -> current - "$groupId:$agentId" }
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
        return try {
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
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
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
        const val MAX_QUEUED_PER_GROUP = 20
        const val MAX_QUEUED_TEXT_CHARS = 64 * 1024
    }
}
