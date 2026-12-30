package com.hulicode.feature.agent.presentation.run

import com.hulicode.feature.agent.presentation.StreamingAssistantMessage
import com.hulicode.feature.agent.presentation.hasVisibleContent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class StreamingAssistantStore(
    private val maxRetainedSessions: Int = 8,
    private val maxRetainedChars: Long = 1_000_000
) {
    private val lock = Any()
    private val runs = mutableMapOf<String, Any>()
    private val runningCommands = mutableSetOf<String>()
    private val selectedSessions = mutableMapOf<Any, String>()
    private val _messages = MutableStateFlow<Map<String, StreamingAssistantMessage>>(emptyMap())
    val messages: StateFlow<Map<String, StreamingAssistantMessage>> = _messages.asStateFlow()

    fun startRun(sessionId: String, token: Any) = synchronized(lock) {
        runs[sessionId] = token
    }

    fun finishRun(sessionId: String, token: Any, finishedAt: Long? = null) = synchronized(lock) {
        if (runs[sessionId] !== token) return@synchronized
        runs.remove(sessionId)
        val current = _messages.value[sessionId]
        val messages = when {
            current == null -> _messages.value
            !current.settled -> _messages.value - sessionId
            current.reasoningStartMs != null && current.reasoningEndMs == null && finishedAt != null ->
                _messages.value + (sessionId to current.copy(reasoningEndMs = finishedAt))
            else -> _messages.value
        }
        _messages.value = trimLocked(messages)
    }

    fun setCommandRunning(sessionId: String, running: Boolean) = synchronized(lock) {
        if (running) runningCommands.add(sessionId) else runningCommands.remove(sessionId)
        _messages.value = trimLocked(_messages.value)
    }

    fun setSelectedSession(ownerToken: Any, sessionId: String?) = synchronized(lock) {
        if (sessionId == null) selectedSessions.remove(ownerToken)
        else selectedSessions[ownerToken] = sessionId
        _messages.value = trimLocked(_messages.value)
    }

    fun update(
        sessionId: String,
        messageId: String,
        transform: (StreamingAssistantMessage) -> StreamingAssistantMessage
    ) = synchronized(lock) {
        // settled（停止结算/定稿）后迟到 delta 不得覆盖：覆盖后 markPersisted
        // 全等校验永远失败、ack 永久卡死，大文本尾巴长期驻留。
        val existing = _messages.value[sessionId]?.takeIf { it.messageId == messageId }
        if (existing?.settled == true) return@synchronized
        val current = existing ?: StreamingAssistantMessage(sessionId, messageId)
        val updated = transform(current)
        if (updated == current) return@synchronized
        _messages.value = trimLocked(_messages.value + (sessionId to updated))
    }

    fun updateIfPresent(
        sessionId: String,
        messageId: String?,
        transform: (StreamingAssistantMessage) -> StreamingAssistantMessage
    ) = synchronized(lock) {
        val current = _messages.value[sessionId]?.takeIf { it.messageId == messageId }
            ?: return@synchronized
        if (current.settled) return@synchronized
        val updated = transform(current)
        if (updated == current) return@synchronized
        _messages.value = trimLocked(_messages.value + (sessionId to updated))
    }

    fun markPersisted(
        sessionId: String,
        messageId: String,
        content: String,
        reasoning: String
    ) = synchronized(lock) {
        // 内容全等校验保留：收集器落库的原文不能把同 id 的停止结算版误标
        // persisted（尾巴会先于结算版落库被撤）。settled 后 update 已被
        // 守卫冻结，结算版内容不会再被迟到 delta 改掉，全等校验可达。
        val current = _messages.value[sessionId]?.takeIf {
            it.messageId == messageId && it.content == content && it.reasoning == reasoning && !it.persisted
        } ?: return@synchronized
        val messages = (_messages.value - sessionId) + (sessionId to current.copy(persisted = true))
        _messages.value = trimLocked(messages)
    }

    fun acknowledgeRenderedAssistant(sessionId: String, messageId: String) = synchronized(lock) {
        val current = _messages.value[sessionId] ?: return@synchronized
        if (current.messageId == messageId && current.settled) {
            _messages.value = _messages.value - sessionId
        }
    }

    fun settlePartial(
        sessionId: String,
        stoppedText: String,
        stoppedAt: Long,
        hasRunningTools: Boolean
    ): StreamingAssistantMessage? = synchronized(lock) {
        val current = _messages.value[sessionId] ?: return@synchronized null
        // 已定稿但未落库时点停止：返回快照供停止路径落库，不能返回 null
        // 让收集器被取消后尾巴永久卡死；已落库则无需再结算。
        if (current.settled) return@synchronized current.takeIf { !it.persisted }
        if (hasRunningTools || (current.content.isEmpty() && current.reasoning.isEmpty())) {
            _messages.value = _messages.value - sessionId
            return@synchronized null
        }
        val partial = current.content.trimEnd()
        val stopped = current.copy(
            content = if (partial.isNotEmpty()) "$partial\n\n$stoppedText" else stoppedText,
            reasoning = current.reasoning.takeIf { it.hasVisibleContent() }.orEmpty(),
            settled = true,
            persisted = false,
            reasoningEndMs = current.reasoningStartMs?.let { current.reasoningEndMs ?: stoppedAt }
        )
        _messages.value = _messages.value + (sessionId to stopped)
        stopped
    }

    fun clear(sessionId: String, keepSettled: Boolean = false) = synchronized(lock) {
        clearLocked(sessionId, keepSettled)
    }

    fun clearSession(sessionId: String) = synchronized(lock) {
        runs.remove(sessionId)
        runningCommands.remove(sessionId)
        clearLocked(sessionId, keepSettled = false)
    }

    fun clearAll() = synchronized(lock) {
        runs.clear()
        runningCommands.clear()
        _messages.value = emptyMap()
    }

    private fun clearLocked(sessionId: String, keepSettled: Boolean) {
        if (!keepSettled || _messages.value[sessionId]?.settled != true) {
            _messages.value = _messages.value - sessionId
        }
    }

    private fun trimLocked(
        messages: Map<String, StreamingAssistantMessage>
    ): Map<String, StreamingAssistantMessage> {
        if (messages.isEmpty()) return messages
        val protectedSessions = if (selectedSessions.isEmpty()) emptySet() else selectedSessions.values.toSet()
        fun isCandidate(message: StreamingAssistantMessage): Boolean =
            message.settled && message.persisted && message.sessionId !in runs &&
                message.sessionId !in runningCommands && message.sessionId !in protectedSessions
        var sessions = 0
        var chars = 0L
        for (message in messages.values) {
            if (!isCandidate(message)) continue
            sessions++
            chars += message.content.length.toLong() + message.reasoning.length
        }
        if (sessions <= maxRetainedSessions && chars <= maxRetainedChars) return messages
        val retained = messages.toMutableMap()
        for (message in messages.values) {
            if (sessions <= maxRetainedSessions && chars <= maxRetainedChars) break
            if (!isCandidate(message)) continue
            retained.remove(message.sessionId)
            sessions--
            chars -= message.content.length.toLong() + message.reasoning.length
        }
        return retained
    }
}
