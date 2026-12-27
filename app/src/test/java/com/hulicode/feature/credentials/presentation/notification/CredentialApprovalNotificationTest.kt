package com.hulicode.feature.credentials.presentation.notification

import android.app.ActivityManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialApprovalNotificationTest {

    @Test
    fun shouldNotify_onlyBackgroundWhenEnabled() {
        assertTrue(credentialShouldNotify(inForeground = false, approvalEnabled = true))
        // 前台已有全局弹窗，不再重复弹通知。
        assertFalse(credentialShouldNotify(inForeground = true, approvalEnabled = true))
        assertFalse(credentialShouldNotify(inForeground = false, approvalEnabled = false))
    }

    @Test
    fun visiblyForeground_splitScreenUnfocusedStillNotifies() {
        // 聚焦前台：弹窗可见，不重复通知。
        assertTrue(
            credentialVisiblyForeground(
                processStarted = true,
                processImportance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            )
        )
        // 分屏未聚焦/被遮挡：进程仍 STARTED 但 importance 只有 VISIBLE，
        // 视为不在看，照常通知。
        assertFalse(
            credentialVisiblyForeground(
                processStarted = true,
                processImportance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
            )
        )
        // 后台进程即使 importance 异常偏高也不算前台。
        assertFalse(
            credentialVisiblyForeground(
                processStarted = false,
                processImportance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            )
        )
    }

    @Test
    fun sanitize_stripsControlBidiAndNewlines() {
        // 换行伪造假行、双向覆盖重排主机名、零宽字符藏字：全部压成单行。
        assertEquals(
            "已批准 github.com",
            sanitizeCredentialNotificationText("已批准\ngithub.com")
        )
        assertEquals(
            "moc.elpmaxe",
            sanitizeCredentialNotificationText("\u202Emoc.elpmaxe\u202C")
        )
        assertEquals(
            "git hub",
            sanitizeCredentialNotificationText("git\u200Bhub")
        )
        assertEquals(
            "a b c",
            sanitizeCredentialNotificationText("  a\t\u0007 b\r\nc  ")
        )
        // 正常中英文与标点不受影响。
        assertEquals(
            "服务器 example.com（账号 huli）",
            sanitizeCredentialNotificationText("服务器 example.com（账号 huli）")
        )
    }

    @Test
    fun sanitize_truncatesLongReasonWithEllipsis() {
        val long = "用".repeat(200)
        val sanitized = sanitizeCredentialNotificationText(long, maxLength = 160)
        assertEquals(160, sanitized.length)
        assertTrue(sanitized.endsWith("…"))
    }

    @Test
    fun body_keyInfoFirstSessionTitleLast() {
        val body = credentialNotificationBody(
            detail = "github.com（账号 huli）：容器请求已保存凭证，批准或拒绝",
            sessionLine = "会话：一个很长很长的会话标题"
        )
        assertTrue(body.startsWith("github.com"))
        assertTrue(body.endsWith("会话：一个很长很长的会话标题"))
        assertEquals("detail", credentialNotificationBody("detail", null))
        assertEquals("detail", credentialNotificationBody("detail", "  "))
    }

    @Test
    fun allowBlockedWhileDeviceLocked_rejectStillWorks() {
        assertTrue(credentialAllowBlockedByLock(allow = true, deviceLocked = true))
        assertFalse(credentialAllowBlockedByLock(allow = true, deviceLocked = false))
        // 拒绝 fail-closed，锁屏执行无碍。
        assertFalse(credentialAllowBlockedByLock(allow = false, deviceLocked = true))
    }

    @Test
    fun notificationId_stablePerRequestAndDistinctAcrossRequests() {
        assertEquals(
            credentialNotificationId("git:req-1"),
            credentialNotificationId("git:req-1")
        )
        assertNotEquals(
            credentialNotificationId("git:req-1"),
            credentialNotificationId("generic-use:req-2")
        )
        assertNotEquals(
            credentialNotificationId("generic-add:req-3"),
            credentialNotificationId("generic-use:req-3")
        )
    }
}
