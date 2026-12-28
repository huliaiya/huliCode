package com.hulicode.feature.agent.domain.tool

import com.hulicode.feature.agent.domain.permission.PermissionChoice
import com.hulicode.feature.plugin.runtime.PluginObservationEvents
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 多会话并行授权语义：不同会话可同时挂起各自的授权请求（互不阻塞），
 * 侧边栏据 [ToolPermissionManager.awaitingSessionIds] 点亮，弹窗按插入顺序逐个展示，
 * resolve 按请求 id 精确唤醒对应会话。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ToolPermissionManagerTest {

    private fun req(id: String, sessionId: String) = PendingToolPermission(
        id = id,
        toolName = "Bash",
        title = "确认执行工具",
        summary = "",
        details = "",
        argsPreview = "",
        sessionId = sessionId
    )

    @Test
    fun twoSessionsPendSimultaneously_resolveByIdTargetsCorrectSession() = runBlocking {
        val mgr = ToolPermissionManager(PluginObservationEvents { null })

        val d1 = async { mgr.awaitApproval(req("id1", "s1")) }
        val d2 = async { mgr.awaitApproval(req("id2", "s2")) }

        withTimeout(1000) { while (mgr.awaitingSessionIds.value.size < 2) yield() }

        // 两个会话都点亮，互不阻塞
        assertEquals(setOf("s1", "s2"), mgr.awaitingSessionIds.value)
        // 弹窗展示最早进入的请求
        assertEquals("id1", mgr.pendingRequest.value?.id)
        // 按会话查询待决请求
        assertEquals("id2", mgr.pendingForSession("s2")?.id)

        // 先解决 s2（乱序），只唤醒 s2
        mgr.resolve("id2", PermissionChoice.ONCE)
        assertEquals(PermissionChoice.ONCE, d2.await())

        withTimeout(1000) { while (mgr.awaitingSessionIds.value != setOf("s1")) yield() }
        assertEquals("id1", mgr.pendingRequest.value?.id)
        assertNull(mgr.pendingForSession("s2"))

        mgr.resolve("id1", PermissionChoice.ALWAYS)
        assertEquals(PermissionChoice.ALWAYS, d1.await())

        assertNull(mgr.pendingRequest.value)
        assertTrue(mgr.awaitingSessionIds.value.isEmpty())
    }

    @Test
    fun cancelledRequest_oldIdDoesNotApproveSameSessionReplacement() = runTest {
        val mgr = ToolPermissionManager(PluginObservationEvents { null })
        val oldRequest = req("old-id", "s1")
        val old = async { mgr.awaitApproval(oldRequest) }
        runCurrent()
        assertEquals(oldRequest, mgr.pendingRequest.value)

        old.cancelAndJoin()
        assertNull(mgr.pendingRequest.value)
        assertTrue(mgr.awaitingSessionIds.value.isEmpty())

        val replacementRequest = req("new-id", "s1")
        val replacement = async { mgr.awaitApproval(replacementRequest) }
        runCurrent()
        assertEquals(oldRequest.toolName, replacementRequest.toolName)

        mgr.resolve(oldRequest.id, PermissionChoice.ONCE)
        runCurrent()

        assertTrue(replacement.isActive)
        assertEquals(replacementRequest, mgr.pendingRequest.value)
        assertEquals(replacementRequest, mgr.pendingForSession("s1"))
        assertEquals(setOf("s1"), mgr.awaitingSessionIds.value)

        mgr.resolve(replacementRequest.id, PermissionChoice.ONCE)
        assertEquals(PermissionChoice.ONCE, replacement.await())
        assertNull(mgr.pendingRequest.value)
        assertTrue(mgr.awaitingSessionIds.value.isEmpty())
    }

    @Test
    fun pluginOriginRequestStaysOutOfChatPopup() = runTest {
        val mgr = ToolPermissionManager(PluginObservationEvents { null })
        val pluginRequest = req("plugin-id", "plugin:demo")
            .copy(origin = PendingToolPermission.ORIGIN_PLUGIN)
        val plugin = async { mgr.awaitApproval(pluginRequest) }
        runCurrent()

        // 插件请求不占聊天页弹窗与侧边栏指示，但仍可按会话查询
        assertNull(mgr.pendingRequest.value)
        assertTrue(mgr.awaitingSessionIds.value.isEmpty())
        assertEquals("plugin-id", mgr.pendingForSession("plugin:demo")?.id)

        val chatRequest = req("chat-id", "s1")
        val chat = async { mgr.awaitApproval(chatRequest) }
        runCurrent()
        assertEquals("chat-id", mgr.pendingRequest.value?.id)
        assertEquals(setOf("s1"), mgr.awaitingSessionIds.value)

        mgr.resolve("plugin-id", PermissionChoice.ONCE)
        assertEquals(PermissionChoice.ONCE, plugin.await())
        assertEquals("chat-id", mgr.pendingRequest.value?.id)

        mgr.resolve("chat-id", PermissionChoice.REJECT)
        assertEquals(PermissionChoice.REJECT, chat.await())
        assertNull(mgr.pendingRequest.value)
        assertTrue(mgr.awaitingSessionIds.value.isEmpty())
    }

    @Test
    fun proactivePluginPermissionIsVisibleButCannotBeRememberedOrPersistedAsChat() = runTest {
        val mgr = ToolPermissionManager(PluginObservationEvents { null })
        val request = req("explicit", "source|opaque").copy(
            origin = PendingToolPermission.ORIGIN_PLUGIN_PERMISSION,
            pluginId = "demo",
            pluginName = "Demo"
        )
        val decision = async { mgr.awaitApproval(request) }
        runCurrent()
        assertEquals(request, mgr.pendingRequest.value)
        assertEquals(setOf("source|opaque"), mgr.awaitingSessionIds.value)
        assertNull(mgr.pendingChatForSession(request.sessionId))
        mgr.resolve(request.id, PermissionChoice.ALWAYS)
        runCurrent()
        assertTrue(decision.isActive)
        mgr.resolve(request.id, PermissionChoice.ONCE)
        assertEquals(PermissionChoice.ONCE, decision.await())
        assertNull(mgr.pendingRequest.value)
    }

    @Test
    fun sameSessionTwoRequests_bothInPendingRequests_secondSurvivesFirstResolve() = runTest {
        val mgr = ToolPermissionManager(PluginObservationEvents { null })
        val first = async { mgr.awaitApproval(req("id1", "s1")) }
        val second = async { mgr.awaitApproval(req("id2", "s1")) }
        runCurrent()
        // 同会话两个授权都必须逐条可见，通知才能给第二个也提醒。
        assertEquals(listOf("id1", "id2"), mgr.pendingRequests.value.map { it.id })

        mgr.resolve("id1", PermissionChoice.ONCE)
        runCurrent()
        assertEquals(PermissionChoice.ONCE, first.await())
        // 第一个解决后会话集合不变，但 pendingRequests 必须发射第二个。
        assertEquals(listOf("id2"), mgr.pendingRequests.value.map { it.id })
        assertEquals(setOf("s1"), mgr.awaitingSessionIds.value)

        mgr.resolve("id2", PermissionChoice.REJECT)
        assertEquals(PermissionChoice.REJECT, second.await())
        assertTrue(mgr.pendingRequests.value.isEmpty())
    }

    @Test
    fun duplicateRequestIds_bothPendAndResolveIndependently() = runTest {
        // 模型 toolCall id 可跨会话/同批碰撞：后到者不得覆盖先到者使其挂死，
        // 入口去重后两个请求都可见、各自按去重 id 精确 resolve。
        val mgr = ToolPermissionManager(PluginObservationEvents { null })
        val first = async { mgr.awaitApproval(req("dup", "s1")) }
        val second = async { mgr.awaitApproval(req("dup", "s2")) }
        runCurrent()
        assertEquals(listOf("dup", "dup#2"), mgr.pendingRequests.value.map { it.id })
        assertEquals("dup#2", mgr.pendingForSession("s2")?.id)

        mgr.resolve("dup#2", PermissionChoice.ONCE)
        runCurrent()
        assertEquals(PermissionChoice.ONCE, second.await())
        assertTrue(first.isActive)
        assertEquals(listOf("dup"), mgr.pendingRequests.value.map { it.id })

        mgr.resolve("dup", PermissionChoice.REJECT)
        assertEquals(PermissionChoice.REJECT, first.await())
        assertTrue(mgr.pendingRequests.value.isEmpty())
    }

    @Test
    fun strongConfirmation_notificationAndExternalChannelCannotAllow() = runTest {
        val mgr = ToolPermissionManager(PluginObservationEvents { null })
        val request = req("strong-id", "s1").copy(requiresInAppConfirmation = true)
        val decision = async { mgr.awaitApproval(request) }
        runCurrent()

        // 桥接/插件等远程通道仍不得批准强确认，请求保持挂起。
        assertFalse(mgr.resolveFromExternalChannel("strong-id", PermissionChoice.ONCE))
        runCurrent()
        assertTrue(decision.isActive)

        // 本地通知同样不得批准强确认：按钮未展开就可点，折叠态看不全
        // 即盲批，须回 App；请求保持挂起。
        assertFalse(mgr.resolveFromNotification("strong-id", PermissionChoice.ONCE))
        runCurrent()
        assertTrue(decision.isActive)
        // 通知通道绝不落「始终允许」；拒绝不受限。
        assertFalse(mgr.resolveFromNotification("strong-id", PermissionChoice.ALWAYS))
        assertTrue(mgr.resolveFromNotification("strong-id", PermissionChoice.REJECT))
        assertEquals(PermissionChoice.REJECT, decision.await())
    }

    @Test
    fun resolveUnknownId_isNoop() = runBlocking {
        val mgr = ToolPermissionManager(PluginObservationEvents { null })
        val d1 = async { mgr.awaitApproval(req("id1", "s1")) }
        withTimeout(1000) { while (mgr.pendingRequest.value == null) yield() }

        mgr.resolve("nonexistent", PermissionChoice.REJECT)
        // 原请求仍挂起
        assertTrue(d1.isActive)
        assertEquals("id1", mgr.pendingRequest.value?.id)

        mgr.resolve("id1", PermissionChoice.REJECT)
        assertEquals(PermissionChoice.REJECT, d1.await())
    }
}
