package com.hulicode.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 信任记录 HMAC 信封：签名往返、篡改拒绝、旧无签名格式作废。 */
class TrustFileHmacTest {

    private val key = ByteArray(32) { it.toByte() }
    private val payload = """{"trusted":{"/ws":["abc"]}}"""

    @Test
    fun wrapUnwrapRoundTrip() {
        val wrapped = TrustFileHmac.wrapWithKey(payload, key)
        assertEquals(payload, TrustFileHmac.unwrapWithKey(wrapped, key))
    }

    @Test
    fun tamperedPayloadRejected() {
        val wrapped = TrustFileHmac.wrapWithKey(payload, key)
        val tampered = wrapped.replace("abc", "evil")
        assertNull(TrustFileHmac.unwrapWithKey(tampered, key))
    }

    @Test
    fun legacyUnsignedRejected() {
        assertNull(TrustFileHmac.unwrapWithKey(payload, key))
    }

    @Test
    fun wrongKeyRejected() {
        val wrapped = TrustFileHmac.wrapWithKey(payload, key)
        assertNull(TrustFileHmac.unwrapWithKey(wrapped, ByteArray(32) { 9 }))
    }
}
