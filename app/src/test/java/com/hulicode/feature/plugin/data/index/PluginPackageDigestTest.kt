package com.hulicode.feature.plugin.data.index

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PluginPackageDigestTest {

    private val hex = "a".repeat(64)

    @Test
    fun matchingAssetDigestPasses() {
        assertNull(pluginPackageDigestRejectReason(hex, "sha256:$hex", null))
        assertNull(pluginPackageDigestRejectReason(hex, hex.uppercase(), "sha256:$hex"))
    }

    @Test
    fun missingOrInvalidAssetDigestRejected() {
        assertNotNull(pluginPackageDigestRejectReason(hex, null, null))
        assertNotNull(pluginPackageDigestRejectReason(hex, "sha256:not-hex", null))
        assertNotNull(pluginPackageDigestRejectReason(hex, "", null))
    }

    @Test
    fun mismatchedDigestRejected() {
        assertNotNull(pluginPackageDigestRejectReason(hex, "sha256:" + "b".repeat(64), null))
        assertNotNull(pluginPackageDigestRejectReason(hex, "sha256:$hex", "c".repeat(64)))
        assertNotNull(pluginPackageDigestRejectReason(hex, "sha256:$hex", "bogus"))
    }

    @Test
    fun normalizeDigest() {
        assertEquals(hex, normalizeSha256Digest(" sha256:${hex.uppercase()} "))
        assertNull(normalizeSha256Digest("sha256:abc"))
        assertNull(normalizeSha256Digest(null))
    }
}
