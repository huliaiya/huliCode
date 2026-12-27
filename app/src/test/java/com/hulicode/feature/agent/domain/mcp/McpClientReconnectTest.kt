package com.hulicode.feature.agent.domain.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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
        var toolNames = listOf("echo")
        override suspend fun request(method: String, params: JsonObject?): JsonRpcResponse {
            methods += method
            if (method == "initialize") dead = false
            val result = when (method) {
                "tools/list" -> buildJsonObject {
                    putJsonArray("tools") {
                        toolNames.forEach { name -> addJsonObject { put("name", name) } }
                    }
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

    @Test
    fun reconnect_toolsChanged_notifiesCallback() = runTest {
        val transport = FakeTransport()
        val client = McpClient("fake", transport)
        val seen = mutableListOf<List<String>>()
        client.onToolsChanged = { tools -> seen += tools.map { it.name } }
        client.connect()
        transport.toolNames = listOf("echo", "search")
        transport.dead = true
        client.callTool("search", JsonObject(emptyMap()))
        assertEquals(listOf(listOf("echo"), listOf("echo", "search")), seen)
    }

    @Test
    fun closedClient_callToolFailsWithoutReconnect() = runTest {
        val transport = FakeTransport()
        val client = McpClient("fake", transport)
        client.connect()
        client.close()
        transport.methods.clear()
        transport.dead = true
        try {
            client.callTool("echo", JsonObject(emptyMap()))
            org.junit.Assert.fail("Expected McpException")
        } catch (e: McpException) {
            assertEquals(emptyList<String>(), transport.methods)
        }
    }

    /** 握手未完成（tools/list 进行中）时并发 callTool 必须等待，不能半握手放行。 */
    @Test
    fun callTool_duringHandshake_waitsForToolsList() = runTest {
        val order = mutableListOf<String>()
        val listStarted = CompletableDeferred<Unit>()
        val transport = object : McpTransport {
            override suspend fun request(method: String, params: JsonObject?): JsonRpcResponse {
                order += "start:$method"
                if (method == "tools/list") {
                    listStarted.complete(Unit)
                    delay(100)
                }
                order += "end:$method"
                val result = when (method) {
                    "tools/list" -> buildJsonObject {
                        putJsonArray("tools") { addJsonObject { put("name", "echo") } }
                    }
                    "tools/call" -> buildJsonObject {
                        putJsonArray("content") {
                            addJsonObject { put("type", "text"); put("text", "ok") }
                        }
                    }
                    else -> JsonObject(emptyMap())
                }
                return JsonRpcResponse(id = 1, result = result)
            }
            override suspend fun notify(method: String, params: JsonObject?) {
                order += method
            }
            override fun close() {}
            override fun needsReconnect(): Boolean = false
        }
        val client = McpClient("fake", transport)
        val connecting = async { client.connect() }
        listStarted.await()
        val calling = async { client.callTool("echo", JsonObject(emptyMap())) }
        connecting.await()
        assertEquals("ok", calling.await().text)
        // tools/call 必须排在 tools/list 完成之后。
        assertEquals(
            listOf(
                "start:initialize", "end:initialize", "notifications/initialized",
                "start:tools/list", "end:tools/list", "start:tools/call", "end:tools/call"
            ),
            order
        )
    }

    /** 半握手（initialize 成功、tools/list 失败）后 callTool 必须补完整握手，不能直发 tools/call。 */
    @Test
    fun callTool_afterHalfHandshake_rehandshakesFirst() = runTest {
        var listFailures = 1
        val transport = object : McpTransport {
            val methods = mutableListOf<String>()
            override suspend fun request(method: String, params: JsonObject?): JsonRpcResponse {
                methods += method
                if (method == "tools/list" && listFailures > 0) {
                    listFailures--
                    throw McpException(message = "list failed")
                }
                val result = when (method) {
                    "tools/list" -> buildJsonObject {
                        putJsonArray("tools") { addJsonObject { put("name", "echo") } }
                    }
                    "tools/call" -> buildJsonObject {
                        putJsonArray("content") {
                            addJsonObject { put("type", "text"); put("text", "ok") }
                        }
                    }
                    else -> JsonObject(emptyMap())
                }
                return JsonRpcResponse(id = 1, result = result)
            }
            override suspend fun notify(method: String, params: JsonObject?) { methods += method }
            override fun close() {}
            // 传输层还活着：needsReconnect=false，此前会半握手放行。
            override fun needsReconnect(): Boolean = false
        }
        val client = McpClient("fake", transport)
        try {
            client.connect()
            org.junit.Assert.fail("Expected McpException")
        } catch (e: McpException) {
            // expected: tools/list 失败，握手未完成
        }
        transport.methods.clear()
        assertEquals("ok", client.callTool("echo", JsonObject(emptyMap())).text)
        assertEquals(
            listOf("initialize", "notifications/initialized", "tools/list", "tools/call"),
            transport.methods
        )
    }

    /** 从未 connect 时 callTool/refreshTools 先完整握手，不直发 tools/call 或 tools/list。 */
    @Test
    fun callTool_withoutConnect_handshakesFirst() = runTest {
        val transport = FakeTransport()
        val client = McpClient("fake", transport)
        assertEquals("ok", client.callTool("echo", JsonObject(emptyMap())).text)
        assertEquals(
            listOf("initialize", "notifications/initialized", "tools/list", "tools/call"),
            transport.methods
        )
        val transport2 = FakeTransport()
        McpClient("fake", transport2).refreshTools()
        assertEquals(
            listOf("initialize", "notifications/initialized", "tools/list"),
            transport2.methods
        )
    }

    /** 工具执行取消必须冒泡为 CancellationException，不能吞成工具错误结果。 */
    @Test
    fun mcpTool_cancellationPropagates() = runTest {
        val transport = object : McpTransport {
            override suspend fun request(method: String, params: JsonObject?): JsonRpcResponse {
                if (method == "tools/call") throw CancellationException("cancelled")
                val result = if (method == "tools/list") {
                    buildJsonObject {
                        putJsonArray("tools") { addJsonObject { put("name", "echo") } }
                    }
                } else {
                    JsonObject(emptyMap())
                }
                return JsonRpcResponse(id = 1, result = result)
            }
            override suspend fun notify(method: String, params: JsonObject?) {}
            override fun close() {}
        }
        val client = McpClient("fake", transport)
        client.connect()
        val tool = McpTool(client, client.tools.single())
        try {
            tool.execute(emptyMap())
            org.junit.Assert.fail("Expected CancellationException")
        } catch (e: CancellationException) {
            // expected
        }
    }
}
