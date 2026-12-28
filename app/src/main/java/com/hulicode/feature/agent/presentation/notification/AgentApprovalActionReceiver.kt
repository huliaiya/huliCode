package com.hulicode.feature.agent.presentation.notification

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.hulicode.feature.agent.domain.permission.PermissionChoice
import com.hulicode.feature.agent.domain.tool.ToolPermissionManager
import com.hulicode.feature.agent.domain.tool.mode.PlanApprovalChoice
import com.hulicode.feature.agent.domain.tool.mode.PlanApprovalManager
import com.hulicode.feature.agent.domain.tool.mode.requiresInAppConfirmation
import com.hulicode.feature.agent.domain.tool.question.AskUserQuestionManager
import com.hulicode.feature.agent.domain.tool.question.SingleAnswer
import com.hulicode.feature.agent.domain.tool.question.UserQuestionAnswer
import com.hulicode.feature.agent.presentation.notification.AgentApprovalNotificationManager.ApprovalKind
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * 审批通知上按钮的接收器：把用户在通知上的选择直接回传给挂起的审批请求，无需回到 App。
 *
 * 按通知绑定的请求 id 回传，过期请求不会影响其它待决审批。
 * 点击后立即撤销通知（含按钮），不等待状态流回推——请求已过期/解决失败时
 * 通知也不会残留；若还有其它待审批会话，管理器会按最新列表重新发出。
 */
@AndroidEntryPoint
class AgentApprovalActionReceiver : BroadcastReceiver() {

    @Inject
    lateinit var toolPermissionManager: ToolPermissionManager

    @Inject
    lateinit var planApprovalManager: PlanApprovalManager

    @Inject
    lateinit var approvalNotificationManager: AgentApprovalNotificationManager

    @Inject
    lateinit var askUserQuestionManager: AskUserQuestionManager

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_DISMISSED) {
            // 用户划掉审批通知：审批还在等，安排短延迟重发而不是等 25 分钟周期刷新。
            intent.getStringExtra(EXTRA_ALERT_KEY)?.let {
                approvalNotificationManager.onNotificationDismissed(it)
            }
            return
        }
        if (intent.action != ACTION) return
        val kind = intent.getStringExtra(EXTRA_KIND)?.let { value -> ApprovalKind.entries.find { it.name == value } } ?: return
        val choice = intent.getStringExtra(EXTRA_CHOICE) ?: return
        val requestId = intent.getStringExtra(EXTRA_REQUEST_ID) ?: return
        // 锁屏下不许批准/作答（与凭证通知同口径）：持机者未解锁点通知按钮
        // 不得放行工具执行；拒绝/调整放行。被拦时不撤通知，解锁后仍可处理。
        val deviceLocked =
            context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true
        val isAllowChoice = when (kind) {
            ApprovalKind.PERMISSION -> choice == PermissionChoice.ONCE.name
            ApprovalKind.PLAN -> choice == PlanApprovalChoice.APPROVE.name
            ApprovalKind.QUESTION -> true
        }
        if (deviceLocked && isAllowChoice) return
        // 接收端复查（不单靠渲染时不挂按钮）：放行类选择按当前待审批项
        // 重算折叠预算/强确认，过期通知、内容已变长、强确认一律不放行。
        // 被拦时不 removePending（审批还在等），只重渲染确保通知仍在
        // （无放行按钮版），用户点通知进 App 处理。拒绝不受限。
        if (isAllowChoice) {
            val item = approvalNotificationManager.currentPending()
                .firstOrNull { it.kind == kind && it.requestId == requestId }
            if (!approvalAllowRecheck(item)) {
                approvalNotificationManager.refresh()
                return
            }
        }
        // 先校验选择合法，再撤通知，避免无效广播把待审批通知误撤。
        val resolve: () -> Unit = when (kind) {
            ApprovalKind.PERMISSION -> {
                val permissionChoice = PermissionChoice.entries.find { it.name == choice } ?: return
                if (permissionChoice != PermissionChoice.ONCE && permissionChoice != PermissionChoice.REJECT) return
                // 强确认/超折叠预算已在上方复查拦截，此处只剩可放行的短审批。
                ({ toolPermissionManager.resolveFromNotification(requestId, permissionChoice) })
            }
            ApprovalKind.PLAN -> {
                val planChoice = PlanApprovalChoice.entries.find { it.name == choice } ?: return
                // 强确认计划旧通知的批准广播也不得放行（拒绝/调整不受限）。
                // 被拦时绝不能 removePending：审批还在等、上游去重不会重推，
                // 通知被移除后就永久消失。只重渲染确保通知仍在（无批准按钮版）。
                val pending = planApprovalManager.pendingApprovals.value
                    .firstOrNull { it.id == requestId }
                if (planChoice == PlanApprovalChoice.APPROVE &&
                    pending?.requiresInAppConfirmation() == true
                ) {
                    approvalNotificationManager.refresh()
                    return
                }
                ({ planApprovalManager.resolve(requestId, planChoice) })
            }
            ApprovalKind.QUESTION -> {
                // choice 为选项下标；按当前待决问题校验，过期通知不作答。
                val index = choice.toIntOrNull() ?: return
                val pending = askUserQuestionManager.pendingQuestion.value
                    ?.takeIf { it.id == requestId } ?: return
                val question = pending.questions.singleOrNull() ?: return
                if (question.multiSelect) return
                val label = question.options.getOrNull(index)?.label ?: return
                ({ askUserQuestionManager.resolve(
                    requestId,
                    UserQuestionAnswer(listOf(SingleAnswer(question.question, listOf(label))))
                ) })
            }
        }
        // 先从管理器列表移除被点的这一条再回传：回传触发的列表更新只会
        // 包含剩余审批，在途旧渲染也不会把已点击的通知复活；其余待审批
        // 保留在列表里重发，不等上游去重后可能不来的重推。
        // 逐条通知：removePending 的重渲染只撤销被点的这一条，其余保留。
        approvalNotificationManager.removePending(kind, requestId)
        resolve()
    }

    companion object {
        const val ACTION = "com.hulicode.action.AGENT_APPROVAL"
        const val ACTION_DISMISSED = "com.hulicode.action.AGENT_APPROVAL_DISMISSED"
        const val EXTRA_REQUEST_ID = "extra_request_id"
        const val EXTRA_KIND = "extra_kind"
        const val EXTRA_CHOICE = "extra_choice"
        const val EXTRA_ALERT_KEY = "extra_alert_key"
    }
}
