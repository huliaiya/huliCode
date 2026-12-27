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
 * 凭证审批通知按钮接收器：通知只挂拒绝，允许一律回 App 内看详情确认。
 *
 * 凭证属强确认：通知详情可能被截断，通知栏点「允许」是盲批，故不挂允许按钮；
 * 此处再兜底，旧通知的允许广播也不得放行（只撤通知，不回传批准）。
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
        if (!allow) {
            when (kind) {
                KIND_GIT -> bridge.cancel(requestId)
                KIND_GENERIC_USE -> genericRequestManager.resolveUse(requestId, false)
                KIND_GENERIC_ADD -> genericRequestManager.resolveAdd(requestId, null)
                else -> return
            }
        } else if (kind !in setOf(KIND_GIT, KIND_GENERIC_USE, KIND_GENERIC_ADD)) {
            return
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
