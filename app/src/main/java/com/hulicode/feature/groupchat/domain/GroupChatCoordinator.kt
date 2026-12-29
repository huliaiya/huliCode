package com.hulicode.feature.groupchat.domain

import android.content.Context
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.groupchat.data.GroupChatRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 群聊消息协调器：负责共享上下文、@ 路由、指挥官派发/汇总与逐条消息回调。
 * 群聊界面与 QQ/微信桥接共用这一套流程；桥接调用时 [forceCommander] 固定交给指挥官决定。
 */
@Singleton
class GroupChatCoordinator @Inject constructor(
    private val repository: GroupChatRepository,
    private val engine: GroupChatEngine,
    @param:ApplicationContext private val context: Context
) {
    /**
     * 按群锁（引用计数）：此前 ConcurrentHashMap 只增不删，删群后锁
     * 永久残留无界增长；直接 remove 又会让两个并发调用拿到不同锁。
     * 引用计数归零才移除。同一协程重入同群（onMessage 回调里再发
     * 消息）会自锁在不可重入的 Mutex 上，用上下文标记识别并拒绝重入。
     */
    private class GroupLockEntry(val mutex: Mutex = Mutex(), var refs: Int = 0)
    private val groupLocks = ConcurrentHashMap<String, GroupLockEntry>()
    private val groupLocksGuard = Any()

    private class GroupTurnMarker(val groupIds: Set<String>) :
        kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<GroupTurnMarker>
    }

    /** 同群重入（onMessage 回调里再发消息）的待处理队列：本轮结束后在同一把群锁内顺序处理，不静默丢弃。 */
    private val reentrantQueues = mutableMapOf<String, ArrayDeque<suspend () -> Unit>>()

    private suspend fun enqueueReentrant(groupId: String, task: suspend () -> Unit): Boolean {
        val active = currentCoroutineContext()[GroupTurnMarker]?.groupIds.orEmpty()
        if (groupId !in active) return false
        synchronized(groupLocksGuard) {
            val queue = reentrantQueues.getOrPut(groupId) { ArrayDeque() }
            check(queue.size < MAX_REENTRANT_PER_GROUP) { "group reentrant queue full: $groupId" }
            queue.addLast(task)
        }
        FileLogger.w(TAG, "群聊同群重入已排队（本轮后处理）group=$groupId")
        return true
    }

    private suspend fun drainReentrant(groupId: String) {
        while (true) {
            val next = synchronized(groupLocksGuard) {
                val queue = reentrantQueues[groupId]
                val head = queue?.firstOrNull()
                if (head != null) queue.removeFirst()
                if (queue.isNullOrEmpty()) reentrantQueues.remove(groupId)
                head
            } ?: return
            next()
        }
    }

    private suspend fun <T> withGroupLock(groupId: String, block: suspend () -> T): T {
        val active = currentCoroutineContext()[GroupTurnMarker]?.groupIds.orEmpty()
        if (groupId in active) {
            // 调用方应先经 enqueueReentrant 排队；走到这里说明是内部误用，
            // 明确抛错而不是静默返回让消息无声丢失。
            throw IllegalStateException("group turn reentry without queue: $groupId")
        }
        val entry = synchronized(groupLocksGuard) {
            groupLocks.getOrPut(groupId) { GroupLockEntry() }.also { it.refs++ }
        }
        try {
            return entry.mutex.withLock {
                kotlinx.coroutines.withContext(GroupTurnMarker(active + groupId)) { block() }
            }
        } finally {
            synchronized(groupLocksGuard) {
                if (--entry.refs <= 0) groupLocks.remove(groupId, entry)
            }
        }
    }

    suspend fun processUserMessage(
        groupId: String,
        text: String,
        senderName: String,
        senderId: String? = null,
        forceCommander: Boolean = false,
        onStreaming: (GroupAgentProfile, String, String, String?) -> Unit = { _, _, _, _ -> },
        onStreamingEnd: (String) -> Unit = {},
        onMessage: suspend (GroupChatMessage) -> Unit = {}
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        repository.ensureLoaded()
        if (enqueueReentrant(groupId) {
                processUserMessageLocked(groupId, clean, senderName, senderId, forceCommander, onStreaming, onStreamingEnd, onMessage)
            }
        ) return
        withGroupLock(groupId) {
            processUserMessageLocked(groupId, clean, senderName, senderId, forceCommander, onStreaming, onStreamingEnd, onMessage)
            drainReentrant(groupId)
        }
    }

    private suspend fun processUserMessageLocked(
        groupId: String,
        clean: String,
        senderName: String,
        senderId: String?,
        forceCommander: Boolean,
        onStreaming: (GroupAgentProfile, String, String, String?) -> Unit,
        onStreamingEnd: (String) -> Unit,
        onMessage: suspend (GroupChatMessage) -> Unit
    ) {
            val snap = repository.snapshot.value
            val group = snap.groups.firstOrNull { it.id == groupId } ?: return
            val allMembers = group.memberIds.mapNotNull { id -> snap.agents.firstOrNull { it.id == id } }
            val members = allMembers.filter { it.enabled }
            val parsedMentions = GroupChatMentions.parse(clean, allMembers)
            val userMessage = GroupChatMessage(
                id = UUID.randomUUID().toString(),
                groupId = group.id,
                role = GroupMessageRole.USER,
                senderId = senderId,
                senderName = senderName,
                content = clean,
                timestamp = System.currentTimeMillis(),
                mentions = parsedMentions.memberIds
            )
            try {
                repository.appendMessage(userMessage)
                val disabledMentioned = allMembers.filter { !it.enabled && it.id in parsedMentions.memberIds }
                if (disabledMentioned.isNotEmpty()) {
                    val names = disabledMentioned.joinToString("、") { it.name }
                    val msg = systemMessage(group.id, context.getString(R.string.group_chat_member_disabled_notice, names))
                    repository.appendMessage(msg)
                    notifyMessage(onMessage, msg)
                }
                if (members.isEmpty()) {
                    val msg = systemMessage(group.id, context.getString(R.string.group_chat_no_members))
                    repository.appendMessage(msg)
                    notifyMessage(onMessage, msg)
                    return
                }
                withTimeout(TURN_TIMEOUT_MS) {
                    handleUserMessage(
                        group = group,
                        members = members,
                        text = clean,
                        forceCommander = forceCommander,
                        onStreaming = onStreaming,
                        onStreamingEnd = onStreamingEnd,
                        onMessage = onMessage
                    )
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    val reason = if (e is TimeoutCancellationException) {
                        context.getString(R.string.group_chat_run_timeout)
                    } else {
                        context.getString(R.string.group_chat_stopped)
                    }
                    val msg = systemMessage(group.id, reason)
                    repository.appendMessage(msg)
                    runCatching { onMessage(msg) }
                    members.forEach { member ->
                        runCatching { onStreamingEnd(member.id) }
                    }
                }
                throw e
            }
    }

    /** 更新群公告并写入群聊记录；公告非空时让所有成员依次阅读并回复确认。 */
    suspend fun updateAnnouncement(
        groupId: String,
        announcement: String,
        onStreaming: (GroupAgentProfile, String, String, String?) -> Unit = { _, _, _, _ -> },
        onStreamingEnd: (String) -> Unit = {},
        onMessage: suspend (GroupChatMessage) -> Unit = {}
    ) {
        repository.ensureLoaded()
        val clean = announcement.trim().take(4000)
        if (enqueueReentrant(groupId) {
                updateAnnouncementLocked(groupId, clean, onStreaming, onStreamingEnd, onMessage)
            }
        ) return
        withGroupLock(groupId) {
            updateAnnouncementLocked(groupId, clean, onStreaming, onStreamingEnd, onMessage)
            drainReentrant(groupId)
        }
    }

    private suspend fun updateAnnouncementLocked(
        groupId: String,
        clean: String,
        onStreaming: (GroupAgentProfile, String, String, String?) -> Unit,
        onStreamingEnd: (String) -> Unit,
        onMessage: suspend (GroupChatMessage) -> Unit
    ) {
            val snap = repository.snapshot.value
            val group = snap.groups.firstOrNull { it.id == groupId } ?: return
            val updated = repository.updateAnnouncement(groupId, clean) ?: return
            val notice = if (clean.isBlank()) {
                context.getString(R.string.group_chat_announcement_cleared)
            } else {
                context.getString(R.string.group_chat_announcement_updated, clean)
            }
            val sys = systemMessage(groupId, notice)
            repository.appendMessage(sys)
            notifyMessage(onMessage, sys)
            if (clean.isBlank()) return
            val members = updated.memberIds.mapNotNull { id ->
                snap.agents.firstOrNull { it.id == id }
            }.filter { it.enabled }
            if (members.isEmpty()) return
            try {
              withTimeout(ANNOUNCEMENT_TIMEOUT_MS) {
            members.forEach { member ->
                val task = buildString {
                    appendLine("群公告已更新：")
                    appendLine(clean)
                    appendLine()
                    appendLine("请作为「${member.name}」阅读群公告，回复确认你已阅读，并说明执行任务时会如何遵守。")
                }
                runOne(
                    group = updated,
                    agent = member,
                    members = members,
                    transcript = currentMessages(groupId),
                    task = task,
                    onStreaming = onStreaming,
                    onStreamingEnd = onStreamingEnd,
                    onMessage = onMessage
                )
            }
              }
            } catch (e: TimeoutCancellationException) {
                val msg = systemMessage(groupId, context.getString(R.string.group_chat_run_timeout))
                repository.appendMessage(msg)
                notifyMessage(onMessage, msg)
            }
    }

    private data class AgentOutcome(
        val agent: GroupAgentProfile,
        val message: GroupChatMessage?,
        val error: String?
    )

    /**
     * 按设置的最大并发同时发言数执行一批成员，结果按入参顺序返回。
     * maxConcurrent=1（默认）时逐个发言，后发言者能看到前者回复
     * （[block] 的快照参数为 null，调用方现取 transcript）。
     * 并行时整批共用开批前同一份 transcript 快照：后启动/后读的
     * 成员看不到同批成员已落盘的回复，更看不到未完成输出——此前
     * 各成员在 block 内现取 currentMessages，先完成者落盘后，
     * 排队等信号量的成员启动时就会读到同批回复，快照不一致。
     * 单个成员异常（runOne 未兜住的取消/回调/落盘异常）只转成该
     * 成员的失败 outcome 并落一条系统提示，不连带取消整批：此前
     * coroutineScope + awaitAll 下一员抛 CancellationException
     * 会取消全部同批成员。整轮被用户停止/外层超时（父协程已取消）
     * 时仍上抛，不把取消吞成成员失败继续跑。
     */
    private suspend fun runMembersConcurrently(
        groupId: String,
        members: List<GroupAgentProfile>,
        block: suspend (GroupAgentProfile, List<GroupChatMessage>?) -> AgentOutcome
    ): List<AgentOutcome> {
        if (members.isEmpty()) return emptyList()
        val limit = repository.snapshot.value.settings.normalized().maxConcurrent
            .coerceIn(1, members.size)
        if (limit == 1) return members.map { member ->
            runMemberIsolated(groupId, member) { block(member, null) }
        }
        val batchTranscript = currentMessages(groupId)
        val semaphore = Semaphore(limit)
        return supervisorScope {
            members.map { member ->
                async {
                    semaphore.withPermit {
                        runMemberIsolated(groupId, member) { block(member, batchTranscript) }
                    }
                }
            }.awaitAll()
        }
    }

    /** 单成员隔离执行：异常转失败 outcome；父协程已取消时上抛取消。 */
    private suspend fun runMemberIsolated(
        groupId: String,
        member: GroupAgentProfile,
        block: suspend () -> AgentOutcome
    ): AgentOutcome = try {
        block()
    } catch (e: CancellationException) {
        if (!currentCoroutineContext().isActive) throw e
        memberFailureOutcome(groupId, member, e.message ?: context.getString(R.string.group_chat_interrupted))
    } catch (e: Exception) {
        if (!currentCoroutineContext().isActive) throw CancellationException("group turn cancelled")
        memberFailureOutcome(groupId, member, e.message ?: e.javaClass.simpleName)
    }

    private suspend fun memberFailureOutcome(
        groupId: String,
        member: GroupAgentProfile,
        error: String
    ): AgentOutcome {
        val msg = systemMessage(
            groupId,
            context.getString(R.string.group_chat_reply_failed, member.name, error)
        )
        repository.appendMessage(msg)
        return AgentOutcome(member, null, error)
    }

    private suspend fun handleUserMessage(
        group: GroupChat,
        members: List<GroupAgentProfile>,
        text: String,
        forceCommander: Boolean,
        onStreaming: (GroupAgentProfile, String, String, String?) -> Unit,
        onStreamingEnd: (String) -> Unit,
        onMessage: suspend (GroupChatMessage) -> Unit
    ) {
        val mention = if (forceCommander) GroupChatMentions.Result(false, emptyList())
        else GroupChatMentions.parse(text, members)
        val commander = members.firstOrNull { it.id == group.commanderId } ?: members.firstOrNull()
        val explicit = mention.memberIds.mapNotNull { id -> members.firstOrNull { it.id == id } }

        if (commander == null) {
            val msg = systemMessage(group.id, context.getString(R.string.group_chat_no_members))
            repository.appendMessage(msg)
            notifyMessage(onMessage, msg)
            return
        }

        // @全体默认由指挥官先回复：其他成员不抢答，只有指挥官在回复里
        // 点名派发（派发 @成员名：任务）后才发言；同时 @了具体成员也一样，
        // 由指挥官决定派给谁。仅 @具体成员（不带 @全体）仍由被 @ 成员直接回复。
        val directTargets: List<GroupAgentProfile>
        val directTaskPrefix: String
        when {
            mention.all -> {
                directTargets = emptyList()
                directTaskPrefix = ""
            }
            explicit.isNotEmpty() && explicit.any { it.id != commander.id } -> {
                directTargets = explicit.filter { it.id != commander.id }
                directTaskPrefix = "用户在群里 @了你：\n$text\n\n请作为"
            }
            else -> {
                directTargets = emptyList()
                directTaskPrefix = ""
            }
        }

        val settings = repository.snapshot.value.settings.normalized()
        if (settings.replyMode == GroupReplyMode.MENTION_ONLY && !forceCommander) {
            val targets = when {
                mention.all -> members
                explicit.isNotEmpty() -> explicit
                else -> emptyList()
            }
            runMembersConcurrently(group.id, targets) { member, snapshot ->
                runOne(group, member, members, snapshot ?: currentMessages(group.id),
                    "用户在群里 @了你：\n$text\n\n请作为「${member.name}」回复。",
                    onStreaming, onStreamingEnd, onMessage)
            }
            return
        }
        if (settings.replyMode == GroupReplyMode.FREE && !forceCommander && !mention.all) {
            val spoken = mutableSetOf<String>()
            val first = when {
                explicit.isNotEmpty() -> explicit.filter { it.id != commander.id }
                else -> members.filter { it.id != commander.id && it.proactive && it.speakFrequency != GroupSpeakFrequency.LOW }
            }
            val outcomes = mutableListOf<AgentOutcome>()
            first.forEach { spoken += it.id }
            outcomes += runMembersConcurrently(group.id, first) { member, snapshot ->
                runOne(group, member, members, snapshot ?: currentMessages(group.id),
                    "用户在群里发言：\n$text\n\n请作为「${member.name}」自由回复，直接给出你的观点。",
                    onStreaming, onStreamingEnd, onMessage)
            }
            // 主动补充：未发言、proactive 且高频的成员可补充一句
            val supplements = members.filter {
                it.id != commander.id && it.id !in spoken && it.proactive &&
                    it.speakFrequency == GroupSpeakFrequency.HIGH
            }
            outcomes += runMembersConcurrently(group.id, supplements) { member, snapshot ->
                runOne(group, member, members, snapshot ?: currentMessages(group.id),
                    "用户在群里发言：\n$text\n\n其他成员已回复，如有不同观点请作为「${member.name}」简短补充，没有就简短附议。",
                    onStreaming, onStreamingEnd, onMessage)
            }
            if (outcomes.isNotEmpty()) {
                runOne(group, commander, members, currentMessages(group.id),
                    buildCommanderTask(text, outcomes, 1, false, members, commander) + "\n本轮为自由发言汇总：只汇总成员观点给用户，不要再派发（不要输出派发行）。",
                    onStreaming, onStreamingEnd, onMessage)
            } else {
                runOne(group, commander, members, currentMessages(group.id),
                    "用户在群里发言：\n$text\n\n请作为「${commander.name}」回复。",
                    onStreaming, onStreamingEnd, onMessage)
            }
            return
        }
        val initialOutcomes = if (directTargets.isNotEmpty()) {
            runMembersConcurrently(group.id, directTargets) { member, snapshot ->
                val transcript = snapshot ?: currentMessages(group.id)
                val task = directTaskPrefix + "「${member.name}」回复。"
                runOne(group, member, members, transcript, task, onStreaming, onStreamingEnd, onMessage)
            }
        } else {
            emptyList()
        }
        runCommanderLoop(
            group = group,
            commander = commander,
            members = members,
            userText = text,
            initialOutcomes = initialOutcomes,
            isForced = forceCommander,
            mentionAll = mention.all,
            onStreaming = onStreaming,
            onStreamingEnd = onStreamingEnd,
            onMessage = onMessage
        )
    }

    /** 指挥官监督循环：每轮把成员执行结果（含失败/中断）交给指挥官，由指挥官决定继续派发或收尾。 */
    private suspend fun runCommanderLoop(
        group: GroupChat,
        commander: GroupAgentProfile,
        members: List<GroupAgentProfile>,
        userText: String,
        initialOutcomes: List<AgentOutcome>,
        isForced: Boolean,
        mentionAll: Boolean = false,
        onStreaming: (GroupAgentProfile, String, String, String?) -> Unit,
        onStreamingEnd: (String) -> Unit,
        onMessage: suspend (GroupChatMessage) -> Unit
    ) {
        var currentOutcomes = initialOutcomes
        var round = 0
        while (round < repository.snapshot.value.settings.normalized().maxRounds) {
            round++
            val task = buildCommanderTask(userText, currentOutcomes, round, isForced, members, commander, mentionAll && round == 1)
            val outcome = runOne(
                group = group,
                agent = commander,
                members = members,
                transcript = currentMessages(group.id),
                task = task,
                onStreaming = onStreaming,
                onStreamingEnd = onStreamingEnd,
                onMessage = onMessage
            )
            var commanderOutcome = outcome
            if (commanderOutcome.message == null || commanderOutcome.error != null) {
                commanderOutcome = runOne(group, commander, members, currentMessages(group.id),
                    task + "\n上次回复失败或为空，请重试并直接给出答复或派发行。",
                    onStreaming, onStreamingEnd, onMessage)
            }
            // 重试后仍失败（含只有残缺部分内容）不按残缺文本派发。
            if (commanderOutcome.error != null) return
            val commanderMessage = commanderOutcome.message ?: return
            val mentions = GroupChatMentions.parseDispatch(commanderMessage.content, members)
            val targets = if (mentions.all) {
                members.filter { it.id != commander.id }
            } else {
                mentions.memberIds
                    .mapNotNull { id -> members.firstOrNull { it.id == id } }
                    .filter { it.id != commander.id }
                    .distinctBy { it.id }
            }
            if (targets.isEmpty()) return
            currentOutcomes = runMembersConcurrently(group.id, targets) { member, snapshot ->
                val taskForMember = buildString {
                    appendLine("用户原始需求：")
                    appendLine(userText)
                    appendLine()
                    appendLine("指挥官 ${commander.name} 的派发：")
                    appendLine(commanderMessage.content)
                    appendLine()
                    appendLine("请你作为「${member.name}」完成分配给你的部分，直接输出给群里的结论。")
                }
                runOne(
                    group = group,
                    agent = member,
                    members = members,
                    transcript = snapshot ?: currentMessages(group.id),
                    task = taskForMember,
                    onStreaming = onStreaming,
                    onStreamingEnd = onStreamingEnd,
                    onMessage = onMessage
                )
            }
        }
        // 最后一轮派发的成员结果不能无人汇总：轮次用完后指挥官再做一次
        // 只汇总不派发的收尾，否则用户只看到成员片段与「达到上限」提示。
        if (currentOutcomes.isNotEmpty()) {
            runOne(
                group = group,
                agent = commander,
                members = members,
                transcript = currentMessages(group.id),
                task = buildCommanderTask(userText, currentOutcomes, round, isForced, members, commander) +
                    "\n协作轮次已达上限：只汇总以上成员结果给用户最终答复，不要再派发（不要输出派发行）。",
                onStreaming = onStreaming,
                onStreamingEnd = onStreamingEnd,
                onMessage = onMessage
            )
        }
        val notice = systemMessage(
            group.id,
            context.getString(R.string.group_chat_commander_max_rounds, repository.snapshot.value.settings.normalized().maxRounds)
        )
        repository.appendMessage(notice)
        notifyMessage(onMessage, notice)
    }

    private fun buildCommanderTask(
        userText: String,
        outcomes: List<AgentOutcome>,
        round: Int,
        isForced: Boolean,
        members: List<GroupAgentProfile>,
        commander: GroupAgentProfile,
        mentionAllFirst: Boolean = false
    ): String {
        val outcomeText = if (outcomes.isEmpty()) {
            ""
        } else {
            buildString {
                appendLine()
                appendLine("其他成员最新执行结果（成功、失败或被中断都必须纳入判断）：")
                outcomes.forEach { outcome ->
                    val status = if (outcome.error != null) "失败/被中断" else "已完成"
                    val detail = if (outcome.error != null) {
                        outcome.error
                    } else {
                        outcome.message?.content?.trim().orEmpty().take(2000).ifBlank { context.getString(R.string.group_chat_empty_reply) }
                    }
                    appendLine("- ${outcome.agent.name}（$status）：$detail")
                }
            }
        }
        return buildString {
            appendLine("你是本群指挥官。当前是第 $round 轮协作，用户需求如下：")
            if (mentionAllFirst) {
                appendLine("用户在群里 @全体 发言。按群规则由你先回复：先接话说明你的判断/安排，需要成员参与时再逐行派发 @成员名：具体任务；其他成员不会抢答，只会在你点名派发后发言。简单问题可直接答复，不必为了 @全体 就派发所有人。")
            }
            appendLine(userText)
            appendLine(outcomeText)
            appendLine()
            if (isForced) {
                appendLine("请持续监控所有成员的活动和结果，不要偷懒。")
            } else {
                appendLine("请持续监控所有成员的活动和结果，不要偷懒。")
            }
            appendLine("请决定下一步操作：")
            appendLine("- 如果需要成员继续执行、重试失败任务或补充协作，必须单独一行输出：派发 @成员名：具体任务（每位成员一行）；正文里提到 @ 不会触发派发；")
            appendLine("- 成员执行失败、报错或被中断时，必须明确处理：重试、改派、换方案或在最终答复中说明失败原因；")
            appendLine("- 如果所有工作需要收尾，请直接给用户最终答复，不要输出派发行；")
            appendLine("- 不要替成员编造回复。可派发成员：")
            members.filter { it.id != commander.id }.forEach { member ->
                appendLine("- ${member.name}：${member.description.ifBlank { "群成员" }}")
            }
        }
    }

    private suspend fun runOne(
        group: GroupChat,
        agent: GroupAgentProfile,
        members: List<GroupAgentProfile>,
        transcript: List<GroupChatMessage>,
        task: String,
        onStreaming: (GroupAgentProfile, String, String, String?) -> Unit,
        onStreamingEnd: (String) -> Unit,
        onMessage: suspend (GroupChatMessage) -> Unit
    ): AgentOutcome {
        onStreaming(agent, "", "", null)
        var content = ""
        var reasoning = ""
        var activity: String? = null
        var error: String? = null
        try {
            withTimeout(RUN_TIMEOUT_MS) {
              coroutineScope {
                // 空闲看门狗：模型/网络挂死时不再等满 15 分钟总上限——
                // 超过 IDLE_TIMEOUT_MS 没有任何增量/工具活动即取消本成员。
                val lastActivityAt = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
                // 工具执行中暂停空闲判定：webfetch/search 等长工具本身可跑数分钟，
                // 期间没有模型增量是正常的，240 秒空闲上限会误杀。工具总时长仍受
                // RUN_TIMEOUT_MS 整轮上限兜底，不会无限挂住群锁。
                // 工具计数而非布尔：并行工具一个结束/心跳事件都不能把
                // 仍在跑的长工具误判为空闲。压缩同理独立标记。
                val runningTools = java.util.concurrent.atomic.AtomicInteger(0)
                val compacting = java.util.concurrent.atomic.AtomicBoolean(false)
                // 压缩暂停空闲判定必须有界：终态事件漏发时 compacting 永真，
                // 空闲看门狗被永久关闭、群锁占满 15 分钟总上限。压缩进度事件
                // 会刷新此时间戳，超过空闲上限无进展则恢复空闲判定。
                val compactionProgressAt = java.util.concurrent.atomic.AtomicLong(0L)
                val idleWatchdog = launch {
                    while (isActive) {
                        delay(IDLE_CHECK_MS)
                        val compactionAlive = compacting.get() &&
                            System.currentTimeMillis() - compactionProgressAt.get() <= IDLE_TIMEOUT_MS
                        if (runningTools.get() > 0 || compactionAlive) {
                            lastActivityAt.set(System.currentTimeMillis())
                            continue
                        }
                        if (System.currentTimeMillis() - lastActivityAt.get() > IDLE_TIMEOUT_MS) {
                            throw GroupIdleTimeoutException()
                        }
                    }
                }
                try {
                engine.runAgent(group, agent.effectiveModel(repository.snapshot.value.settings.normalized()), members, transcript, task).collect { event ->
                    lastActivityAt.set(System.currentTimeMillis())
                when (event) {
                    is GroupAgentRunEvent.Delta -> {
                        content = event.content
                        reasoning = event.reasoning
                        activity = null
                        onStreaming(agent, content, reasoning, activity)
                    }
                    is GroupAgentRunEvent.Activity -> {
                        when (event.kind) {
                            GroupAgentRunEvent.Activity.Kind.TOOL_STARTED ->
                                runningTools.incrementAndGet()
                            GroupAgentRunEvent.Activity.Kind.TOOL_FINISHED ->
                                runningTools.updateAndGet { (it - 1).coerceAtLeast(0) }
                            GroupAgentRunEvent.Activity.Kind.COMPACTION_STARTED -> {
                                compacting.set(true)
                                compactionProgressAt.set(System.currentTimeMillis())
                            }
                            GroupAgentRunEvent.Activity.Kind.COMPACTION_FINISHED ->
                                compacting.set(false)
                            GroupAgentRunEvent.Activity.Kind.HEARTBEAT -> Unit
                        }
                        activity = event.toolName.takeIf {
                            it.isNotEmpty() &&
                                event.kind != GroupAgentRunEvent.Activity.Kind.TOOL_FINISHED
                        }
                        onStreaming(agent, content, reasoning, activity)
                    }
                    is GroupAgentRunEvent.Finished -> {
                        content = event.content
                        reasoning = event.reasoning
                        activity = null
                        onStreaming(agent, content, reasoning, activity)
                    }
                    is GroupAgentRunEvent.Failed -> error = event.error
                }
                }
                } finally {
                    idleWatchdog.cancel()
                }
              }
            }
        } catch (e: GroupIdleTimeoutException) {
            if (!currentCoroutineContext().isActive) throw CancellationException("group turn cancelled")
            error = context.getString(R.string.group_chat_run_timeout)
        } catch (e: TimeoutCancellationException) {
            // 外层整轮超时/用户停止也会以 TimeoutCancellationException 落到这里：
            // 外层已取消时必须上抛，不能当本成员失败后继续跑下一个成员（挂死倍增）。
            if (!currentCoroutineContext().isActive) throw e
            error = context.getString(R.string.group_chat_run_timeout)
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            error = e.message ?: context.getString(R.string.group_chat_interrupted)
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
        } finally {
            onStreamingEnd(agent.id)
        }
        if (error != null) {
            // 已产出的部分内容先落盘再报失败：看门狗/超时误杀时不丢成员已写结论。
            val partial = content.trim().take(MAX_MESSAGE_CHARS)
            val partialMessage = if (partial.isNotEmpty()) {
                GroupChatMessage(
                    id = UUID.randomUUID().toString(),
                    groupId = group.id,
                    role = GroupMessageRole.AGENT,
                    senderId = agent.id,
                    senderName = agent.name,
                    senderAvatar = agent.avatar,
                    senderAvatarImagePath = agent.avatarImagePath,
                    senderColorArgb = agent.colorArgb,
                    content = partial,
                    reasoning = reasoning.trim().take(MAX_MESSAGE_CHARS).takeIf { it.isNotEmpty() },
                    timestamp = System.currentTimeMillis()
                ).also {
                    repository.appendMessage(it)
                    notifyMessage(onMessage, it)
                }
            } else {
                null
            }
            val msg = systemMessage(
                group.id,
                context.getString(R.string.group_chat_reply_failed, agent.name, error)
            )
            repository.appendMessage(msg)
            notifyMessage(onMessage, msg)
            return AgentOutcome(agent, partialMessage, error)
        }
        val finalContent = content.trim().take(MAX_MESSAGE_CHARS)
        if (finalContent.isEmpty()) {
            val emptyError = context.getString(R.string.group_chat_empty_reply)
            val msg = systemMessage(group.id, context.getString(R.string.group_chat_reply_failed, agent.name, emptyError))
            repository.appendMessage(msg)
            notifyMessage(onMessage, msg)
            return AgentOutcome(agent, null, emptyError)
        }
        val message = GroupChatMessage(
            id = UUID.randomUUID().toString(),
            groupId = group.id,
            role = GroupMessageRole.AGENT,
            senderId = agent.id,
            senderName = agent.name,
            senderAvatar = agent.avatar,
            senderAvatarImagePath = agent.avatarImagePath,
            senderColorArgb = agent.colorArgb,
            content = finalContent,
            reasoning = reasoning.trim().take(MAX_MESSAGE_CHARS).takeIf { it.isNotEmpty() },
            timestamp = System.currentTimeMillis()
        )
        repository.appendMessage(message)
        notifyMessage(onMessage, message)
        return AgentOutcome(agent, message, null)
    }

    private suspend fun notifyMessage(
        onMessage: suspend (GroupChatMessage) -> Unit,
        message: GroupChatMessage
    ) {
        try {
            onMessage(message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "群聊消息回调失败", e)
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

    private companion object {
        const val TAG = "GroupChatCoordinator"
        /** 单个成员/指挥官一轮执行的上限：模型或网络卡死时避免群锁被永久占住。 */
        const val RUN_TIMEOUT_MS = 15L * 60_000L
        /** 一次用户消息整轮（含多轮指挥官派发）的上限：给协作留足余量，但必须有界。 */
        const val TURN_TIMEOUT_MS = 60L * 60_000L
        const val ANNOUNCEMENT_TIMEOUT_MS = 10L * 60_000L
        /** 单成员无任何增量/活动的空闲上限：挂死时快速失败，不占群锁等满总上限。 */
        const val IDLE_TIMEOUT_MS = 240_000L
        const val IDLE_CHECK_MS = 5_000L
        const val MAX_MESSAGE_CHARS = 64 * 1024
        const val MAX_REENTRANT_PER_GROUP = 20
    }

    private class GroupIdleTimeoutException : Exception("group member idle timeout")
}
