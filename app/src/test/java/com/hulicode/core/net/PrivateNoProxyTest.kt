package com.hulicode.core.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 容器环境 NO_PROXY 恒合并私有网段：自定义列表漏写也不能把局域网送去代理。 */
class PrivateNoProxyTest {

    @Test
    fun customListStillKeepsPrivateRanges() {
        val merged = mergePrivateNoProxy("example.com")
        assertTrue(merged.split(',').contains("example.com"))
        assertTrue(merged.split(',').contains("192.168.0.0/16"))
        assertTrue(merged.split(',').contains("10.0.0.0/8"))
        assertTrue(merged.split(',').contains(".local"))
    }

    @Test
    fun blankFallsBackToDefaultAndMergesWithoutDuplicates() {
        val merged = mergePrivateNoProxy("")
        val entries = merged.split(',')
        assertEquals(entries.size, entries.toSet().size)
        assertTrue(entries.contains("localhost"))
        assertTrue(entries.contains("100.64.0.0/10"))
    }
}
