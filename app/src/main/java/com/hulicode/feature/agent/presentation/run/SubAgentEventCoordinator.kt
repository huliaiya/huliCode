package com.hulicode.feature.agent.presentation.run

import android.content.Context
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.notification.AgentNotificationKind
import com.hulicode.feature.agent.domain.notification.NotificationOutcome
import com.hulicode.feature.agent.domain.notification.PendingNotification
import com.hulicode.feature.agent.domain.repository.MessageRepository
import com.hulicode.feature.agent.domain.session.AgentRunLiveSnapshot
import com.hulicode.feature.agent.domain.session.AgentRunSnapshot
import com.hulicode.feature.agent.domain.session.AgentRunStateStore
import com.hulicode.feature.agent.domain.session.SessionUseCase
import com.hulicode.feature.agent.domain.subagent.SubAgentDigest
import com.hulicode.feature.agent.domain.subagent.SubAgentDigester
import com.hulicode.feature.agent.domain.subagent.SubAgentEvent
import com.hulicode.feature.agent.domain.subagent.SubAgentEventBus
import com.hulicode.feature.agent.domain.subagent.SubAgentEventType
import com.hulicode.feature.agent.domain.subagent.SubAgentOutputPreview
import com.hulicode.feature.agent.domain.subagent.SubAgentRunState
import com.hulicode.feature.agent.domain.subagent.SubAgentRunStateResolver
import com.hulicode.feature.agent.presentation.SubAgentCardState
import com.hulicode.feature.agent.presentation.SubAgentCardStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * 子代理事件协调器：维护子代理卡片状态，并把事件总线上的子代理事件翻译为运行请求与父会话通知。
 *
 * 运行准入、取消真空期与通知投递顺序仍由 [AgentRunManager] 掌握，这里只经构造时注入的回调进入。
 */
