package com.hulicode.feature.agent.domain.provider

import org.junit.Assert.assertEquals
import org.junit.Test

class HttpErrorEnricherTest {

    @Test
    fun extractsMessageAndBusinessCodeFromCommonJsonShapes() {
        assertEquals(
            "请求过于频繁 (code=120)",
            extractHttpErrorDetail("""{"code":120,"msg":"请求过于频繁"}""")
        )
        assertEquals(
            "invalid api key (code=1001)",
            extractHttpErrorDetail("""{"error":{"code":1001,"message":"invalid api key"}}""")
        )
    }

    @Test
    fun extractsCodeWhenMessageIsMissingOrEmpty() {
        assertEquals("code=120", extractHttpErrorDetail("""{"error":{"code":120,"message":""}}"""))
        assertEquals("code=120", extractHttpErrorDetail("""{"errcode":120}"""))
    }

    @Test
    fun keepsPlainTextAndSupportsStringError() {
        assertEquals("upstream unavailable", extractHttpErrorDetail("upstream unavailable"))
        assertEquals("bad gateway", extractHttpErrorDetail("""{"error":"bad gateway"}"""))
    }
}
