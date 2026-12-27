package com.hulicode.feature.credentials.presentation.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import com.hulicode.feature.credentials.data.CredentialRequestBridge
import com.hulicode.feature.credentials.data.GenericCredentialRequestManager
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * 凭证审批通知按钮接收器：通知栏直接允许/拒绝，不必回 App 点弹窗。
 *
 * - Git 已保存凭据批准：允许=放行回填，拒绝=取消请求。
 * - 通用凭证使用：允许=注入，拒绝=不注入。
 * - 通用凭证添加/Git 填写新凭据需用户输入密钥，通知只挂拒绝（允许必须进 App 填）。
 * 按请求 id 回传，过期请求不影响其它待决审批；点击后立即撤销该条通知。
 */
@AndroidEntryPoint
class CredentialApprovalActionReceiver : BroadcastReceiver() {

    @Inject
    lateinit var bridge: CredentialRequestBridge

    @Inject
    lateinit var genericRequestManager: GenericCredentialRequestManager

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val kind = intent.getStringExtra(EXTRA_KIND) ?: return
        val requestId = intent.getStringExtra(EXTRA_REQUEST_ID) ?: return
        val allow = intent.getBooleanExtra(EXTRA_ALLOW, false)
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
        when (kind) {
            KIND_GIT -> if (allow) bridge.approve(requestId) else bridge.cancel(requestId)
            KIND_GENERIC_USE -> genericRequestManager.resolveUse(requestId, allow)
            KIND_GENERIC_ADD -> if (!allow) genericRequestManager.resolveAdd(requestId, null)
            else -> return
        }
        if (notificationId >= 0) {
            NotificationManagerCompat.from(context).cancel(notificationId)
        }
    }

    companion object {
        const val ACTION = "com.hulicode.action.CREDENTIAL_APPROVAL"
        const val EXTRA_KIND = "extra_credential_kind"
        const val EXTRA_REQUEST_ID = "extra_credential_request_id"
        const val EXTRA_ALLOW = "extra_credential_allow"
        const val EXTRA_NOTIFICATION_ID = "extra_credential_notification_id"
        const val KIND_GIT = "git"
        const val KIND_GENERIC_USE = "generic-use"
        const val KIND_GENERIC_ADD = "generic-add"
    }
}
