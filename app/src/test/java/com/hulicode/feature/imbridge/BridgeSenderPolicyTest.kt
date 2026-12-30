package com.hulicode.feature.imbridge

import com.hulicode.feature.imbridge.domain.AllowList
import com.hulicode.feature.imbridge.domain.BridgeConfig
import com.hulicode.feature.imbridge.domain.BridgeSenderPolicy
import com.hulicode.feature.imbridge.domain.ChannelAccount
import com.hulicode.feature.imbridge.domain.ChannelKind
import com.hulicode.feature.imbridge.domain.sanitized
import com.hulicode.feature.imbridge.domain.withQrGrant
import com.hulicode.feature.imbridge.domain.withoutQrGrantsForAccount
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
    fun allowAll_cannotBorrowAutoSession() {
        val tg = account(ChannelKind.TELEGRAM, ownerId = "owner")
        val list = AllowList(allowAll = true)
        // 非所有者：AUTO / PLAN 退出恢复 AUTO / 目标运行中都不能驱动。
        assertFalse(BridgeSenderPolicy.canDriveSession(tg, list, "anyone", true, false, false))
        assertFalse(BridgeSenderPolicy.canDriveSession(tg, list, "anyone", false, true, false))
        assertFalse(BridgeSenderPolicy.canDriveSession(tg, list, "anyone", false, false, true))
        assertTrue(BridgeSenderPolicy.canDriveSession(tg, list, "anyone", false, false, false))
        // 所有者不受限。
        assertTrue(BridgeSenderPolicy.canDriveSession(tg, list, "owner", true, true, true))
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

    @Test
    fun qrGrant_revokeClearsAllowListEntry() {
        val granted = AllowList().withQrGrant("qq-1", ChannelKind.QQ, "openid1")
        assertEquals(listOf("openid1"), granted.qqUsers)
        val revoked = granted.withoutQrGrantsForAccount("qq-1")
        assertEquals(emptyList<String>(), revoked.qqUsers)
        assertEquals(0, revoked.qrGrants.size)

        val feishu = AllowList().withQrGrant("fs-1", ChannelKind.FEISHU, "ou_1")
        assertEquals(listOf("ou_1"), feishu.channelUsers["FEISHU"])
        assertEquals(
            emptyMap<String, List<String>>(),
            feishu.withoutQrGrantsForAccount("fs-1").channelUsers
        )
    }

    @Test
    fun qrGrant_manualEntrySurvivesRevoke() {
        // 扫码前已手动添加的条目，撤销机器人时不误删。
        val manual = AllowList(qqUsers = listOf("openid1"))
            .withQrGrant("qq-1", ChannelKind.QQ, "openid1")
        val revoked = manual.withoutQrGrantsForAccount("qq-1")
        assertEquals(listOf("openid1"), revoked.qqUsers)
        assertEquals(0, revoked.qrGrants.size)
    }

    @Test
    fun qrGrant_sharedByTwoBots_refCounted() {
        // 同一 open_id 被两个机器人扫码共用：撤一个保留，撤完才清。
        val both = AllowList()
            .withQrGrant("qq-1", ChannelKind.QQ, "openid1")
            .withQrGrant("qq-2", ChannelKind.QQ, "openid1")
        val oneLeft = both.withoutQrGrantsForAccount("qq-1")
        assertEquals(listOf("openid1"), oneLeft.qqUsers)
        val noneLeft = oneLeft.withoutQrGrantsForAccount("qq-2")
        assertEquals(emptyList<String>(), noneLeft.qqUsers)
    }

    @Test
    fun qrGrant_rescanSameAccount_replacesCreator() {
        val first = AllowList().withQrGrant("qq-1", ChannelKind.QQ, "openid-old")
        val rescanned = first.withoutQrGrantsForAccount("qq-1")
            .withQrGrant("qq-1", ChannelKind.QQ, "openid-new")
        assertEquals(listOf("openid-new"), rescanned.qqUsers)
        assertEquals(1, rescanned.qrGrants.size)
    }

    @Test
    fun matrixOwner_noServerNameCollision() {
        val matrix = account(ChannelKind.MATRIX)
        val list = AllowList(channelUsers = mapOf("MATRIX" to listOf("@alice:example.org")))
        assertTrue(
            BridgeSenderPolicy.isOwner(
                matrix, list, "matrix:!room:example.org:@alice:example.org"
            )
        )
        // 同服务器其他用户不得因末段同为 example.org 而冒充所有者。
        assertFalse(
            BridgeSenderPolicy.isOwner(
                matrix, list, "matrix:!room:example.org:@mallory:example.org"
            )
        )
        assertFalse(BridgeSenderPolicy.isOwner(matrix, list, "matrix:!room:example.org:example.org"))
        // 白名单填完整 userId 形态同样只认本人。
        val full = AllowList(
            channelUsers = mapOf("MATRIX" to listOf("matrix:!room:example.org:@alice:example.org"))
        )
        assertFalse(
            BridgeSenderPolicy.isOwner(
                matrix, full, "matrix:!other:example.org:@mallory:example.org"
            )
        )
    }
}
