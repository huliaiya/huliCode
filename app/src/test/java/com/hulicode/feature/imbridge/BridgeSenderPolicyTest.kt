package com.hulicode.feature.imbridge

import com.hulicode.feature.imbridge.domain.AllowList
import com.hulicode.feature.imbridge.domain.BridgeConfig
import com.hulicode.feature.imbridge.domain.BridgeSenderPolicy
import com.hulicode.feature.imbridge.domain.ChannelAccount
import com.hulicode.feature.imbridge.domain.ChannelKind
import com.hulicode.feature.imbridge.domain.sanitized
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeSenderPolicyTest {

    private fun account(kind: ChannelKind, ownerId: String = "") =
        ChannelAccount(id = "a1", kind = kind, label = "test", ownerId = ownerId)

    @Test
    fun defaultDeny_allChannels() {
        for (kind in ChannelKind.entries) {
            assertFalse(
                kind.name,
                BridgeSenderPolicy.isAllowed(account(kind), AllowList(), "someone")
            )
        }
    }

    @Test
    fun ownerIdAndAllowList_grantOwner() {
        val wx = account(ChannelKind.WEIXIN, ownerId = "owner-wx")
        assertTrue(BridgeSenderPolicy.isOwner(wx, AllowList(), "owner-wx"))
        assertFalse(BridgeSenderPolicy.isOwner(wx, AllowList(), "stranger"))

        val tg = account(ChannelKind.TELEGRAM)
        val list = AllowList(channelUsers = mapOf("TELEGRAM" to listOf("123456")))
        // userId 含会话段时，裸 ID 也能匹配。
        assertTrue(BridgeSenderPolicy.isOwner(tg, list, "tg:999:123456"))
        assertFalse(BridgeSenderPolicy.isOwner(tg, list, "tg:999:654321"))

        val qq = account(ChannelKind.QQ)
        assertTrue(BridgeSenderPolicy.isOwner(qq, AllowList(qqUsers = listOf("openid1")), "openid1"))
    }

    @Test
    fun allowAll_chatsButNotManagement() {
        val tg = account(ChannelKind.TELEGRAM)
        val list = AllowList(allowAll = true)
        assertTrue(BridgeSenderPolicy.isAllowed(tg, list, "anyone"))
        assertFalse(BridgeSenderPolicy.isOwner(tg, list, "anyone"))
        assertTrue(BridgeSenderPolicy.isManagementCommand("/allow"))
        assertTrue(BridgeSenderPolicy.isManagementCommand("/auto"))
        assertTrue(BridgeSenderPolicy.isManagementCommand("/send"))
        assertFalse(BridgeSenderPolicy.isManagementCommand("/help"))
    }

    @Test
    fun parseChannelUsers_roundTrip() {
        val parsed = BridgeSenderPolicy.parseChannelUsers(
            "telegram:123\ndiscord:456, telegram:789\nbogus:1\nnocolon"
        )
        assertEquals(listOf("123", "789"), parsed["TELEGRAM"])
        assertEquals(listOf("456"), parsed["DISCORD"])
        assertEquals(parsed, BridgeSenderPolicy.parseChannelUsers(BridgeSenderPolicy.formatChannelUsers(parsed)))
    }

    @Test
    fun sanitized_autoAllowCappedToReadOnly() {
        val config = BridgeConfig(
            autoAllowTools = listOf("Bash", "readFile", "memory", "appControl", "search")
        ).sanitized()
        assertEquals(listOf("readFile", "search"), config.autoAllowTools)
    }
}
