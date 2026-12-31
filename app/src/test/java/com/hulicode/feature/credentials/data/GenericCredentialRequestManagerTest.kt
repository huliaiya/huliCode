package com.hulicode.feature.credentials.data

import com.hulicode.feature.credentials.domain.model.GenericCredential
import com.hulicode.feature.credentials.domain.model.GenericCredentialType
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun resolveUse_doubleResolveOnlyFirstSettles() = runTest {
        val manager = GenericCredentialRequestManager()
        val pending = async {
            manager.requestUse(cred(), purpose = "deploy", sessionId = "session-a")
        }
        while (manager.useRequest.value == null) kotlinx.coroutines.yield()
        val request = manager.useRequest.value!!
        assertEquals("session-a", request.sessionId)
        // 弹窗与通知按钮并发/双击：只有第一次结算生效。
        assertTrue(manager.resolveUse(request.requestId, approved = true))
        assertFalse(manager.resolveUse(request.requestId, approved = false))
        assertEquals(GenericCredentialRequestManager.UseOutcome.APPROVED, pending.await())
    }

    @Test
    fun concurrentAddAndUse_queueByRequestNotSession() = runTest {
        val manager = GenericCredentialRequestManager()
        val use = async {
            manager.requestUse(cred(), purpose = "a", sessionId = "session-a")
        }
        while (manager.useRequest.value == null) kotlinx.coroutines.yield()
        val add = async {
            manager.requestAdd(
                name = "srv2", server = "", username = "",
                type = GenericCredentialType.PASSWORD, note = "",
                reason = "b", sessionId = "session-b"
            )
        }
        kotlinx.coroutines.yield()
        // B 的添加排队，不弹窗、不串到 A 的使用请求上。
        assertNull(manager.addRequest.value)
        assertEquals("session-a", manager.useRequest.value!!.sessionId)
        // 用 B 的（不存在的）id 结算 A 的请求无效。
        assertFalse(manager.resolveUse("session-b-request", approved = true))
        assertTrue(
            manager.resolveUse(manager.useRequest.value!!.requestId, approved = false)
        )
        assertEquals(GenericCredentialRequestManager.UseOutcome.REJECTED, use.await())
        while (manager.addRequest.value == null) kotlinx.coroutines.yield()
        assertEquals("session-b", manager.addRequest.value!!.sessionId)
        assertTrue(manager.resolveAdd(manager.addRequest.value!!.requestId, null))
        assertFalse(manager.resolveAdd(manager.addRequest.value?.requestId ?: "gone", cred()))
        assertEquals(
            GenericCredentialRequestManager.AddOutcome.Cancelled, add.await()
        )
    }
}
