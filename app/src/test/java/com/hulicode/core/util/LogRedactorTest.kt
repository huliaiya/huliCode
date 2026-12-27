package com.hulicode.core.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 统一日志脱敏：日志落盘、分享、工具参数共用规则的覆盖面。 */
class LogRedactorTest {

    @Test
    fun redactsCommonSecretForms() {
        val samples = listOf(
            "Authorization: Bearer abcdefgh12345678",
            "api_key=sk-live-1234567890",
            "{\"password\":\"hunter2-secret\"}",
            "--token abcdefgh12345678",
            "https://user:p4ssw0rd@example.com/path",
            "https://example.com/callback?access_token=abcdefgh12345678&x=1",
            "Cookie: session=abcdefgh12345678",
            "export MY_API_TOKEN='abcdefgh12345678'",
            "HULICODE_CRED_FOO='abcdefgh12345678'",
            "token is ghp_abcdefgh12345678",
            "ssh ibssh_abcdefgh12345678@ssh.example.com",
            "X-Api-Key: abcdefgh12345678"
        )
        for (sample in samples) {
            val out = LogRedactor.redact(sample)
            assertFalse("未脱敏: $sample -> $out", out.contains("abcdefgh12345678"))
            assertFalse("未脱敏: $sample -> $out", out.contains("hunter2-secret"))
            assertFalse("未脱敏: $sample -> $out", out.contains("p4ssw0rd"))
        }
    }

    @Test
    fun keepsNormalTextIntact() {
        val text = "构建完成，耗时 12 秒，输出文件 app-release.apk"
        assertTrue(LogRedactor.redact(text) == text)
    }

    @Test
    fun redactsBareTokens() {
        val bare = "aB3dE6gH9jK2mN5pQ8sT1vW4yZ7cF0hJ"
        val out = LogRedactor.redact("value $bare end")
        assertFalse(out.contains(bare))
        val huli = "huli_aB3dE6gH9jK2mN5pQ8sT1vW4"
        assertFalse(LogRedactor.redact("token $huli").contains(huli))
        // git SHA（纯小写 hex）不误伤。
        val sha = "0123456789abcdef0123456789abcdef01234567"
        assertTrue(LogRedactor.redact("commit $sha").contains(sha))
    }

    @Test
    fun redactsQuotedPasswordAndWebhookPathToken() {
        val out = LogRedactor.redact(
            "password=\"my pass phrase\" url https://example.com/webhook/abc123XYZtoken"
        )
        assertFalse(out.contains("my pass phrase"))
        assertFalse(out.contains("abc123XYZtoken"))
    }
}
