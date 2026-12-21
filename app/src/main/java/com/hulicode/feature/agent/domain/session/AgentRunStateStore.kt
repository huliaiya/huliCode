package com.hulicode.feature.agent.domain.session

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/** 会话当前或最近一轮 AI 运行的快照；[running] 为 false 时 [status] 是终态。 */
data class AgentRunSnapshot(
    val sessionId: String,
    val running: Boolean,
    val status: String,
    val error: String? = null,
    val startedAt: Long? = null,
    val finishedAt: Long? = null
)

/** 工具执行中的实时信息，供聊天页之外的通道（如 IM 桥接）增量展示。 */
data class AgentRunLiveTool(
    val messageId: String,
    val toolName: String,
    val toolArgs: String = "",
    val output: String = ""
)

/**
 * 当前轮次的实时输出快照：流式助手正文/思考，以及正在执行或准备执行的工具。
 * 只存最近一次快照，不携带历史消息；轮次结束后保留最后一份，供异步消费方补发，
 * 下一次 [AgentRunStateStore.started] 时清空。
 */
data class AgentRunLiveSnapshot(
    val messageId: String? = null,
    val content: String = "",
    val reasoning: String = "",
    val preparingTool: String? = null,
    val runningTools: List<AgentRunLiveTool> = emptyList()
)

/** 运行状态变化事件；页面桥据此推送 chat.run.started / chat.run.finished。 */
sealed interface AgentRunEvent {
    val sessionId: String

    data class Started(
        override val sessionId: String,
        val startedAt: Long
    ) : AgentRunEvent

    data class Finished(
        override val sessionId: String,
        val status: String,
        val error: String?,
        val finishedAt: Long
    ) : AgentRunEvent
}

/**
 * 跨进程/页面共享的 AI 运行状态。
 *
 * 只记录轮次开始与结束，不保存消息正文；流式内容仍由聊天页自己的状态流维护。
 * 插件页面用它判断「这一轮是否还在跑」，避免只靠 hook 或固定轮询。
 */
@Singleton
class AgentRunStateStore @Inject constructor() {

    private val _states = MutableStateFlow<Map<String, AgentRunSnapshot>>(emptyMap())
    val states: StateFlow<Map<String, AgentRunSnapshot>> = _states.asStateFlow()

    private val _events = MutableSharedFlow<AgentRunEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<AgentRunEvent> = _events.asSharedFlow()

    private val _liveSnapshots = MutableStateFlow<Map<String, AgentRunLiveSnapshot>>(emptyMap())
    val liveSnapshots: StateFlow<Map<String, AgentRunLiveSnapshot>> = _liveSnapshots.asStateFlow()

    fun started(sessionId: String) {
        val now = System.currentTimeMillis()
        _liveSnapshots.update { it - sessionId }
        // update{} 是 CAS 循环：多会话/子代理在不同线程并发 started/finished 时不会丢失更新。
        _states.update { current ->
            current + (sessionId to AgentRunSnapshot(
                sessionId = sessionId,
                running = true,
                status = "running",
                startedAt = now
            ))
        }
        _events.tryEmit(AgentRunEvent.Started(sessionId, now))
    }

    fun finished(sessionId: String, status: String, error: String?) {
        val now = System.currentTimeMillis()
        _states.update { current ->
            current + (sessionId to AgentRunSnapshot(
                sessionId = sessionId,
                running = false,
                status = status,
                error = error,
                startedAt = current[sessionId]?.startedAt,
                finishedAt = now
            ))
        }
        _events.tryEmit(AgentRunEvent.Finished(sessionId, status, error, now))
    }

    fun snapshot(sessionId: String): AgentRunSnapshot? = _states.value[sessionId]

    fun liveSnapshot(sessionId: String): AgentRunLiveSnapshot? = _liveSnapshots.value[sessionId]

    fun updateLive(sessionId: String, snapshot: AgentRunLiveSnapshot) {
        _liveSnapshots.update { current ->
            if (current[sessionId] == snapshot) current else current + (sessionId to snapshot)
        }
    }

    fun clearLive(sessionId: String) {
        _liveSnapshots.update { it - sessionId }
    }

    fun clearAllLive() {
        if (_liveSnapshots.value.isNotEmpty()) _liveSnapshots.value = emptyMap()
    }

    /** 等到该会话不在运行；[timeoutMs] 内未结束返回最后一次快照。 */
    suspend fun awaitIdle(sessionId: String, timeoutMs: Long): AgentRunSnapshot? {
        val current = _states.value[sessionId]
        if (current?.running != true) return current
        return withTimeoutOrNull(timeoutMs) {
            _states.map { it[sessionId] }.first { it?.running != true }
        } ?: _states.value[sessionId]
    }
}
