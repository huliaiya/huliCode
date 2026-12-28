package com.hulicode.feature.settings.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateAssetSelectorTest {

    // ---- preferredAbiToken ----

    @Test
    fun preferredAbiToken_arm64() {
        assertEquals("arm64", preferredAbiToken(listOf("arm64-v8a", "armeabi-v7a", "armeabi")))
    }

    @Test
    fun preferredAbiToken_x86_64() {
        assertEquals("x86_64", preferredAbiToken(listOf("x86_64", "x86")))
    }

    @Test
    fun preferredAbiToken_followsDevicePreferenceOrder() {
        // Build.SUPPORTED_ABIS 按优先级排序，取第一个认识的架构
        assertEquals("arm64", preferredAbiToken(listOf("arm64-v8a", "x86_64")))
        assertEquals("x86_64", preferredAbiToken(listOf("x86_64", "arm64-v8a")))
    }

    @Test
    fun preferredAbiToken_unknownOrEmpty() {
        assertNull(preferredAbiToken(listOf("armeabi-v7a", "mips")))
        assertNull(preferredAbiToken(emptyList()))
    }

    // ---- selectUpdateAsset ----

    private fun asset(name: String) = UpdateAsset(
        name = name,
        url = "https://example.com/$name",
        size = 1L,
        sha256 = null
    )

    @Test
    fun selectUpdateAsset_exactAbiMatch() {
        val assets = listOf(
            asset("hulicode-arm64-v1.12.0-rc4.apk"),
            asset("hulicode-universal-v1.12.0-rc4.apk"),
            asset("hulicode-x86_64-v1.12.0-rc4.apk")
        )
        assertEquals(
            "hulicode-arm64-v1.12.0-rc4.apk",
            selectUpdateAsset(assets, "v1.12.0-rc4", "arm64")?.name
        )
        assertEquals(
            "hulicode-x86_64-v1.12.0-rc4.apk",
            selectUpdateAsset(assets, "v1.12.0-rc4", "x86_64")?.name
        )
    }

    @Test
    fun selectUpdateAsset_fallsBackToUniversal() {
        val assets = listOf(
            asset("hulicode-arm64-v1.12.0-rc4.apk"),
            asset("hulicode-universal-v1.12.0-rc4.apk")
        )
        // 目标架构的包缺失时退到 universal，而不是直接放弃应用内更新
        assertEquals(
            "hulicode-universal-v1.12.0-rc4.apk",
            selectUpdateAsset(assets, "v1.12.0-rc4", "x86_64")?.name
        )
        // 设备架构认不出来（null）同样退 universal
        assertEquals(
            "hulicode-universal-v1.12.0-rc4.apk",
            selectUpdateAsset(assets, "v1.12.0-rc4", null)?.name
        )
    }

    @Test
    fun selectUpdateAsset_ignoresMappingAndNonApk() {
        val assets = listOf(
            asset("hulicode-universal-v1.12.0-rc4-mapping.txt.gz"),
            asset("hulicode-universal-v1.12.0-rc4.apk")
        )
        assertEquals(
            "hulicode-universal-v1.12.0-rc4.apk",
            selectUpdateAsset(assets, "v1.12.0-rc4", "arm64")?.name
        )
    }

    @Test
    fun selectUpdateAsset_exactNameOnly_noDebugOrTestVariant() {
        // 只认精确名：退让「含架构段」会选中 debug/test 变体包，必须返回 null
        val assets = listOf(
            asset("hulicode-v1.12.0-rc4-arm64-debug.apk"),
            asset("hulicode-v1.12.0-rc4-arm64-test.apk"),
            asset("hulicode-arm64-1.12.0-rc4.apk"),
            asset("hulicode-universal-debug-v1.12.0-rc4.apk")
        )
        assertNull(selectUpdateAsset(assets, "v1.12.0-rc4", "arm64"))
    }

    @Test
    fun isMirrorRollback_detectsOlderThanSeen() {
        org.junit.Assert.assertTrue(isMirrorRollback(listOf("1.22.1", "1.22.0"), "1.22.2"))
        org.junit.Assert.assertFalse(isMirrorRollback(listOf("1.22.2"), "1.22.2"))
        org.junit.Assert.assertFalse(isMirrorRollback(listOf("1.22.3"), "1.22.2"))
        org.junit.Assert.assertFalse(isMirrorRollback(listOf("1.22.1"), null))
        org.junit.Assert.assertFalse(isMirrorRollback(emptyList(), "1.22.2"))
    }

    @Test
    fun selectUpdateAsset_currentWorkflowNaming() {
        // 当前双架构工作流：hulicode-<tag>-<架构>.apk
        val assets = listOf(
            asset("hulicode-v1.22.2-rc.98-arm64.apk"),
            asset("hulicode-v1.22.2-rc.98-x86_64.apk")
        )
        assertEquals(
            "hulicode-v1.22.2-rc.98-arm64.apk",
            selectUpdateAsset(assets, "v1.22.2-rc.98", "arm64")?.name
        )
        assertEquals(
            "hulicode-v1.22.2-rc.98-x86_64.apk",
            selectUpdateAsset(assets, "v1.22.2-rc.98", "x86_64")?.name
        )
    }

    @Test
    fun selectUpdateAsset_nullWhenOnlyOtherArchPublished() {
        // 双架构分开发版窗口期：只有 x86_64 时 arm64 设备选不到包，更新检查据此跳过该版本
        val assets = listOf(asset("hulicode-v1.22.3-rc.1-x86_64.apk"))
        assertNull(selectUpdateAsset(assets, "v1.22.3-rc.1", "arm64"))
    }

    @Test
    fun selectUpdateAsset_nullWhenNoApk() {
        assertNull(
            selectUpdateAsset(
                listOf(asset("hulicode-universal-v1.12.0-rc4-mapping.txt.gz")),
                "v1.12.0-rc4",
                "arm64"
            )
        )
        assertNull(selectUpdateAsset(emptyList(), "v1.12.0-rc4", "arm64"))
    }
}
