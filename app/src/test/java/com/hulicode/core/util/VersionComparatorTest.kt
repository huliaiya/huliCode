package com.hulicode.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionComparatorTest {

    // ---- parseVersionTag ----

    @Test
    fun parseVersionTag_stripsVPrefix() {
        assertEquals("1.7.0", parseVersionTag("v1.7.0"))
        assertEquals("1.7.0-rc1", parseVersionTag("v1.7.0-rc1"))
    }

    @Test
    fun parseVersionTag_withoutVPrefix() {
        assertEquals("1.7.0", parseVersionTag("1.7.0"))
        assertEquals("1.7.0-dev.2", parseVersionTag("1.7.0-dev.2"))
    }

    @Test
    fun parseVersionTag_trimsWhitespace() {
        assertEquals("1.7.0", parseVersionTag("  v1.7.0  "))
    }

    @Test
    fun parseVersionTag_returnsNullForBlank() {
        assertNull(parseVersionTag(""))
        assertNull(parseVersionTag("   "))
    }

    @Test
    fun parseVersionTag_returnsNullForNonVersionTag() {
        assertNull(parseVersionTag("nightly"))
        assertNull(parseVersionTag("release-foo"))
        assertEquals("1.22.2-rc.112", parseVersionTag("V1.22.2-rc.112"))
    }

    @Test
    fun parseVersionTag_takesSegmentBeforeSpace() {
        assertEquals("1.7.0", parseVersionTag("1.7.0 extra metadata"))
    }

    // ---- splitVersion ----

    @Test
    fun splitVersion_plainRelease() {
        val (base, pre) = splitVersion("1.7.0")
        assertEquals("1.7.0", base)
        assertEquals("", pre)
    }

    @Test
    fun splitVersion_preRelease() {
        val (base, pre) = splitVersion("1.7.0-rc1")
        assertEquals("1.7.0", base)
        assertEquals("rc1", pre)
    }

    @Test
    fun splitVersion_stripsBuildHash() {
        val (base, pre) = splitVersion("1.7.0-dev.2+g04bc2fa")
        assertEquals("1.7.0", base)
        assertEquals("dev.2", pre)
    }

    // ---- compareVersions ----

    @Test
    fun compareVersions_equal() {
        assertEquals(0, compareVersions("1.7.0", "1.7.0"))
        assertEquals(0, compareVersions("1.7.0-rc1", "1.7.0-rc1"))
    }

    @Test
    fun compareVersions_higherBaseVersion() {
        assertTrue(compareVersions("1.7.0", "1.6.0") > 0)
        assertTrue(compareVersions("2.0.0", "1.9.9") > 0)
    }

    @Test
    fun compareVersions_lowerBaseVersion() {
        assertTrue(compareVersions("1.6.0", "1.7.0") < 0)
        assertTrue(compareVersions("1.9.9", "2.0.0") < 0)
    }

    @Test
    fun compareVersions_releaseVsPreRelease() {
        // 正式版 > 预发布版
        assertTrue(compareVersions("1.7.0", "1.7.0-rc1") > 0)
        assertTrue(compareVersions("1.7.0-rc1", "1.7.0") < 0)
    }

    @Test
    fun compareVersions_preReleaseOrdering() {
        // rc2 > rc1
        assertTrue(compareVersions("1.7.0-rc2", "1.7.0-rc1") > 0)
        assertTrue(compareVersions("1.7.0-rc1", "1.7.0-rc2") < 0)
    }

    @Test
    fun compareVersions_devVsRc() {
        // "dev" < "rc" (lexicographic)
        assertTrue(compareVersions("1.7.0-rc1", "1.7.0-dev.2+g04bc2fa") > 0)
    }

    @Test
    fun compareVersions_differentSegmentCount() {
        // 1.7 > 1.7.0 because 1.7 maps to [1,7], 1.7.0 maps to [1,7,0]
        // getOrElse fills missing with 0, so they're equal
        assertEquals(0, compareVersions("1.7", "1.7.0"))
    }

    @Test
    fun compareVersions_rcNeverAboveSameCoreRelease() {
        // 发版竞态防线：rc 序号再大也不大于同号正式版，稳定通道不会被 rc 顶掉
        assertTrue(compareVersions("1.22.2-rc.112", "1.22.2") < 0)
        assertTrue(compareVersions("1.22.2-rc.999", "1.22.2") < 0)
        assertTrue(compareVersions("1.22.2", "1.22.2-rc.112") > 0)
        // 下一版 rc 仍高于当前正式版
        assertTrue(compareVersions("1.22.3-rc.1", "1.22.2") > 0)
    }

    @Test
    fun compareVersions_rcDottedNumericOrdering() {
        assertTrue(compareVersions("1.22.2-rc.112", "1.22.2-rc.99") > 0)
        assertEquals(0, compareVersions("1.22.2-rc112", "1.22.2-rc.112"))
        assertEquals(0, compareVersions("v1.22.2", "1.22.2"))
    }

    @Test
    fun compareVersions_hugeNumericSegmentsDoNotShift() {
        // 超大数字段不得被丢弃错位：99999999999999999999 > 2，后续段不参与
        assertTrue(compareVersions("1.99999999999999999999.0", "1.2.999") > 0)
        assertTrue(compareVersions("1.2.999", "1.99999999999999999999.0") < 0)
        assertEquals(0, compareVersions("1.00099999999999999999999", "1.99999999999999999999"))
        // 预发布超大序号同样任意精度
        assertTrue(compareVersions("1.0.0-rc.99999999999999999999", "1.0.0-rc.2") > 0)
    }

    @Test
    fun hasPrereleaseSuffix_detectsRcAndStable() {
        assertTrue(hasPrereleaseSuffix("1.22.2-rc.112"))
        assertTrue(hasPrereleaseSuffix("v1.22.2-beta.1"))
        assertFalse(hasPrereleaseSuffix("1.22.2"))
        assertFalse(hasPrereleaseSuffix("1.22.2+g04bc2fa"))
    }
}
