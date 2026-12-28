package com.hulicode.feature.credentials.data

import com.hulicode.feature.credentials.domain.model.GenericCredential
import com.hulicode.feature.credentials.domain.model.GenericCredentialType
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GenericCredentialRequestManagerTest {

    private fun cred() = GenericCredential(id = "1", name = "srv", secret = "s")

    @Test
    fun requestAdd_withoutReason_stillPromptsWithUnspecifiedReason() = runTest {
        val manager = GenericCredentialRequestManager()
        val pending = async {
            manager.requestAdd(
                name = "srv", server = "", username = "",
                type = GenericCredentialType.PASSWORD, note = "", reason = ""
            )
        }
        while (manager.addRequest.value == null) kotlinx.coroutines.yield()
        assertEquals(
            GenericCredentialRequestManager.UNSPECIFIED_REASON,
            manager.addRequest.value!!.reason
        )
        manager.resolveAdd(manager.addRequest.value!!.requestId, cred())
        val outcome = pending.await()
        assertTrue(outcome is GenericCredentialRequestManager.AddOutcome.Added)
        assertNull(manager.addRequest.value)
    }

    @Test
    fun requestUse_withoutPurpose_stillPromptsAndCanApprove() = runTest {
        val manager = GenericCredentialRequestManager()
        val pending = async { manager.requestUse(cred(), purpose = "") }
        while (manager.useRequest.value == null) kotlinx.coroutines.yield()
        assertEquals(
            GenericCredentialRequestManager.UNSPECIFIED_PURPOSE,
            manager.useRequest.value!!.purpose
        )
        manager.resolveUse(manager.useRequest.value!!.requestId, approved = true)
        assertEquals(GenericCredentialRequestManager.UseOutcome.APPROVED, pending.await())
        assertNull(manager.useRequest.value)
    }

    @Test
    fun resolveUse_wrongRequestId_ignored() = runTest {
        val manager = GenericCredentialRequestManager()
        val pending = async { manager.requestUse(cred(), purpose = "deploy") }
        while (manager.useRequest.value == null) kotlinx.coroutines.yield()
        val requestId = manager.useRequest.value!!.requestId
        manager.resolveUse("stale-id", approved = true)
        assertTrue(manager.useRequest.value != null)
        manager.resolveUse(requestId, approved = true)
        // 批准后立即撤弹窗，后续误触拒绝不得翻转结果。
        assertNull(manager.useRequest.value)
        manager.resolveUse(requestId, approved = false)
        assertEquals(GenericCredentialRequestManager.UseOutcome.APPROVED, pending.await())
    }

    @Test
    fun concurrentRequests_queueInsteadOfReject() = runTest {
        val manager = GenericCredentialRequestManager()
        val first = async { manager.requestUse(cred(), purpose = "first") }
        while (manager.useRequest.value == null) kotlinx.coroutines.yield()
        val second = async { manager.requestUse(cred(), purpose = "second") }
        // 第二个排队，不弹窗也不被拒。
        kotlinx.coroutines.yield()
        assertEquals("first", manager.useRequest.value!!.purpose)
        manager.resolveUse(manager.useRequest.value!!.requestId, approved = true)
        assertEquals(GenericCredentialRequestManager.UseOutcome.APPROVED, first.await())
        while (manager.useRequest.value == null) kotlinx.coroutines.yield()
        assertEquals("second", manager.useRequest.value!!.purpose)
        manager.resolveUse(manager.useRequest.value!!.requestId, approved = true)
        assertEquals(GenericCredentialRequestManager.UseOutcome.APPROVED, second.await())
    }

    @Test
    fun afterReject_immediateRetryPromptsAgain() = runTest {
        val manager = GenericCredentialRequestManager()
        val pending = async { manager.requestUse(cred(), purpose = "deploy") }
        while (manager.useRequest.value == null) kotlinx.coroutines.yield()
        manager.resolveUse(manager.useRequest.value!!.requestId, approved = false)
        assertEquals(GenericCredentialRequestManager.UseOutcome.REJECTED, pending.await())
        // 无冷却：用户在工具层再次点允许后必须能再次弹窗。
        val retry = async { manager.requestUse(cred(), purpose = "again") }
        while (manager.useRequest.value == null) kotlinx.coroutines.yield()
        manager.resolveUse(manager.useRequest.value!!.requestId, approved = true)
        assertEquals(GenericCredentialRequestManager.UseOutcome.APPROVED, retry.await())
    }

    @Test
    fun requestAdd_cancelledDistinctFromTimeout() = runTest {
        val manager = GenericCredentialRequestManager()
        val pending = async {
            manager.requestAdd(
                name = "srv", server = "", username = "",
                type = GenericCredentialType.PASSWORD, note = "", reason = "deploy"
            )
        }
        while (manager.addRequest.value == null) kotlinx.coroutines.yield()
        manager.resolveAdd(manager.addRequest.value!!.requestId, null)
        assertEquals(GenericCredentialRequestManager.AddOutcome.Cancelled, pending.await())
    }
}