internal class SubAgentEventCoordinator(
    private val scope: CoroutineScope,
    private val sessionUseCase: SessionUseCase,
    private val subAgentEventBus: SubAgentEventBus,
    private val agentRunStateStore: AgentRunStateStore,
    private val messageRepository: MessageRepository,
    private val context: Context,
    private val startRun: suspend (parentSessionId: String, subSessionId: String, detail: String) -> Unit,
    private val deliverEvent: (sessionId: String, item: PendingNotification) -> Unit,
    private val isSessionActive: (sessionId: String) -> Boolean
) {

    private val _subAgentCards = MutableStateFlow<Map<String, SubAgentCardState>>(emptyMap())
    val subAgentCards: StateFlow<Map<String, SubAgentCardState>> = _subAgentCards.asStateFlow()

    /** 子会话 id -> 已发出的终态通知数，即该子代理第几次运行；被 send 唤醒续跑后递增。 */
    private val runCounters = ConcurrentHashMap<String, Int>()

    /** 运行中卡片展示流式输出片段的限频时间戳（仅由单收集协程读写）。 */
    private var lastLiveExcerptAt = 0L

    init {
        scope.launch {
            try {
                agentRunStateStore.states.collect { snapshots -> reconcileCardStates(snapshots) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 取消经 collect 尾调用补全时会以 KotlinNothingValueException 逃逸成未捕获异常，这里归位；
                // 其余真实异常同样不外泄到进程级处理器。
                FileLogger.w(TAG, "子代理卡片状态收集异常退出", e)
            }
        }
        scope.launch {
            try {
                agentRunStateStore.liveSnapshots.collect { liveSnapshots -> publishLiveExcerpts(liveSnapshots) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                FileLogger.w(TAG, "子代理实时输出收集异常退出", e)
            }
        }
    }

    fun markSubAgentRunning(subSessionId: String) {
        scope.launch {
            val session = runCatching { sessionUseCase.getSessionById(subSessionId) }.getOrNull()
            val card = SubAgentCardState(
                subSessionId = subSessionId,
                agentName = session?.subagentType?.takeIf { it.isNotBlank() && it != "subagent" },
                title = session?.title.orEmpty(),
                status = SubAgentCardStatus.RUNNING,
                startedAt = System.currentTimeMillis()
            )
            _subAgentCards.update { it + (subSessionId to card) }
        }
    }

    fun markSubAgentFinished(
        subSessionId: String,
        status: SubAgentCardStatus,
        digest: SubAgentDigest? = null
    ) {
        _subAgentCards.update { cards ->
            val previous = cards[subSessionId]
            val startedAt = previous?.startedAt ?: System.currentTimeMillis()
            val updated = cards + (
                subSessionId to SubAgentCardState(
                    subSessionId = subSessionId,
                    agentName = previous?.agentName,
                    title = previous?.title.orEmpty(),
                    status = status,
                    excerpt = digest?.excerpt ?: previous?.excerpt,
                    changedFiles = digest?.changedFiles?.takeIf { it.isNotEmpty() } ?: previous?.changedFiles.orEmpty(),
                    elapsedMs = System.currentTimeMillis() - startedAt,
                    startedAt = startedAt
                )
                )
            if (updated.size > MAX_SUBAGENT_CARDS) {
                updated.entries.sortedByDescending { it.value.startedAt }
                    .take(MAX_SUBAGENT_CARDS).associate { it.key to it.value }
            } else {
                updated
            }
        }
    }

    suspend fun spawnSubAgentWorkflow(event: SubAgentEvent) {
        val parentSession = sessionUseCase.getSessionById(event.parentSessionId)
        if (parentSession == null) {
            FileLogger.w(TAG, "子代理父会话不存在: ${event.parentSessionId}")
            subAgentEventBus.release(event.subSessionId)
            return
        }
        if (sessionUseCase.getSessionById(event.subSessionId) == null) {
            FileLogger.w(TAG, "子代理会话已被删除，跳过启动: ${event.subSessionId}")
            subAgentEventBus.release(event.subSessionId)
            return
        }
        if (isSessionActive(event.subSessionId)) return

        startRun(event.parentSessionId, event.subSessionId, event.detail)
    }

    fun enqueueSubAgentNotification(event: SubAgentEvent) {
        scope.launch {
            val title = sessionUseCase.getSessionById(event.subSessionId)?.title ?: context.getString(R.string.subagent_card_default_agent)
            val digest = if (event.type == SubAgentEventType.COMPLETED) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        SubAgentDigester.digest(messageRepository.getMessagesBySessionOnce(event.subSessionId))
                    }
                        .onFailure { FileLogger.w(TAG, "子代理结果摘要提取失败: ${event.subSessionId}", it) }
                        .getOrNull()
                }
            } else {
                null
            }
            markSubAgentFinished(
                subSessionId = event.subSessionId,
                status = if (event.type == SubAgentEventType.FAILED) {
                    SubAgentCardStatus.FAILED
                } else {
                    SubAgentCardStatus.COMPLETED
                },
                digest = digest
            )
            notifyParentSubAgentFinished(
                parentSessionId = event.parentSessionId,
                subSessionId = event.subSessionId,
                title = title,
                outcome = if (event.type == SubAgentEventType.FAILED) {
                    NotificationOutcome.FAILED
                } else {
                    NotificationOutcome.COMPLETED
                },
                detail = event.detail.takeIf { it.isNotBlank() && event.type == SubAgentEventType.FAILED },
                resultExcerpt = digest?.excerpt,
                changedFiles = digest?.changedFiles.orEmpty(),
                changedFileCount = digest?.changedFileCount,
                errorCode = event.errorCode,
                runIndex = nextRun(event.subSessionId)
            )
        }
    }

    /** 同一子代理每次终态通知分配一个递增的运行序号；父代理据此把 error 与唤醒后的 completed 对上账。 */
    private fun nextRun(subSessionId: String): Int = runCounters.merge(subSessionId, 1) { a, b -> a + b } ?: 1

    /** 子会话已删除或全部停止时清掉运行序号，避免按 id 累计到不存在的会话上。 */
    fun forgetSubAgent(subSessionId: String) {
        runCounters.remove(subSessionId)
    }

    suspend fun deliverMessageToSubAgent(event: SubAgentEvent) {
        val senderTitle = sessionUseCase.getSessionById(event.parentSessionId)?.title ?: context.getString(R.string.chat_main_session_title)
        deliverAgentMessage(
            recipientSessionId = event.subSessionId,
            senderSessionId = event.parentSessionId,
            senderTitle = senderTitle,
            message = event.detail,
            fromParent = true
        )
    }

    suspend fun deliverMessageToParent(event: SubAgentEvent) {
        val senderTitle = sessionUseCase.getSessionById(event.subSessionId)?.title ?: context.getString(R.string.subagent_card_default_agent)
        deliverAgentMessage(
            recipientSessionId = event.parentSessionId,
            senderSessionId = event.subSessionId,
            senderTitle = senderTitle,
            message = event.detail,
            fromParent = false
        )
    }

    private suspend fun deliverAgentMessage(
        recipientSessionId: String,
        senderSessionId: String,
        senderTitle: String,
        message: String,
        fromParent: Boolean
    ) {
        if (message.isBlank()) return
        if (sessionUseCase.getSessionById(recipientSessionId) == null) return
        val item = PendingNotification(
            kind = AgentNotificationKind.AGENT_MESSAGE,
            sourceId = senderSessionId,
            title = senderTitle,
            outcome = NotificationOutcome.COMPLETED,
            message = message,
            fromParent = fromParent
        )
        deliverEvent(recipientSessionId, item)
    }

    suspend fun notifyParentSubAgentStopped(
        parentSessionId: String,
        subSessionId: String,
        title: String,
        detail: String
    ) {
        notifyParentSubAgentFinished(
            parentSessionId = parentSessionId,
            subSessionId = subSessionId,
            title = title,
            outcome = NotificationOutcome.STOPPED,
            detail = detail,
            runIndex = nextRun(subSessionId)
        )
    }

    suspend fun notifyParentSubAgentFinished(
        parentSessionId: String,
        subSessionId: String,
        title: String,
        outcome: NotificationOutcome,
        detail: String?,
        resultExcerpt: String? = null,
        changedFiles: List<String> = emptyList(),
        changedFileCount: Int? = null,
        errorCode: String? = null,
        runIndex: Int? = null
    ) {
        val item = PendingNotification(
            kind = AgentNotificationKind.SUBAGENT,
            sourceId = subSessionId,
            title = title,
            outcome = outcome,
            detail = detail,
            resultExcerpt = resultExcerpt,
            changedFiles = changedFiles,
            changedFileCount = changedFileCount,
            errorCode = errorCode,
            runIndex = runIndex
        )
        deliverEvent(parentSessionId, item)
    }

    /**
     * 用运行快照校正卡片状态：覆盖 send 唤醒续跑（回到运行中）与用户手动停止（转入已停止）
     * 等事件路径未覆盖的迁移；终态摘要仍由事件路径写入，状态未变化时不动卡片。
     */
    private fun reconcileCardStates(snapshots: Map<String, AgentRunSnapshot>) {
        if (snapshots.isEmpty()) return
        val activeIds = subAgentEventBus.activeSubSessionIds.value
        _subAgentCards.update { cards ->
            if (cards.isEmpty()) return@update cards
            var changed = false
            val updated = cards.mapValues { (id, card) ->
                val snapshot = snapshots[id] ?: return@mapValues card
                val active = id in activeIds
                val resolved = SubAgentRunStateResolver.resolve(
                    active = active,
                    snapshot = snapshot,
                    terminalEventState = subAgentEventBus.terminalStates.value[id]
                ).toCardStatus()
                // 终态卡片遇到同一轮尚未落终态的旧运行快照不回头；只有新一轮（startedAt 更新）才回到运行中
                val status = if (resolved == SubAgentCardStatus.RUNNING &&
                    card.status != SubAgentCardStatus.RUNNING && !active
                ) {
                    val runStartedAt = snapshot.startedAt
                    if (runStartedAt != null && runStartedAt <= card.startedAt) card.status else resolved
                } else {
                    resolved
                }
                if (status == card.status) return@mapValues card
                changed = true
                val running = status == SubAgentCardStatus.RUNNING
                val runStartedAt = snapshot.startedAt
                val runFinishedAt = snapshot.finishedAt
                card.copy(
                    status = status,
                    excerpt = if (running) null else card.excerpt,
                    changedFiles = if (running) emptyList() else card.changedFiles,
                    elapsedMs = when {
                        running -> null
                        runStartedAt != null && runFinishedAt != null ->
                            (runFinishedAt - runStartedAt).coerceAtLeast(0)
                        else -> card.elapsedMs
                    },
                    startedAt = if (running) runStartedAt ?: System.currentTimeMillis() else card.startedAt
                )
            }
            if (changed) updated else cards
        }
    }

    /** 运行中的卡片展示流式正文的最新片段（限频），保持卡片折叠、不往主对话刷消息。 */
    private fun publishLiveExcerpts(liveSnapshots: Map<String, AgentRunLiveSnapshot>) {
        val cards = _subAgentCards.value
        if (cards.isEmpty() || liveSnapshots.isEmpty()) return
        val now = System.currentTimeMillis()
        if (now - lastLiveExcerptAt < LIVE_EXCERPT_MIN_INTERVAL_MS) return
        val previews = cards.mapNotNull { (id, card) ->
            if (card.status != SubAgentCardStatus.RUNNING) return@mapNotNull null
            val preview = SubAgentOutputPreview.tail(liveSnapshots[id]?.content, LIVE_EXCERPT_MAX_CHARS)
                ?: return@mapNotNull null
            if (preview == card.excerpt) null else id to preview
        }
        if (previews.isEmpty()) return
        lastLiveExcerptAt = now
        val previewById = previews.toMap()
        _subAgentCards.update { current ->
            current.mapValues { (id, card) ->
                val preview = previewById[id] ?: return@mapValues card
                if (card.status == SubAgentCardStatus.RUNNING) card.copy(excerpt = preview) else card
            }
        }
    }

    private fun SubAgentRunState.toCardStatus(): SubAgentCardStatus = when (this) {
        SubAgentRunState.RUNNING -> SubAgentCardStatus.RUNNING
        SubAgentRunState.COMPLETED -> SubAgentCardStatus.COMPLETED
        SubAgentRunState.FAILED -> SubAgentCardStatus.FAILED
        SubAgentRunState.STOPPED -> SubAgentCardStatus.STOPPED
    }

    private companion object {
        // 日志标签沿用拆分前的名字，既有日志过滤仍能命中。
        const val TAG = "AgentRunManager"
        const val MAX_SUBAGENT_CARDS = 50
        const val LIVE_EXCERPT_MIN_INTERVAL_MS = 400L
        const val LIVE_EXCERPT_MAX_CHARS = 240
    }
}
