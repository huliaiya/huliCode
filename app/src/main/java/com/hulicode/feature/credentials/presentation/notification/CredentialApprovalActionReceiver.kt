package com.hulicode.feature.credentials.presentation.notification

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import com.hulicode.core.util.runIsolatedCallback
import com.hulicode.feature.credentials.data.CredentialRequestBridge
import com.hulicode.feature.credentials.data.GenericCredentialRequestManager
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * 锁屏批准拦截：通知已设 VISIBILITY_SECRET，正常锁屏看不到按钮；
 * 但个别 ROM 可能仍露出通知/按钮，或用户把渠道锁屏可见性改高，
 * 故批准动作再查一次设备锁态——锁定中点「允许」直接忽略
 * （不撤通知，解锁后仍可处理）。「拒绝」是 fail-closed，锁屏可执行。
 */
internal fun credentialAllowBlockedByLock(allow: Boolean, deviceLocked: Boolean): Boolean =
    allow && deviceLocked

/**
 * 凭证审批通知按钮接收器：已保存 Git 凭据批准、通用凭证使用可直接批准/拒绝；
 * 添加/填写新凭证要输入密钥，通知不挂批准，此处收到也只撤通知不放行。
 * 按请求 id 回传，过期请求不影响其它待决审批；点击后立即撤销该条通知。
 * 设备锁定中收到的批准一律忽略（见 [credentialAllowBlockedByLock]）。
 */
@AndroidEntryPoint
class CredentialApprovalActionReceiver : BroadcastReceiver() {

    @Inject
    lateinit var bridge: CredentialRequestBridge

    @Inject
    lateinit var genericRequestManager: GenericCredentialRequestManager

    override fun onReceive(context: Context, intent: Intent) {
        // 非协程系统回调隔离：普通 Exception 只记日志不崩进程（审批请求
        // 保持待决，用户仍可在应用内处理）；Error 仍上抛。注意 Hilt 注入
        // 发生在生成的父类 onReceive，注入本身失败不在此隔离范围内。
        runIsolatedCallback("凭证审批通知接收器", Unit) {
        if (intent.action != ACTION) return@runIsolatedCallback
        val kind = intent.getStringExtra(EXTRA_KIND) ?: return@runIsolatedCallback
        val requestId = intent.getStringExtra(EXTRA_REQUEST_ID) ?: return@runIsolatedCallback
        val allow = intent.getBooleanExtra(EXTRA_ALLOW, false)
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
        val deviceLocked =
            context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true
        if (credentialAllowBlockedByLock(allow, deviceLocked)) return@runIsolatedCallback
        when (kind) {
            // approve 只对命中已保存凭据的请求生效；填写类请求无 saved 条目，
            // bridge.approve 会回 cancel，不会误放行。
            KIND_GIT -> if (allow) bridge.approve(requestId) else bridge.cancel(requestId)
            KIND_GENERIC_USE -> genericRequestManager.resolveUse(requestId, allow)
            KIND_GENERIC_ADD -> if (!allow) genericRequestManager.resolveAdd(requestId, null)
            else -> return@runIsolatedCallback
        }
        if (notificationId >= 0) {
            NotificationManagerCompat.from(context).cancel(notificationId)
        }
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
