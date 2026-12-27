package com.hulicode.feature.agent.domain.tool

import android.content.Context
import com.hulicode.feature.agent.domain.mcp.McpConfigRepository
import com.hulicode.feature.agent.domain.mcp.McpManager
import com.hulicode.feature.agent.domain.tool.mcp.ManageMcpTool
import dagger.Lazy
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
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
