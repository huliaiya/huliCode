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

    @Test
    fun requestAdd_withoutReason_rejectedWithoutDialog() = runTest {
        val manager = GenericCredentialRequestManager()
        val result = manager.requestAdd(
            name = "srv", server = "", username = "",
            type = GenericCredentialType.PASSWORD, note = "", reason = ""
        )
        assertNull(result)
        assertNull(manager.addRequest.value)
    }

    @Test
    fun requestUse_withoutPurpose_rejectedWithoutDialog() = runTest {
        val manager = GenericCredentialRequestManager()
        val cred = GenericCredential(id = "1", name = "srv", secret = "s")
        assertFalse(manager.requestUse(cred, purpose = ""))
        assertNull(manager.useRequest.value)
    }

    @Test
    fun resolveUse_wrongRequestId_ignored() = runTest {
        val manager = GenericCredentialRequestManager()
        val cred = GenericCredential(id = "1", name = "srv", secret = "s")
        val pending = async { manager.requestUse(cred, purpose = "deploy") }
        // 等请求发布
        while (manager.useRequest.value == null) kotlinx.coroutines.yield()
        val requestId = manager.useRequest.value!!.requestId
        manager.resolveUse("stale-id", approved = true)
        assertTrue(manager.useRequest.value != null)
        manager.resolveUse(requestId, approved = true)
        assertTrue(pending.await())
        assertNull(manager.useRequest.value)
    }

    @Test
    fun secondConcurrentRequest_rejected() = runTest {
        val manager = GenericCredentialRequestManager()
        val cred = GenericCredential(id = "1", name = "srv", secret = "s")
        val pending = async { manager.requestUse(cred, purpose = "deploy") }
        while (manager.useRequest.value == null) kotlinx.coroutines.yield()
        assertFalse(manager.requestUse(cred, purpose = "again"))
        manager.resolveUse(manager.useRequest.value!!.requestId, approved = false)
        assertFalse(pending.await())
        assertEquals(null, manager.useRequest.value)
    }

    @Test
    fun afterReject_cooldownBlocksImmediateReprompt() = runTest {
        val manager = GenericCredentialRequestManager()
        val cred = GenericCredential(id = "1", name = "srv", secret = "s")
        val pending = async { manager.requestUse(cred, purpose = "deploy") }
        while (manager.useRequest.value == null) kotlinx.coroutines.yield()
        manager.resolveUse(manager.useRequest.value!!.requestId, approved = false)
        assertFalse(pending.await())
        // 冷却期内立即再次请求不弹窗，直接拒绝。
        assertFalse(manager.requestUse(cred, purpose = "again"))
        assertNull(manager.useRequest.value)
    }
}
