package com.hulicode.feature.agent.domain.tool.credential

import com.hulicode.feature.agent.domain.tool.ToolResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManageCredentialsToolTest {

    private class FakePort : CredentialToolPort {
        var useFailure: CredentialToolPort.Failure? = null
        val stored = mutableListOf<CredentialToolPort.CredentialMeta>()
        override suspend fun list() = stored
        override suspend fun add(
            name: String, server: String, username: String,
            secret: String, note: String, type: String
        ): CredentialToolPort.CredentialMeta {
            val meta = CredentialToolPort.CredentialMeta(
                "id1", name, server, username, type, "••••" + secret.takeLast(4), note
            )
            stored += meta
            return meta
        }
        override suspend fun requestAdd(
            name: String, server: String, username: String,
            note: String, type: String, reason: String, sessionId: String
        ) = CredentialToolPort.RequestAddResult.Added(
            add(name, server, username, "from-dialog-secret", note, type)
        )
        override suspend fun requestUse(idOrName: String, purpose: String, sessionId: String) =
            useFailure?.let { CredentialToolPort.RequestUseResult.Failed(it) }
                ?: CredentialToolPort.RequestUseResult.Approved(
                    CredentialToolPort.UseResult("id1", "srv", "HULICODE_CRED_SRV", "source ~/.hulicode/credential-env-0123456789abcdef.sh")
                )
        override suspend fun revokeUse(sessionId: String) = true
    }

    private fun args(vararg pairs: Pair<String, String>) =
        pairs.associate { it.first to JsonPrimitive(it.second) }

    @Test
    fun addAndList_neverReturnPlaintext() = runBlocking {
        val tool = ManageCredentialsTool(FakePort())
        val added = tool.execute(args("action" to "add", "name" to "srv", "secret" to "topsecret"))
        assertTrue(added is ToolResult.Success)
        assertFalse(added.toString().contains("topsecret"))
        val listed = tool.execute(args("action" to "list"))
        assertFalse(listed.toString().contains("topsecret"))
        assertTrue(listed.toString().contains("••••cret"))
    }

    @Test
    fun addWithoutSecret_guidesToRequestAdd() = runBlocking {
        val tool = ManageCredentialsTool(FakePort())
        val result = tool.execute(args("action" to "add", "name" to "srv"))
        assertTrue(result is ToolResult.Error)
        assertTrue((result as ToolResult.Error).message.contains("request_add"))
    }

    @Test
    fun useNotFound_notReportedAsUserRejected() = runBlocking {
        val port = FakePort().apply { useFailure = CredentialToolPort.Failure.NOT_FOUND }
        val result = ManageCredentialsTool(port).execute(args("action" to "use", "name" to "nope"))
        assertTrue(result is ToolResult.Error)
        val message = (result as ToolResult.Error).message
        assertTrue(message.contains("凭据不存在"))
        assertTrue(message.contains("不是用户拒绝"))
    }

    @Test
    fun useTimeout_notReportedAsUserRejected() = runBlocking {
        val port = FakePort().apply { useFailure = CredentialToolPort.Failure.TIMEOUT }
        val result = ManageCredentialsTool(port).execute(args("action" to "use", "name" to "srv"))
        assertTrue(result is ToolResult.Error)
        assertTrue((result as ToolResult.Error).message.contains("不是用户拒绝"))
    }

    @Test
    fun permissionPreview_masksSecret() {
        val tool = ManageCredentialsTool(FakePort())
        val request = tool.buildPermissionRequest(
            "call1",
            args("action" to "add", "name" to "srv", "secret" to "topsecret"),
            "raw-preview-with-topsecret"
        )
        assertFalse(request.argsPreview.contains("topsecret"))
        assertFalse(request.details.contains("topsecret"))
    }

    @Test
    fun useCredentialChanged_notReportedAsUserRejected() = runBlocking {
        val port = FakePort().apply {
            useFailure = CredentialToolPort.Failure.CREDENTIAL_CHANGED
        }
        val result = ManageCredentialsTool(port).execute(args("action" to "use", "name" to "srv"))
        assertTrue(result is ToolResult.Error)
        val message = (result as ToolResult.Error).message
        assertTrue(message.contains("审批期间被修改"))
        assertTrue(message.contains("不是用户拒绝"))
    }
}
