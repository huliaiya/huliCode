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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
    private val groupLocks = ConcurrentHashMap<String, Mutex>()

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
        val lock = groupLocks.getOrPut(groupId) { Mutex() }
        lock.withLock {
            val snap = repository.snapshot.value
            val group = snap.groups.firstOrNull { it.id == groupId } ?: return@withLock
            val members = group.memberIds.mapNotNull { id -> snap.agents.firstOrNull { it.id == id } }.filter { it.enabled }
            val userMessage = GroupChatMessage(
                id = UUID.randomUUID().toString(),
                groupId = group.id,
                role = GroupMessageRole.USER,
                senderId = senderId,
                senderName = senderName,
                content = clean,
                timestamp = System.currentTimeMillis()
            )
            try {
                repository.appendMessage(userMessage)
                if (members.isEmpty()) {
                    val msg = systemMessage(group.id, context.getString(R.string.group_chat_no_members))
                    repository.appendMessage(msg)
                    notifyMessage(onMessage, msg)
                    return@withLock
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
    }

    /** 更新群公告并写入群聊记录；公告非空时让所有成员依次阅读并回复确认。 */
    suspend fun updateAnnouncement(
        groupId: String,
        announcement: String,
        onStreaming: (GroupAgentProfile, String, String, String?) -> Unit = { _, _, _, _ -> },
        onStreamingEnd: (String) -> Unit = {},
        onMessage: suspend (GroupChatMessage) -> Unit = {}
    ) {
        val clean = announcement.trim().take(4000)
        val lock = groupLocks.getOrPut(groupId) { Mutex() }
        lock.withLock {
            val snap = repository.snapshot.value
            val group = snap.groups.firstOrNull { it.id == groupId } ?: return@withLock
            val updated = withTimeout(TURN_TIMEOUT_MS) {
                repository.updateAnnouncement(groupId, clean)
            } ?: run {
                val notice = systemMessage(
                    groupId,
                    context.getString(R.string.group_chat_stopped)
                )
                repository.appendMessage(notice)
                notifyMessage(onMessage, notice)
                return@withLock
            }
            if (updated == null) return@withLock
            val notice = if (clean.isBlank()) {
                context.getString(R.string.group_chat_announcement_cleared)
            } else {
                context.getString(R.string.group_chat_announcement_updated, clean)
            }
            val sys = systemMessage(groupId, notice)
            repository.appendMessage(sys)
            notifyMessage(onMessage, sys)
            if (clean.isBlank()) return@withLock
            val members = updated.memberIds.mapNotNull { id ->
                snap.agents.firstOrNull { it.id == id }
            }.filter { it.enabled }
            if (members.isEmpty()) return@withLock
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
    }

    private data class AgentOutcome(
        val agent: GroupAgentProfile,
        val message: GroupChatMessage?,
        val error: String?
    )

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

        val directTargets: List<GroupAgentProfile>
        val directTaskPrefix: String
        when {
            mention.all -> {
                directTargets = members.filter { it.id != commander.id }
                directTaskPrefix = "用户在群里 @全体 发言：\n$text\n\n请作为"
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
            targets.forEach { member ->
                runOne(group, member, members, currentMessages(group.id),
                    "用户在群里 @了你：\n$text\n\n请作为「${member.name}」回复。",
                    onStreaming, onStreamingEnd, onMessage)
            }
            return
        }
        val initialOutcomes = if (directTargets.isNotEmpty()) {
            directTargets.map { member ->
                val transcript = currentMessages(group.id)
                val task = buildString {
                    appendLine(directTaskPrefix + "「${member.name}」回复。")
                    if (directTaskPrefix.startsWith("用户在群里 @全体")) {
                        appendLine("请直接给出你的专业回复。")
                    }
                }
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
        onStreaming: (GroupAgentProfile, String, String, String?) -> Unit,
        onStreamingEnd: (String) -> Unit,
        onMessage: suspend (GroupChatMessage) -> Unit
    ) {
        var currentOutcomes = initialOutcomes
        var round = 0
        while (round < repository.snapshot.value.settings.normalized().maxRounds) {
            round++
            val task = buildCommanderTask(userText, currentOutcomes, round, isForced, members, commander)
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
            val commanderMessage = outcome.message ?: return
            val mentions = GroupChatMentions.parse(commanderMessage.content, members)
            val targets = if (mentions.all) {
                members.filter { it.id != commander.id }
            } else {
                mentions.memberIds
                    .mapNotNull { id -> members.firstOrNull { it.id == id } }
                    .filter { it.id != commander.id }
                    .distinctBy { it.id }
            }
            if (targets.isEmpty()) return
            currentOutcomes = targets.map { member ->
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
                    transcript = currentMessages(group.id),
                    task = taskForMember,
                    onStreaming = onStreaming,
                    onStreamingEnd = onStreamingEnd,
                    onMessage = onMessage
                )
            }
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
        commander: GroupAgentProfile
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
            appendLine(userText)
            appendLine(outcomeText)
            appendLine()
            if (isForced) {
                appendLine("请持续监控所有成员的活动和结果，不要偷懒。")
            } else {
                appendLine("请持续监控所有成员的活动和结果，不要偷懒。")
            }
            appendLine("请决定下一步操作：")
            appendLine("- 如果需要成员继续执行、重试失败任务或补充协作，请使用 @成员名 点名分配具体任务；")
            appendLine("- 成员执行失败、报错或被中断时，必须明确处理：重试、改派、换方案或在最终答复中说明失败原因；")
            appendLine("- 如果所有工作需要收尾，请直接给用户最终答复，不要再 @成员；")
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
                engine.runAgent(group, agent.effectiveModel(repository.snapshot.value.settings.normalized()), members, transcript, task).collect { event ->
                when (event) {
                    is GroupAgentRunEvent.Delta -> {
                        content = event.content
                        reasoning = event.reasoning
                        activity = null
                        onStreaming(agent, content, reasoning, activity)
                    }
                    is GroupAgentRunEvent.Activity -> {
                        activity = event.toolName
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
            }
        } catch (e: TimeoutCancellationException) {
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
            val msg = systemMessage(
                group.id,
                context.getString(R.string.group_chat_reply_failed, agent.name, error)
            )
            repository.appendMessage(msg)
            notifyMessage(onMessage, msg)
            return AgentOutcome(agent, null, error)
        }
        val finalContent = content.trim()
        if (finalContent.isEmpty()) {
            return AgentOutcome(agent, null, context.getString(R.string.group_chat_empty_reply))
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
            reasoning = reasoning.trim().takeIf { it.isNotEmpty() },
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
    }
}
