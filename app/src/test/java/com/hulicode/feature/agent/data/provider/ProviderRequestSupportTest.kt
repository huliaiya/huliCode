package com.hulicode.feature.agent.data.provider

import com.hulicode.feature.agent.domain.tool.ToolCall
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderRequestSupportTest {

    @Test
    fun sanitizeToolCalls_dropsNamelessSynthesizesIdDedupes() {
        val calls = sanitizeToolCalls(
            listOf(
                ToolCall(id = "", name = "readFile", arguments = JsonObject(emptyMap())),
                ToolCall(id = "c1", name = "", arguments = JsonObject(emptyMap())),
                ToolCall(id = "c2", name = "bash", arguments = JsonObject(emptyMap())),
                ToolCall(id = "c2", name = "bash", arguments = JsonObject(emptyMap()))
            )
        )
        assertEquals(2, calls.size)
        assertTrue(calls[0].id.isNotBlank())
        assertEquals("c2", calls[1].id)
    }

    @Test
    fun outputTokenClamp_repeatedClampRestoresOriginal() {
        val clamp = OutputTokenClamp()
        assertEquals(1_000, clamp.clamp(64_000, 99_000, 100_000, 64_000))
        // 瘦身重试再次 clamp 不能把原值覆盖成已收紧的值
        assertEquals(500, clamp.clamp(1_000, 99_500, 100_000, 64_000))
        assertEquals(64_000, clamp.restore())
        // restore 幂等
        assertEquals(null, clamp.restore())
    }

    @Test
    fun outputTokenClamp_floorWhenContextExhausted() {
        val clamp = OutputTokenClamp()
        assertEquals(
            OutputTokenClamp.MIN_CLAMPED_OUTPUT_TOKENS,
            clamp.clamp(64_000, 200_000, 100_000, 64_000)
        )
    }

    @Test
    fun normalizedImageMimeAndBase64() {
        assertEquals("image/jpeg", normalizedImageMimeType("image/jpg; charset=binary"))
        assertEquals("image/png", normalizedImageMimeType(null))
        assertEquals("abcd", normalizedBase64("ab\ncd "))
    }

    @Test
    fun sanitizeGeminiToolSchema_stripsUnsupportedKeysKeepsRef() {
        val schema = mapOf<String, Any>(
            "type" to "object",
            "\$schema" to "https://json-schema.org/draft/2020-12/schema",
            "additionalProperties" to false,
            "properties" to mapOf(
                "mode" to mapOf("const" to "fast")
            )
        )
        val cleaned = sanitizeGeminiToolSchema(schema)
        assertTrue("\$schema" !in cleaned)
        assertTrue("additionalProperties" !in cleaned)
        @Suppress("UNCHECKED_CAST")
        val mode = (cleaned["properties"] as Map<String, Any>)["mode"] as Map<String, Any>
        assertEquals(listOf("fast"), mode["enum"])

        val withRef = mapOf<String, Any>("\$ref" to "#/\$defs/X", "additionalProperties" to false)
        assertEquals(withRef, sanitizeGeminiToolSchema(withRef))
    }
}
