package com.hulicode.feature.imbridge

import com.hulicode.feature.imbridge.data.cutAtBoundary
import com.hulicode.feature.imbridge.data.splitForIm
import com.hulicode.feature.imbridge.data.toPlainText
import com.hulicode.feature.imbridge.domain.BridgeConfig
import com.hulicode.feature.imbridge.domain.ChannelAccount
import com.hulicode.feature.imbridge.domain.ChannelKind
import com.hulicode.feature.imbridge.domain.makePeerId
import com.hulicode.feature.imbridge.domain.parsePeerId
import com.hulicode.feature.imbridge.domain.sanitized
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImBridgeTextTest {

    @Test
    fun peerIdRoundTrip() {
        val qq = makePeerId(ChannelKind.QQ, "qq-1", "openid-9")
        assertEquals("qq:qq-1:c2c:openid-9", qq)
        val parsedQq = parsePeerId(qq)
        assertEquals(ChannelKind.QQ, parsedQq?.kind)
        assertEquals("qq-1", parsedQq?.accountId)
        assertEquals("openid-9", parsedQq?.userId)

        val wx = makePeerId(ChannelKind.WEIXIN, "wx-2", "user-7")
        assertEquals("wx:wx-2:user-7", wx)
        assertEquals("user-7", parsePeerId(wx)?.userId)
        assertNull(parsePeerId("unknown"))
    }

    @Test
    fun plainTextStripsMarkdownAndKeepsCode() {
        val text = toPlainText("## 标题\n\n**粗体** 和 `code`\n\n- 项目\n\n```\nval x = 1\n```")
        assertTrue(text.contains("标题"))
        assertTrue(text.contains("粗体 和 code"))
        assertTrue(text.contains("· 项目"))
        assertTrue(text.contains("val x = 1"))
        assertTrue(!text.contains("```"))
    }

    @Test
    fun splitAndBoundaryRespectLimit() {
        val text = (1..30).joinToString("\n") { "第 $it 行内容" }
        val chunks = splitForIm(text, 200)
        assertTrue(chunks.isNotEmpty())
        assertTrue(chunks.all { it.length <= 200 })
        assertEquals(text.replace("\n", "").length, chunks.joinToString("").length)
        assertEquals("第一句。", cutAtBoundary("第一句。第二句。", 1))
    }

    @Test
    fun sanitizeLimitsAccountsAndNormalizesLists() {
        val accounts = (1..8).map { ChannelAccount("qq-$it", ChannelKind.QQ, "  ") }
        val config = BridgeConfig(
            accounts = accounts,
            streamMinChars = 9999,
            allowList = com.hulicode.feature.imbridge.domain.AllowList(qqUsers = listOf(" a ", "a", ""))
        ).sanitized()
        assertEquals(5, config.accounts.size)
        assertEquals("QQ 机器人 1", config.accounts.first().label)
        assertEquals(2000, config.streamMinChars)
        assertEquals(listOf("a"), config.allowList.qqUsers)
    }
}
