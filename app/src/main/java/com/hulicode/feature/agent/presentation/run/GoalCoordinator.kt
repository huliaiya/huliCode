package com.hulicode.feature.agent.presentation.run

import android.content.Context
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.model.AgentMode
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.domain.model.GoalStatus
import com.hulicode.feature.agent.domain.preferences.AgentRuntimeSettings
import com.hulicode.feature.agent.domain.session.ChatObservationEvents
import com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.hulicode.feature.agent.domain.session.SessionUseCase
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.execution.domain.BackendExecutionContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * /goal 的持续目标协调器：目标文本、暂停/恢复/清除与轮次结束后的续跑判定。
 *
 * 运行上下文解析、拒绝运行与续跑入队仍由 [AgentRunManager] 执行，这里只经构造时注入的回调进入。
 */
internal class GoalCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val sessionUseCase: SessionUseCase,
    private val messagePersistenceUseCase: MessagePersistenceUseCase,
    private val generalSettingsRepository: AgentRuntimeSettings,
    private val observationEvents: ChatObservationEvents,
    private val resolveRunContext: suspend (sessionId: String) -> RunContext?,
    private val rejectRun: (sessionId: String) -> Job,
    private val enqueueGoalTurn: (sessionId: String, workspacePath: String, prompt: String) -> Unit,
    private val hasQueuedRequests: (sessionId: String) -> Boolean,
    private val holdKeepalive: () -> Unit = {},
    private val releaseKeepalive: () -> Unit = {}
) {

    private val goalEmptyTurnCounts = ConcurrentHashMap<String, Int>()

    /** Pro 模式每会话累计自动重试次数与待执行的重试任务（暂停/清除时取消，手动停止不被拉起）。 */
    private val goalProRetryCounts = ConcurrentHashMap<String, Int>()
    private val goalProRetryJobs = ConcurrentHashMap<String, Job>()

    /** 重试 job 的登记/取消与保活持有同锁，避免取消与新建交错出无人登记的 job。 */
    private val goalProRetryLock = Any()
    private val goalBudgetWarned = ConcurrentHashMap.newKeySet<String>()

    /**
     * 目标入口的游离 launch 兜底：暂停按钮走这里，查库/落库抛错此前无人接，
     * 直接变未捕获异常闪退。取消原样上抛，其余记日志。
     */
    private fun launchGuarded(name: String, sessionId: String, block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w("AgentRunManager", "目标$name 失败: sid=$sessionId", e)
            }
        }
    }

    /** /goal：管理指定会话的持续目标。 */
    fun setSessionGoal(sessionId: String, rawArgs: String) {
        launchGuarded("设置", sessionId) {
            val runContext = resolveRunContext(sessionId)
            if (runContext == null) {
                rejectRun(sessionId)
                return@launchGuarded
            }
            var followUp: (() -> Unit)? = null
            withContext(BackendExecutionContext.bind(runContext.backend, runContext.workspace)) {
                handleSetSessionGoal(sessionId, rawArgs, runContext.workspacePath) { goalPrompt, root ->
                    followUp = { enqueueGoalTurn(sessionId, root, goalPrompt) }
                }
            }
            followUp?.invoke()
        }
    }

    fun setGoalPaused(sessionId: String, paused: Boolean) {
        launchGuarded(if (paused) "暂停" else "恢复", sessionId) {
            val runContext = resolveRunContext(sessionId)
            if (runContext == null) {
                rejectRun(sessionId)
                return@launchGuarded
            }
            withContext(BackendExecutionContext.bind(runContext.backend, runContext.workspace)) {
                if (paused) {
                    pauseGoal(sessionId)
                } else {
                    var followUp: (() -> Unit)? = null
                    resumeGoal(sessionId) { goalPrompt, root ->
                        followUp = { enqueueGoalTurn(sessionId, root, goalPrompt) }
                    }
                    followUp?.invoke()
                }
            }
        }
    }

    fun clearGoal(sessionId: String) {
        launchGuarded("清除", sessionId) {
            val runContext = resolveRunContext(sessionId)
            if (runContext == null) {
                rejectRun(sessionId)
                return@launchGuarded
            }
            withContext(BackendExecutionContext.bind(runContext.backend, runContext.workspace)) {
                clearGoalInternal(sessionId)
            }
        }
    }

    suspend fun handleSetSessionGoal(
        sessionId: String,
        rawArgs: String,
        workspacePath: String = "",
        onStartTurn: (prompt: String, workspacePath: String) -> Unit
    ) {
        val session = sessionUseCase.getSessionById(sessionId) ?: return
        val resolvedRoot = BackendExecutionContext.binding()?.workspace?.path
            ?: workspacePath.ifBlank { session.workspacePath }
        val arg = rawArgs.trim()
        when {
            arg.isEmpty() -> persistGoalNotice(sessionId, goalSummary(session))
            arg.equals("clear", ignoreCase = true) || arg.equals("off", ignoreCase = true) -> clearGoalInternal(sessionId)
            arg.equals("pause", ignoreCase = true) -> pauseGoal(sessionId)
            arg.equals("resume", ignoreCase = true) -> resumeGoal(sessionId) { prompt, _ ->
                onStartTurn(prompt, resolvedRoot)
            }
            else -> setGoalText(sessionId, session, arg) { prompt, _ ->
                onStartTurn(prompt, resolvedRoot)
            }
        }
    }

    /**
     * 清掉某会话的全部 Goal 运行时残留（空转计数/Pro 重试计数与待执行 job/预算警告）。
     * 目标完成（goalStatus 工具改状态）、受阻、耗尽、清除、换新目标、会话消失时都必须走这里，
     * 否则旧计数会串到下一个目标（重试延迟被旧次数放大、预算警告不再发、空转提前受阻）。
     */
    private fun clearGoalRuntimeState(sessionId: String) {
        cancelProRetry(sessionId)
        goalProRetryCounts.remove(sessionId)
        goalBudgetWarned.remove(sessionId)
        goalEmptyTurnCounts.remove(sessionId)
    }

    fun resetGoalEmptyTurns(sessionId: String) {
        goalEmptyTurnCounts.remove(sessionId)
    }

    fun clearGoalEmptyTurns() {
        goalEmptyTurnCounts.clear()
    }

    suspend fun maybeQueueGoalContinuation(sessionId: String, isGoalTurn: Boolean, hadActivity: Boolean) {
        val session = sessionUseCase.getSessionById(sessionId) ?: run {
            clearGoalRuntimeState(sessionId); return
        }
        val goal = session.goal?.takeIf { it.isNotBlank() } ?: run {
            clearGoalRuntimeState(sessionId); return
        }
        if (session.goalStatus != GoalStatus.ACTIVE) {
            // 已完成/暂停/受阻/耗尽：清残留（暂停保留计数供恢复时延续的语义已取消，
            // 恢复后从干净状态续跑，避免旧空转计数让恢复后一轮就受阻）。
            if (session.goalStatus != GoalStatus.PAUSED) clearGoalRuntimeState(sessionId)
            return
        }
        if (hasQueuedRequests(sessionId)) return
        val proMode = generalSettingsRepository.goalProMode()
        if (isGoalTurn) {
            if (hadActivity || proMode) {
                goalEmptyTurnCounts.remove(sessionId)
            } else {
                val n = (goalEmptyTurnCounts[sessionId] ?: 0) + 1
                if (n >= MAX_GOAL_EMPTY_TURNS) {
                    clearGoalRuntimeState(sessionId)
                    sessionUseCase.updateGoalStatus(sessionId, GoalStatus.BLOCKED)
                    persistGoalNotice(
                        sessionId,
                        context.getString(R.string.goal_blocked_no_progress_notice, MAX_GOAL_EMPTY_TURNS) +
                            context.getString(R.string.goal_resume_or_clear_hint)
                    )
                    return
                }
                goalEmptyTurnCounts[sessionId] = n
            }
        }
        val maxTurns = generalSettingsRepository.goalMaxTurns()
        val maxTokens = generalSettingsRepository.goalMaxTokens()
        val usedTokens = (session.totalInputTokens - session.goalStartInputTokens).coerceAtLeast(0) +
            (session.totalOutputTokens - session.goalStartOutputTokens).coerceAtLeast(0)
        if (GoalProPolicy.budgetNearlyExhausted(session.goalTurnCount, maxTurns, usedTokens.toLong(), maxTokens.toLong()) &&
            goalBudgetWarned.add(sessionId)
        ) {
            persistGoalNotice(
                sessionId,
                context.getString(
                    R.string.goal_pro_budget_warning_notice,
                    session.goalTurnCount, maxTurns, usedTokens, maxTokens
                )
            )
        }
        if (session.goalTurnCount >= maxTurns || usedTokens >= maxTokens) {
            clearGoalRuntimeState(sessionId)
            sessionUseCase.updateGoalStatus(sessionId, GoalStatus.EXHAUSTED)
            persistGoalNotice(
                sessionId,
                context.getString(R.string.goal_budget_exhausted_notice, maxTurns, maxTokens) +
                    context.getString(R.string.goal_resume_or_clear_hint)
            )
            return
        }
        sessionUseCase.incrementGoalTurn(sessionId)
        enqueueGoalTurn(sessionId, session.workspacePath, buildGoalPrompt(goal, session.goalTurnCount + 1))
    }

    /**
     * 目标轮次失败后的 Pro 模式自动重试：Pro 关时什么都不做（旧行为）；
     * Pro 开时除不可重试错误外，退避后保留完整上下文重新续跑，直到完成/手动停止/预算耗尽。
     */
    suspend fun maybeQueueGoalProRetry(sessionId: String, error: String?, reasonCode: String?) {
        if (!generalSettingsRepository.goalProMode()) return
        val session = sessionUseCase.getSessionById(sessionId) ?: run {
            clearGoalRuntimeState(sessionId); return
        }
        val goal = session.goal?.takeIf { it.isNotBlank() } ?: run {
            clearGoalRuntimeState(sessionId); return
        }
        if (session.goalStatus != GoalStatus.ACTIVE) {
            if (session.goalStatus != GoalStatus.PAUSED) clearGoalRuntimeState(sessionId)
            return
        }
        if (hasQueuedRequests(sessionId)) return
        val errorText = error?.takeIf { it.isNotBlank() } ?: reasonCode.orEmpty()
        if (GoalProPolicy.isNonRetryable(errorText, reasonCode)) {
            clearGoalRuntimeState(sessionId)
            sessionUseCase.updateGoalStatus(sessionId, GoalStatus.BLOCKED)
            persistGoalNotice(
                sessionId,
                context.getString(R.string.goal_pro_non_retryable_notice, errorText.take(300)) +
                    context.getString(R.string.goal_resume_or_clear_hint)
            )
            return
        }
        val maxTurns = generalSettingsRepository.goalMaxTurns()
        val maxTokens = generalSettingsRepository.goalMaxTokens()
        val usedTokens = (session.totalInputTokens - session.goalStartInputTokens).coerceAtLeast(0) +
            (session.totalOutputTokens - session.goalStartOutputTokens).coerceAtLeast(0)
        if (session.goalTurnCount >= maxTurns || usedTokens >= maxTokens) {
            clearGoalRuntimeState(sessionId)
            sessionUseCase.updateGoalStatus(sessionId, GoalStatus.EXHAUSTED)
            persistGoalNotice(
                sessionId,
                context.getString(R.string.goal_budget_exhausted_notice, maxTurns, maxTokens) +
                    context.getString(R.string.goal_resume_or_clear_hint)
            )
            return
        }
        val retryCount = (goalProRetryCounts[sessionId] ?: 0) + 1
        goalProRetryCounts[sessionId] = retryCount
        val delayMs = GoalProPolicy.delayMs(retryCount, errorText)
        persistGoalNotice(
            sessionId,
            context.getString(
                R.string.goal_pro_retry_notice,
                retryCount, (delayMs / 1000).toInt(), errorText.take(200)
            )
        )
        // 退避期间没有活跃会话，持有保活防退后台被冻结/回收导致重试永不触发；
        // 重试 job 结束（含取消）配对释放，新轮次已先 acquire，计数不归零。
        // 释放挂 invokeOnCompletion 而非 job 体内 finally：job 在 body 首次
        // 调度前被取消（暂停/清除/停全部紧随其后）时 body 根本不执行，
        // finally 永不触发，保活计数就此泄漏；invokeOnCompletion 对
        // 未启动即取消的 job 也保证恰好回调一次。
        synchronized(goalProRetryLock) {
            goalProRetryJobs.remove(sessionId)?.cancel()
            val job = scope.launch(start = CoroutineStart.LAZY) {
                delay(delayMs)
                // 退避期间用户暂停/清除/关 Pro/目标完成，都不再拉起。
                if (!generalSettingsRepository.goalProMode()) return@launch
                val current = sessionUseCase.getSessionById(sessionId) ?: return@launch
                if (current.goalStatus != GoalStatus.ACTIVE || current.goal != goal) return@launch
                if (hasQueuedRequests(sessionId)) return@launch
                sessionUseCase.incrementGoalTurn(sessionId)
                enqueueGoalTurn(
                    sessionId,
                    current.workspacePath,
                    buildGoalPrompt(goal, current.goalTurnCount + 1) +
                        "\n【Pro 模式自动重试 · 第 $retryCount 次】上一轮因错误中断：${errorText.take(300)}\n" +
                        GoalProPolicy.strategyHint(retryCount) +
                        "保留全部上下文与已完成工作，不要从头开始。"
                )
            }
            goalProRetryJobs[sessionId] = job
            try {
                holdKeepalive()
            } catch (e: Exception) {
                goalProRetryJobs.remove(sessionId, job)
                job.cancel()
                throw e
            }
            // 完成（含调度前取消、body 抛错）按身份摘登记：此前已完成 job
            // 永久留在表里，取消/替换路径还会对它重复 cancel。先登记再挂
            // 回调，job 若已完成回调立即触发也能摘掉刚登记的自己。
            job.invokeOnCompletion {
                goalProRetryJobs.remove(sessionId, job)
                releaseKeepalive()
            }
            job.start()
        }
    }

    fun cancelAllProRetries() {
        synchronized(goalProRetryLock) {
            goalProRetryJobs.values.forEach { it.cancel() }
            goalProRetryJobs.clear()
        }
        // 停全部时计数/警告/空转一并清，不留到下一次启动目标。
        goalProRetryCounts.clear()
        goalBudgetWarned.clear()
        goalEmptyTurnCounts.clear()
    }

    private fun cancelProRetry(sessionId: String) {
        synchronized(goalProRetryLock) {
            goalProRetryJobs.remove(sessionId)?.cancel()
        }
    }

    private fun goalSummary(session: ChatSession): String {
        val goal = session.goal?.takeIf { it.isNotBlank() }
            ?: return context.getString(R.string.goal_not_set_hint)
        val status = session.goalStatus ?: GoalStatus.ACTIVE
        val statusLabel = when (status) {
            GoalStatus.ACTIVE -> context.getString(R.string.goal_status_active)
            GoalStatus.PAUSED -> context.getString(R.string.goal_status_paused)
            GoalStatus.COMPLETED -> context.getString(R.string.goal_status_completed)
            GoalStatus.BLOCKED -> context.getString(R.string.goal_status_blocked)
            GoalStatus.EXHAUSTED -> context.getString(R.string.goal_status_exhausted)
        }
        val retries = goalProRetryCounts[session.id] ?: 0
        val suffix = if (retries > 0) context.getString(R.string.goal_pro_status_suffix, retries) else ""
        return context.getString(R.string.goal_summary_current, statusLabel, session.goalTurnCount, goal) + suffix
    }

    private suspend fun setGoalText(
        sid: String,
        session: ChatSession,
        text: String,
        onStartTurn: (prompt: String, workspacePath: String) -> Unit
    ) {
        val goalText = text.trim().take(MAX_GOAL_CHARS)
        if (goalText.isEmpty()) return
        clearGoalRuntimeState(sid)
        val workspaceRef = observationEvents.captureWorkspaceRef()
        sessionUseCase.setGoal(sid, goalText, session.totalInputTokens, session.totalOutputTokens)
        if (session.mode == AgentMode.PLAN) {
            sessionUseCase.updateMode(sid, AgentMode.BUILD.name)?.let { previous ->
                observationEvents.modeChanged(sid, previous.name, AgentMode.BUILD.name, source = "goal", workspaceRef = workspaceRef)
            }
        }
        persistGoalNotice(
            sid,
            context.getString(R.string.goal_set_notice, goalText) + context.getString(R.string.goal_commands_hint)
        )
        onStartTurn(buildGoalPrompt(goalText, 1), session.workspacePath)
    }

    private suspend fun clearGoalInternal(sid: String) {
        clearGoalRuntimeState(sid)
        sessionUseCase.setGoal(sid, null, 0, 0)
        persistGoalNotice(sid, context.getString(R.string.goal_cleared_notice))
    }

    private suspend fun pauseGoal(sid: String) {
        cancelProRetry(sid)
        // 暂停即清空转/预算警告残留，恢复后重新计；Pro 重试计数保留供状态摘要。
        goalEmptyTurnCounts.remove(sid)
        goalBudgetWarned.remove(sid)
        val session = sessionUseCase.getSessionById(sid) ?: return
        if (session.goal.isNullOrBlank()) {
            persistGoalNotice(sid, context.getString(R.string.goal_not_set_notice))
            return
        }
        sessionUseCase.updateGoalStatus(sid, GoalStatus.PAUSED)
        persistGoalNotice(sid, context.getString(R.string.goal_paused_notice))
    }

    private suspend fun resumeGoal(
        sid: String,
        onStartTurn: (prompt: String, workspacePath: String) -> Unit
    ) {
        cancelProRetry(sid)
        goalEmptyTurnCounts.remove(sid)
        goalBudgetWarned.remove(sid)
        val session = sessionUseCase.getSessionById(sid) ?: return
        val goal = session.goal?.takeIf { it.isNotBlank() }
        if (goal == null) {
            persistGoalNotice(sid, context.getString(R.string.goal_not_set_notice))
            return
        }
        sessionUseCase.updateGoalStatus(sid, GoalStatus.ACTIVE)
        persistGoalNotice(sid, context.getString(R.string.goal_resumed_notice))
        onStartTurn(buildGoalPrompt(goal, session.goalTurnCount + 1), session.workspacePath)
    }

    private fun buildGoalPrompt(goal: String, turn: Int): String =
        "【目标自主循环 · 第 $turn 轮】继续推进目标：$goal\n" +
            "按系统提示中的完成审计与受阻审计规则决定是否调用 goalStatus；未达成则直接继续下一步。"

    private suspend fun persistGoalNotice(sid: String, text: String) {
        sessionUseCase.touch(sid, messagePersistenceUseCase.nextTimestamp())
        messagePersistenceUseCase.persist(sid, MessageRole.ASSISTANT, text, isContextExcluded = true)
    }

    private companion object {
        const val MAX_GOAL_EMPTY_TURNS = 3
        const val MAX_GOAL_CHARS = 2000
    }
}
