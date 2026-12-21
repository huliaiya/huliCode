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
            val members = group.memberIds.mapNotNull { id -> snap.agents.firstOrNull { it.id == id } }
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
                handleUserMessage(
                    group = group,
                    members = members,
                    text = clean,
                    forceCommander = forceCommander,
                    onStreaming = onStreaming,
                    onStreamingEnd = onStreamingEnd,
                    onMessage = onMessage
                )
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    val msg = systemMessage(group.id, context.getString(R.string.group_chat_stopped))
                    repository.appendMessage(msg)
                    runCatching { onMessage(msg) }
                }
                throw e
            }
        }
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
                    runOne(group, member, members, transcript, task, onStreaming, onStreamingEnd, onMessage)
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
                    runOne(group, member, members, transcript, task, onStreaming, onStreamingEnd, onMessage)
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
                    group, cmd, members, currentMessages(group.id), dispatchTask,
                    onStreaming, onStreamingEnd, onMessage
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
                    runOne(group, member, members, transcript, task, onStreaming, onStreamingEnd, onMessage)
                }
                val synthesisTask = "成员们已完成你派发的任务。请根据群聊记录汇总成给用户的最终答复，合并要点、分歧和下一步；不要编造成员未说过的内容。"
                runOne(
                    group, cmd, members, currentMessages(group.id), synthesisTask,
                    onStreaming, onStreamingEnd, onMessage
                )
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
    ): GroupChatMessage? {
        onStreaming(agent, "", "", null)
        var content = ""
        var reasoning = ""
        var activity: String? = null
        var error: String? = null
        try {
            engine.runAgent(group, agent, members, transcript, task).collect { event ->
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
        } catch (e: CancellationException) {
            throw e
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
            senderAvatarImagePath = agent.avatarImagePath,
            senderColorArgb = agent.colorArgb,
            content = finalContent,
            reasoning = reasoning.trim().takeIf { it.isNotEmpty() },
            timestamp = System.currentTimeMillis()
        )
        repository.appendMessage(message)
        notifyMessage(onMessage, message)
        return message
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
    }
}
