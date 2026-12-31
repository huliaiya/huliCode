package com.hulicode.feature.imbridge

import com.hulicode.feature.imbridge.data.requireWecomSuccess
import com.hulicode.feature.imbridge.data.wecomErrcodeOrNull
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WecomReceiptTest {

    @Test
    fun errcodeParsing_requiresNumericField() {
        assertEquals(0, JSONObject("""{"errcode":0,"errmsg":"ok"}""").wecomErrcodeOrNull())
        assertEquals(40014, JSONObject("""{"errcode":40014}""").wecomErrcodeOrNull())
        // 缺字段/字符串形态不能默认成 0=成功。
        assertNull(JSONObject("""{"errmsg":"ok"}""").wecomErrcodeOrNull())
        assertNull(JSONObject("""{"errcode":"0"}""").wecomErrcodeOrNull())
        assertNull(JSONObject("""{}""").wecomErrcodeOrNull())
    }

    @Test
    fun requireSuccess_onlyErrcodeZeroPasses() {
        val json = requireWecomSuccess("""{"errcode":0,"errmsg":"ok"}""", "发送")
        assertEquals("ok", json.optString("errmsg"))
    }

    @Test
    fun requireSuccess_failuresAreNotSilent() {
        assertReceiptFails("""{"errcode":60020,"errmsg":"not allow to access from your ip"}""")
        assertReceiptFails("""{"errmsg":"ok"}""")
        assertReceiptFails("""{"errcode":"0"}""")
        assertReceiptFails("")
        assertReceiptFails("   ")
        assertReceiptFails("<html>502 Bad Gateway</html>")
    }

    private fun assertReceiptFails(raw: String) {
        try {
            requireWecomSuccess(raw, "发送")
            fail("应抛错而不是误报成功: $raw")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().isNotBlank())
        }
    }
}
