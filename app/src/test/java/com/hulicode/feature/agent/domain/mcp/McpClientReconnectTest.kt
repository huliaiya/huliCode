package com.hulicode.feature.agent.domain.mcp

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.addJsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** 连接死亡后下一次 tools/call 前自动重新握手（initialize → tools/list）。 */
class McpClientReconnectTest {

    private class FakeTransport : McpTransport {
        val methods = mutableListOf<String>()
        var dead = false
        override suspend fun request(method: String, params: JsonObject?): JsonRpcResponse {
            methods += method
            if (method == "initialize") dead = false
            val result = when (method) {
                "tools/list" -> buildJsonObject {
                    putJsonArray("tools") { addJsonObject { put("name", "echo") } }
                }
                "tools/call" -> buildJsonObject {
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "text")
                            put("text", "ok")
                        }
                    }
                }
                else -> JsonObject(emptyMap())
            }
            return JsonRpcResponse(id = 1, result = result)
        }
        override suspend fun notify(method: String, params: JsonObject?) {
            methods += method
        }
        override fun close() {}
        override fun needsReconnect(): Boolean = dead
    }

    @Test
    fun callTool_afterTransportDeath_rehandshakesFirst() = runTest {
        val transport = FakeTransport()
        val client = McpClient("fake", transport)
        client.connect()
        transport.methods.clear()
        transport.dead = true
        val result = client.callTool("echo", JsonObject(emptyMap()))
        assertEquals("ok", result.text)
        assertEquals(
            listOf("initialize", "notifications/initialized", "tools/list", "tools/call"),
            transport.methods
        )
    }
}
