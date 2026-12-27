package com.hulicode.feature.settings.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkVerifierTest {

    @Test
    fun higherVersionCode_isNewer() {
        assertTrue(isNewerInstall(1185, "1.13.1", 1184, "1.13.0"))
        assertTrue(isNewerInstall(1185, null, 1184, null))
    }

    @Test
    fun lowerVersionCode_isNotNewer() {
        assertFalse(isNewerInstall(1183, "1.13.0", 1184, "1.13.0"))
    }

    @Test
    fun sameVersionCode_releaseOverRc_isNewer() {
        assertTrue(isNewerInstall(1184, "1.13.0", 1184, "1.13.0-rc2"))
    }

    @Test
    fun sameVersionCode_sameVersionName_isNotNewer() {
        assertFalse(isNewerInstall(1184, "1.13.0", 1184, "1.13.0"))
    }

    @Test
    fun sameVersionCode_lowerVersionName_isNotNewer() {
        assertFalse(isNewerInstall(1184, "1.13.0-rc2", 1184, "1.13.0"))
    }

    @Test
    fun sameVersionCode_missingVersionName_isNotNewer() {
        assertFalse(isNewerInstall(1184, null, 1184, "1.13.0-rc2"))
        assertFalse(isNewerInstall(1184, "1.13.0", 1184, " "))
    }

    @Test
    fun versionNameMatchesTag_exactAndEquivalentForms() {
        assertTrue(versionNameMatchesTag("1.22.2-rc.113", "v1.22.2-rc.113"))
        assertTrue(versionNameMatchesTag("1.22.2-rc113", "v1.22.2-rc.113"))
        assertTrue(versionNameMatchesTag("1.22.2", "v1.22.2"))
    }

    @Test
    fun versionNameMatchesTag_rejectsRollbackAndGarbage() {
        // 镜像回滚到旧版（签名仍有效）必须被 tag 一致校验拦下
        assertFalse(versionNameMatchesTag("1.22.1", "v1.22.2"))
        assertFalse(versionNameMatchesTag("1.22.2-rc.112", "v1.22.2-rc.113"))
        assertFalse(versionNameMatchesTag(null, "v1.22.2"))
        assertFalse(versionNameMatchesTag("unknown", "v1.22.2"))
        assertFalse(versionNameMatchesTag("1.22.2", "nightly"))
    }

    @Test
    fun apkDownloadCandidates_noMirrorsMeansDirectOnly() {
        val url = "https://github.com/huliaiya/huliCode/releases/download/v1.0.0/hulicode-v1.0.0-arm64.apk"
        assertEquals(listOf(url), apkDownloadCandidates(url, emptyList()))
        val withMirror = apkDownloadCandidates(url, listOf("https://gh-proxy.org/"))
        assertEquals(2, withMirror.size)
        assertEquals(url, withMirror.last())
        assertTrue(withMirror.first().startsWith("https://gh-proxy.org/"))
    }

    @Test
    fun apkDownloadCap_knownSizeBoundsStream() {
        assertEquals(20_000_000L, apkDownloadCapBytes(20_000_000L))
        assertEquals(MAX_APK_BYTES, apkDownloadCapBytes(0L))
        assertEquals(MAX_APK_BYTES, apkDownloadCapBytes(MAX_APK_BYTES * 4))
    }

    @Test
    fun sanitizeApkFileName_rejectsTraversal() {
        assertEquals("hulicode-v1.0.0.apk", sanitizeApkFileName("hulicode-v1.0.0.apk"))
        assertEquals("evil.apk", sanitizeApkFileName("../../evil.apk"))
        assertNull(sanitizeApkFileName("evil.sh"))
        assertNull(sanitizeApkFileName(".hidden.apk"))
        assertNull(sanitizeApkFileName("a b.apk"))
    }
}
