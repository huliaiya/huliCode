package com.hulicode.feature.credentials.presentation.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialApprovalNotificationTest {

    @Test
    fun shouldNotify_foregroundAndBackgroundWhenEnabled() {
        assertTrue(credentialShouldNotify(inForeground = false, approvalEnabled = true))
        // 前台也弹 heads-up 带允许/拒绝按钮，不必回软件找弹窗。
        assertTrue(credentialShouldNotify(inForeground = true, approvalEnabled = true))
        assertFalse(credentialShouldNotify(inForeground = false, approvalEnabled = false))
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
