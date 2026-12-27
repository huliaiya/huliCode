package com.hulicode.feature.agent.domain.tool.credential

import com.hulicode.feature.agent.domain.tool.ToolResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManageCredentialsToolTest {

    private class FakePort : CredentialToolPort {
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
        ) = add(name, server, username, "from-dialog-secret", note, type)
        override suspend fun requestUse(idOrName: String, purpose: String, sessionId: String) =
            CredentialToolPort.UseResult("id1", "srv", "HULICODE_CRED_SRV", "source ~/.hulicode/credential-env.sh")
        override suspend fun revokeUse() = true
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
}
