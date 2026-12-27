package com.hulicode.feature.credentials.presentation.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialApprovalNotificationTest {

    @Test
    fun shouldNotify_onlyBackgroundAndEnabled() {
        assertTrue(credentialShouldNotify(inForeground = false, approvalEnabled = true))
        // 前台全局弹窗可见，不发通知打扰。
        assertFalse(credentialShouldNotify(inForeground = true, approvalEnabled = true))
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
