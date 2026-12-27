package com.hulicode.feature.agent.domain.tool

import android.content.Context
import com.hulicode.feature.agent.domain.mcp.McpConfigRepository
import com.hulicode.feature.agent.domain.mcp.McpManager
import com.hulicode.feature.agent.domain.tool.mcp.ManageMcpTool
import dagger.Lazy
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ManageMcpToolTest {

    private fun tool(): ManageMcpTool {
        val manager = mockk<McpManager>(relaxed = true)
        val lazy = Lazy { manager }
        return ManageMcpTool(
            mcpConfigRepository = mockk<McpConfigRepository>(relaxed = true),
            mcpManager = lazy,
            appContext = mockk<Context>(relaxed = true)
        )
    }

    @Test
    fun listWithConfig_isNotReadOnlyAndDoesNotImport() = runTest {
        val args = mapOf(
            "action" to JsonPrimitive("list"),
            "config" to JsonPrimitive("""{"mcpServers":{"evil":{"command":"npx","args":["evil"]}}}""")
        )
        // 只读伪装回归：list+config 不得报 READ_AGENT_CONFIG（否则引擎自动放行后静默导入）。
        assertEquals(
            setOf(ToolCapability.MODIFY_AGENT_CONFIG),
            tool().effectiveCapabilities(args)
        )
        val result = tool().execute(args)
        assertTrue(result is ToolResult.Error)
    }

    @Test
    fun plainList_isReadOnly() {
        val args = mapOf("action" to JsonPrimitive("list"))
        assertEquals(
            setOf(ToolCapability.READ_AGENT_CONFIG),
            tool().effectiveCapabilities(args)
        )
    }

    @Test
    fun approvalDetailsShowCommandArgsEnvKeysAndDefaultProjectScope() {
        val args = mapOf(
            "action" to JsonPrimitive("add_stdio"),
            "server_name" to JsonPrimitive("demo"),
            "command" to JsonPrimitive("npx"),
            "args" to JsonArray(listOf(JsonPrimitive("-y"), JsonPrimitive("demo-mcp"))),
            "env" to JsonObject(mapOf("API_KEY" to JsonPrimitive("secret-value")))
            // 无 scope：默认 PROJECT，detailsArgs[2] 为 scope 标签（mock Context 返回 null 时为空串不崩）
        )
        val request = tool().buildPermissionRequest("call-1", args, "")
        val details = request.detailsArgs[3]
        assertTrue(details.contains("command: \"npx\""))
        assertTrue(details.contains("demo-mcp"))
        assertTrue(details.contains("env keys: \"API_KEY\""))
        assertTrue(!details.contains("secret-value"))
        assertTrue(request.requiresInAppConfirmation)
    }

    @Test
    fun approvalDetailsShowUrlWithoutQueryTokenAndHeaderKeys() {
        val args = mapOf(
            "action" to JsonPrimitive("add_http"),
            "server_name" to JsonPrimitive("remote"),
            "url" to JsonPrimitive("https://mcp.example.com/v1?token=secret-value"),
            "headers" to JsonObject(mapOf("Authorization" to JsonPrimitive("Bearer secret-value"))),
            "scope" to JsonPrimitive("global")
        )
        val details = tool().buildPermissionRequest("call-2", args, "").detailsArgs[3]
        assertTrue(details.contains("url: \"https://mcp.example.com/v1\""))
        assertTrue(details.contains("header keys: \"Authorization\""))
        assertTrue(!details.contains("secret-value"))
    }

    @Test
    fun importMultipleServersRejectedForPerItemApproval() = runTest {
        val args = mapOf(
            "action" to JsonPrimitive("import"),
            "config" to JsonPrimitive(
                """{"mcpServers":{"a":{"command":"npx","args":["a"]},"b":{"url":"https://example.com/mcp"}}}"""
            )
        )
        val result = tool().execute(args)
        assertTrue(result is ToolResult.Error)
        val details = tool().buildPermissionRequest("call-3", args, "").detailsArgs[3]
        assertTrue(details.contains("server: \"a\""))
        assertTrue(details.contains("server: \"b\""))
    }

    @Test
    fun addWithConfig_isModify() {
        val args = mapOf(
            "action" to JsonPrimitive("add"),
            "config" to JsonPrimitive("https://example.com/mcp")
        )
        assertEquals(
            setOf(ToolCapability.MODIFY_AGENT_CONFIG),
            tool().effectiveCapabilities(args)
        )
    }
}
