package com.hulicode.feature.imbridge

import com.hulicode.feature.imbridge.data.FeishuQrPoll
import com.hulicode.feature.imbridge.data.WecomQrPoll
import com.hulicode.feature.imbridge.data.isTrustedBotQrUrl
import com.hulicode.feature.imbridge.data.parseFeishuQrBegin
import com.hulicode.feature.imbridge.data.parseFeishuQrPoll
import com.hulicode.feature.imbridge.data.parseWecomQrGenerate
import com.hulicode.feature.imbridge.data.parseWecomQrQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BotQrOnboardingTest {

    @Test
    fun wecomGenerate_parsesSessionAndRejectsForeignHost() {
        val session = parseWecomQrGenerate(
            """{"data":{"scode":"abc","auth_url":"https://work.weixin.qq.com/ai/qc/c?s=abc"}}"""
        )
        assertEquals("abc", session.scode)
        try {
            parseWecomQrGenerate(
                """{"data":{"scode":"abc","auth_url":"https://work.weixin.qq.com.evil.example/c"}}"""
            )
            fail("foreign host must be rejected")
        } catch (expected: Exception) {
            // expected
        }
    }

    @Test
    fun wecomQuery_pendingThenDone() {
        assertTrue(parseWecomQrQuery("""{"data":{"status":"init"}}""") is WecomQrPoll.Pending)
        val done = parseWecomQrQuery(
            """{"data":{"status":"success","bot_info":{"botid":"bot-1","secret":"s3cret"}}}"""
        )
        assertTrue(done is WecomQrPoll.Done)
        assertEquals("bot-1", (done as WecomQrPoll.Done).credential.id)
        assertTrue(parseWecomQrQuery("""{"data":{"status":"expired"}}""") is WecomQrPoll.Failed)
        assertTrue(parseWecomQrQuery("not json") is WecomQrPoll.Pending)
    }

    @Test
    fun feishuBegin_parsesVerificationUrl() {
        val session = parseFeishuQrBegin(
            """{"device_code":"dc","user_code":"ABCD-EFGH","verification_uri_complete":"https://open.feishu.cn/page/launcher?user_code=ABCD-EFGH","expires_in":3600,"interval":5}"""
        )
        assertEquals("dc", session.deviceCode)
        assertEquals(5L, session.intervalSeconds)
        assertTrue(session.verificationUrl.startsWith("https://open.feishu.cn/"))
    }

    @Test
    fun feishuPoll_pendingSlowDownDoneAndDenied() {
        assertTrue(
            parseFeishuQrPoll("""{"error":"authorization_pending","code":20094}""") is FeishuQrPoll.Pending
        )
        assertTrue(parseFeishuQrPoll("""{"error":"slow_down"}""") is FeishuQrPoll.SlowDown)
        assertTrue(
            parseFeishuQrPoll(
                """{"error":"authorization_pending","user_info":{"tenant_brand":"lark"}}"""
            ) is FeishuQrPoll.SwitchToLark
        )
        val done = parseFeishuQrPoll(
            """{"client_id":"cli_x","client_secret":"sec","user_info":{"open_id":"ou_1","tenant_brand":"feishu"}}"""
        )
        assertTrue(done is FeishuQrPoll.Done)
        assertEquals("ou_1", (done as FeishuQrPoll.Done).credential.ownerId)
        assertTrue(parseFeishuQrPoll("""{"error":"access_denied"}""") is FeishuQrPoll.Failed)
        assertTrue(parseFeishuQrPoll("""{"error":"expired_token"}""") is FeishuQrPoll.Failed)
    }

    @Test
    fun trustedQrUrl_onlyOfficialHttpsHosts() {
        assertTrue(isTrustedBotQrUrl("https://open.feishu.cn/page/launcher", setOf("open.feishu.cn")))
        assertTrue(isTrustedBotQrUrl("https://accounts.larksuite.com/x", setOf("accounts.larksuite.com")))
        assertFalse(isTrustedBotQrUrl("http://open.feishu.cn/page/launcher", setOf("open.feishu.cn")))
        assertFalse(isTrustedBotQrUrl("https://open.feishu.cn@evil.example/x", setOf("open.feishu.cn")))
        assertFalse(isTrustedBotQrUrl("https://feishu.cn.evil.example/x", setOf("open.feishu.cn")))
        assertFalse(isTrustedBotQrUrl("", setOf("open.feishu.cn")))
        assertFalse(isTrustedBotQrUrl("https://sub.open.feishu.cn/x", setOf("open.feishu.cn")))
        assertFalse(isTrustedBotQrUrl("https://open.feishu.cn:8443/x", setOf("open.feishu.cn")))
    }
}
