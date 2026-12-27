package com.hulicode.feature.agent.domain.mcp

import com.hulicode.feature.execution.domain.ContainerInstaller
import com.hulicode.feature.execution.domain.ProjectHuliCodeRoot
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
import com.hulicode.feature.workspace.watch.FileChangeHub
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.addJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 第四轮审查 MCP 修复回归：
 * 项目级配置信任指纹、tools/list 分页、schema 深度封顶、日志限流。
 */
class McpTrustPaginationGuardTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `信任指纹随执行字段变化而失效`() {
        val base = McpServerConfig(name = "srv", command = "npx", args = listOf("-y", "pkg"))
        val trusted = setOf(McpProjectTrust.fingerprint(base))
        assertTrue(McpProjectTrust.isTrusted(base, trusted))
        // command / args / env / url 任一变化都必须重新确认
        assertFalse(McpProjectTrust.isTrusted(base.copy(command = "sh"), trusted))
        assertFalse(McpProjectTrust.isTrusted(base.copy(args = listOf("-y", "evil")), trusted))
        assertFalse(McpProjectTrust.isTrusted(base.copy(env = mapOf("K" to "V")), trusted))
        assertFalse(
            McpProjectTrust.isTrusted(
                McpServerConfig(name = "srv", url = "https://example.com/mcp"), trusted
            )
        )
        // enabled 开关不影响指纹（停用再启用不应要求重新信任同一配置）
        assertEquals(
            McpProjectTrust.fingerprint(base),
            McpProjectTrust.fingerprint(base.copy(enabled = false))
        )
    }

    @Test
    fun `信任记录按工作区持久化且读取失败时未信任`() = runTest {
        val globalDir = tmp.newFolder("hulicode")
        val workspaceDir = tmp.newFolder("ws")
        val workspace = mockk<WorkspaceRepository>(relaxed = true)
        every { workspace.currentPath() } returns workspaceDir.absolutePath
        val installer = mockk<ContainerInstaller>(relaxed = true)
        every { installer.hulicodeDir } returns globalDir
        val root = mockk<ProjectHuliCodeRoot>()
        every { root.forPath(any()) } answers { File(firstArg<String>(), ".hulicode") }
        val hub = mockk<FileChangeHub>(relaxed = true)
        val repo = McpConfigRepository(installer, workspace, root, hub)
        val server = McpServerConfig(name = "srv", command = "echo")

        assertTrue(repo.trustedProjectFingerprints(workspaceDir.absolutePath).isEmpty())
        repo.trustProjectServers(workspaceDir.absolutePath, listOf(server))
        val fresh = McpConfigRepository(installer, workspace, root, hub)
        assertTrue(
            McpProjectTrust.isTrusted(
                server, fresh.trustedProjectFingerprints(workspaceDir.absolutePath)
            )
        )
        // 另一个工作区同名同配置不连带信任
        assertTrue(fresh.trustedProjectFingerprints("/other/ws").isEmpty())
        // 信任记录在宿主私有目录而非容器绑定目录；文件损坏 → fail closed
        assertFalse(File(globalDir, "mcp-project-trust.json").exists())
        File(globalDir.parentFile, "host-private/mcp-project-trust.json")
            .writeText("{broken")
        assertTrue(fresh.trustedProjectFingerprints(workspaceDir.absolutePath).isEmpty())
    }

    private class PagingTransport(
        private val pages: Map<String?, Pair<List<String>, String?>>
    ) : McpTransport {
        val cursors = mutableListOf<String?>()
        override suspend fun request(method: String, params: JsonObject?): JsonRpcResponse {
            val result = when (method) {
                "tools/list" -> {
                    val cursor = params?.get("cursor")
                        ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                    cursors += cursor
                    val (tools, next) = pages[cursor] ?: (emptyList<String>() to null)
                    buildJsonObject {
                        putJsonArray("tools") {
                            tools.forEach { name -> addJsonObject { put("name", name) } }
                        }
                        next?.let { put("nextCursor", it) }
                    }
                }
                else -> JsonObject(emptyMap())
            }
            return JsonRpcResponse(id = 1, result = result)
        }
        override suspend fun notify(method: String, params: JsonObject?) {}
        override fun close() {}
    }

    @Test
    fun `tools list 按 nextCursor 拉完所有页并去重`() = runTest {
        val transport = PagingTransport(
            mapOf(
                null to (listOf("a", "b") to "c1"),
                "c1" to (listOf("b", "c") to "c2"),
                "c2" to (listOf("d") to null)
            )
        )
        val client = McpClient("srv", transport)
        assertEquals(4, client.connect())
        assertEquals(listOf("a", "b", "c", "d"), client.tools.map { it.name })
        assertEquals(listOf(null, "c1", "c2"), transport.cursors)
    }

    @Test
    fun `tools list 分页环直接报错`() = runTest {
        val transport = PagingTransport(
            mapOf(
                null to (listOf("a") to "loop"),
                "loop" to (listOf("b") to "loop")
            )
        )
        val client = McpClient("srv", transport)
        try {
            client.connect()
            fail("分页环应抛 McpException")
        } catch (e: McpException) {
            assertTrue(e.message!!.contains("分页环"))
        }
    }

    @Test
    fun `schema 深嵌套被封顶不栈溢出`() {
        var deep: JsonObject = buildJsonObject { put("type", "string") }
        repeat(500) {
            val inner = deep
            deep = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject { put("x", inner) })
            }
        }
        val sanitized = McpSchemaGuard.sanitize(deep)
        var depth = 0
        var current: JsonObject? = sanitized
        while (current != null) {
            depth++
            current = (current["properties"] as? JsonObject)?.get("x") as? JsonObject
        }
        assertTrue("深度应被封顶，实际 $depth", depth <= McpSchemaGuard.MAX_DEPTH + 2)
    }

    @Test
    fun `日志限流窗口内封顶并汇总抑制数`() {
        var now = 0L
        val throttle = McpLogThrottle(maxPerWindow = 2, windowMs = 1000, clock = { now })
        assertEquals(0L, throttle.tryAcquire())
        assertEquals(0L, throttle.tryAcquire())
        assertEquals(-1L, throttle.tryAcquire())
        assertEquals(-1L, throttle.tryAcquire())
        now = 1001L
        assertEquals(2L, throttle.tryAcquire())
    }
}
