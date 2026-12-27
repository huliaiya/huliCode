package com.hulicode.feature.imbridge

import com.hulicode.feature.imbridge.data.DingTalkChannel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DingTalkChannelTest {

    @Test
    fun sessionWebhook_onlyDingTalkHttps() {
        assertTrue(
            DingTalkChannel.isValidSessionWebhook(
                "https://oapi.dingtalk.com/robot/sendBySession?session=abc"
            )
        )
        // 劫持/SSRF 形态：内网、http、userinfo 伪装、后缀域名。
        assertFalse(DingTalkChannel.isValidSessionWebhook("https://169.254.169.254/latest/meta-data"))
        assertFalse(DingTalkChannel.isValidSessionWebhook("http://oapi.dingtalk.com/robot/send"))
        assertFalse(DingTalkChannel.isValidSessionWebhook("https://oapi.dingtalk.com@evil.example/x"))
        assertFalse(DingTalkChannel.isValidSessionWebhook("https://dingtalk.com.evil.example/x"))
        assertFalse(DingTalkChannel.isValidSessionWebhook(""))
    }
}
