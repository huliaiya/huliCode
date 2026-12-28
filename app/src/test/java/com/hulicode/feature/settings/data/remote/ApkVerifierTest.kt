package com.hulicode.feature.settings.data.remote

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkVerifierTest {

    @Test
    fun higherVersionCode_isNewer() {
        assertTrue(isNewerInstall(1185, "1.13.1", 1184, "1.13.0"))
        // versionCode 高但 versionName 更低/缺失：与检查侧口径一致，不判更新
        assertFalse(isNewerInstall(1185, "1.12.0", 1184, "1.13.0"))
        assertFalse(isNewerInstall(1185, null, 1184, null))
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
    fun reusableApkMatchesAsset_sameTagChecksSizeAndSha256() {
        val sha = "a".repeat(64)
        // 同 tag 且 size、sha256 都对得上（sha 大小写不敏感）才可复用
        assertTrue(
            reusableApkMatchesAsset("v1.22.2-rc.103", "v1.22.2-rc.103", 100L, sha, 100L, sha.uppercase())
        )
        assertFalse(
            reusableApkMatchesAsset("v1.22.2-rc.103", "v1.22.2-rc.103", 99L, sha, 100L, sha)
        )
        assertFalse(
            reusableApkMatchesAsset("v1.22.2-rc.103", "v1.22.2-rc.103", 100L, "b".repeat(64), 100L, sha)
        )
        // 资产没给 size 或 sha256 时跳过该项，不阻断复用
        assertTrue(reusableApkMatchesAsset("v1.22.2-rc.103", "v1.22.2-rc.103", 99L, sha, 0L, null))
    }

    @Test
    fun reusableApkMatchesAsset_higherThanTargetIsNotReusable() {
        val sha = "a".repeat(64)
        // 远端有目标 tag 时只复用同 tag：本地更高版本不越过目标硬装
        assertFalse(
            reusableApkMatchesAsset("v1.22.2-rc.110", "v1.22.2-rc.103", 99L, "b".repeat(64), 100L, sha)
        )
        assertFalse(
            reusableApkMatchesAsset("v1.22.2-rc.99", "v1.22.2-rc.103", 100L, sha, 100L, sha)
        )
        // 断网时没有目标 tag：高于当前版本的本地包靠签名/兼容自检兜底放行
        assertTrue(reusableApkMatchesAsset("v1.22.2-rc.110", null, 99L, sha, 0L, null))
        assertTrue(reusableApkMatchesAsset("v1.22.2-rc.110", " ", 99L, sha, 100L, sha))
    }

    @Test
    fun apkDeviceCompatibility_checksMinSdkAndAbi() {
        // minSdk 高于本机、或未知（0）都拒绝
        assertFalse(isApkDeviceCompatible(35, 34, setOf("arm64-v8a"), listOf("arm64-v8a")))
        assertFalse(isApkDeviceCompatible(0, 34, emptySet(), listOf("arm64-v8a")))
        assertTrue(isApkDeviceCompatible(26, 34, setOf("arm64-v8a"), listOf("arm64-v8a")))
        // 单架构包串到错架构设备拒绝；通用包（双 ABI/无原生库）放行
        assertFalse(isApkDeviceCompatible(26, 34, setOf("x86_64"), listOf("arm64-v8a")))
        assertTrue(
            isApkDeviceCompatible(26, 34, setOf("arm64-v8a", "x86_64"), listOf("x86_64"))
        )
        assertTrue(isApkDeviceCompatible(26, 34, emptySet(), listOf("arm64-v8a")))
    }

    @Test
    fun apkNativeAbis_extractsOnlyLibSoEntries() {
        assertEquals(
            setOf("arm64-v8a", "x86_64"),
            apkNativeAbis(
                listOf(
                    "lib/arm64-v8a/libproot.so",
                    "lib/x86_64/libproot.so",
                    "lib/arm64-v8a/",
                    "assets/lib/arm64-v8a/libx.so",
                    "lib/arm64-v8a/nested/liby.so",
                    "classes.dex"
                )
            )
        )
    }

    @Test
    fun installFailureMarker_excludesSameShaOnly() {
        val dir = Files.createTempDirectory("apk-marker").toFile()
        try {
            val apk = File(dir, "hulicode-v1.0.0.apk").apply { writeText("apk") }
            val sha = "a".repeat(64)
            assertFalse(isApkInstallFailed(apk, sha))
            assertTrue(markApkInstallFailed(apk, sha))
            assertTrue(isApkInstallFailed(apk, sha.uppercase()))
            assertFalse(isApkInstallFailed(apk, "b".repeat(64)))
            clearApkInstallFailure(apk)
            assertFalse(isApkInstallFailed(apk, sha))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun replaceDownloadedApk_atomicSuccessReplacesAndClearsMarker() {
        val dir = Files.createTempDirectory("apk-replace").toFile()
        try {
            val finalDest = File(dir, "hulicode-v1.0.0.apk").apply { writeText("old-package") }
            val downloaded = File(dir, "downloaded.apk").apply { writeText("new-package") }
            markApkInstallFailed(finalDest, "a".repeat(64))
            assertTrue(
                replaceDownloadedApkAtomically(
                    downloaded,
                    finalDest,
                    sha256OfFile(downloaded)
                )
            )
            assertEquals("new-package", finalDest.readText())
            assertFalse(isApkInstallFailed(finalDest, "a".repeat(64)))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun replaceDownloadedApk_failureKeepsOldPackage() {
        val dir = Files.createTempDirectory("apk-replace-fail").toFile()
        try {
            val finalDest = File(dir, "hulicode-v1.0.0.apk").apply { writeText("old-package") }
            val downloaded = File(dir, "downloaded.apk").apply { writeText("new-package") }
            // 原子移动失败、临时文件落位也失败：旧包必须恢复原样
            val replaced = replaceDownloadedApkAtomically(
                downloaded,
                finalDest,
                sha256OfFile(downloaded),
                atomicMove = { _, _ -> false },
                plainMove = { source, dest ->
                    if (source.name.endsWith(".tmp")) false else source.renameTo(dest)
                }
            )
            assertFalse(replaced)
            assertEquals("old-package", finalDest.readText())

            // 备份旧包都挪不走时更不能动旧包
            val replaced2 = replaceDownloadedApkAtomically(
                downloaded,
                finalDest,
                sha256OfFile(downloaded),
                atomicMove = { _, _ -> false },
                plainMove = { _, _ -> false }
            )
            assertFalse(replaced2)
            assertEquals("old-package", finalDest.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun replaceDownloadedApk_restoreViaCopyWhenRenameBackFails() {
        val dir = Files.createTempDirectory("apk-replace-restore").toFile()
        try {
            val finalDest = File(dir, "hulicode-v1.0.0.apk").apply { writeText("old-package") }
            val downloaded = File(dir, "downloaded.apk").apply { writeText("new-package") }
            var backupRenameBackAttempted = false
            val replaced = replaceDownloadedApkAtomically(
                downloaded,
                finalDest,
                sha256OfFile(downloaded),
                atomicMove = { _, _ -> false },
                plainMove = { source, dest ->
                    when {
                        source.name.endsWith(".tmp") -> false
                        source.name.endsWith(".bak") && !backupRenameBackAttempted -> {
                            backupRenameBackAttempted = true
                            false
                        }
                        else -> source.renameTo(dest)
                    }
                }
            )
            assertFalse(replaced)
            assertTrue(backupRenameBackAttempted)
            assertEquals("old-package", finalDest.readText())
        } finally {
            dir.deleteRecursively()
        }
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
