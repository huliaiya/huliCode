package com.hulicode.feature.settings.data.remote

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import androidx.core.content.pm.PackageInfoCompat
import com.hulicode.core.util.compareVersions
import com.hulicode.core.util.parseVersionTag
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** 更新包自检结果。 */
sealed interface ApkVerifyResult {
    /** 通过：包名与签名都与已装 App 一致，且版本高于已装版本。 */
    data class Ok(val versionCode: Long) : ApkVerifyResult

    /** 不是可解析的安装包（下载到 HTML 错误页、文件被截断等）。 */
    data object NotAnApk : ApkVerifyResult

    /** 包名不符：镜像返回了别的应用的包。 */
    data class PackageMismatch(val actual: String) : ApkVerifyResult

    /** 签名证书与已装 App 不一致（改包、F-Droid 版、本地无 keystore 的包等）。 */
    data object SignatureMismatch : ApkVerifyResult

    /** 版本不高于已装 App（versionCode 更低，或 versionCode 相同且版本名不更高）。 */
    data class NotNewer(val versionCode: Long) : ApkVerifyResult

    // 包内版本名与目标 Release tag 不一致：镜像回滚到旧版或串了别的版本，拒绝安装。
    data class VersionMismatch(val actual: String?, val expectedTag: String) : ApkVerifyResult

    // 包要求的 minSdk 高于本机，或包内原生库没有本机支持的 ABI：装上也跑不了，拒绝复用/安装。
    data class Incompatible(val minSdkVersion: Int, val nativeAbis: Set<String>) : ApkVerifyResult
}

/**
 * 更新包自检：**包名 → 签名 → tag 一致 → 设备兼容（minSdk/ABI）→ 版本** 都过才允许交给系统安装器。
 * tag 一致防镜像回滚：旧版包签名同样有效、版本也可能高于已装版（用户跳版时），
 * 只比「比已装新」挡不住镜像把 v2 的下载换成 v1.5 的包。单架构包（arm64/x86_64）
 * 串到错架构设备、或新版抬高 minSdk 时，签名与版本都可能全对，必须单独拦下。
 *
 * 签名一致是安全锚：更新包可能来自第三方镜像，sha256 摘要只证明「传输过程中没被改」，
 * 而签名一致才证明「这就是同一个开发者签的包」。签名不符时一律拒绝安装，引导用户改用
 * 浏览器手动下载——这同时覆盖了 F-Droid 版、beta/debug 变体、本地无 keystore 的 release 包。
 */
@Singleton
class ApkVerifier @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    fun verify(apk: File, expectedTag: String? = null): ApkVerifyResult {
        val pm = context.packageManager
        val archive = pm.getPackageArchiveInfo(apk.absolutePath, signingFlags())
            ?: return ApkVerifyResult.NotAnApk

        if (archive.packageName != context.packageName) {
            return ApkVerifyResult.PackageMismatch(archive.packageName.orEmpty())
        }

        val installed = runCatching {
            pm.getPackageInfo(context.packageName, signingFlags())
        }.getOrNull() ?: return ApkVerifyResult.NotAnApk

        // 用「包含」而非「相等」：已装 App 侧取签名轮转历史，待装包侧取本版实际签名者，
        // 开发者做过签名轮转后仍能应用内更新。
        val installedSigners = signerDigests(installed, installedSide = true)
        val archiveSigners = signerDigests(archive, installedSide = false)
        if (archiveSigners.isEmpty() || !installedSigners.containsAll(archiveSigners)) {
            return ApkVerifyResult.SignatureMismatch
        }

        if (!expectedTag.isNullOrBlank() &&
            !versionNameMatchesTag(archive.versionName, expectedTag)
        ) {
            return ApkVerifyResult.VersionMismatch(archive.versionName, expectedTag)
        }

        val minSdkVersion = archive.applicationInfo?.minSdkVersion ?: 0
        val nativeAbis = runCatching { apkNativeAbis(apk) }.getOrNull()
            ?: return ApkVerifyResult.NotAnApk
        if (!isApkDeviceCompatible(
                minSdkVersion = minSdkVersion,
                deviceSdk = android.os.Build.VERSION.SDK_INT,
                nativeAbis = nativeAbis,
                supportedAbis = android.os.Build.SUPPORTED_ABIS?.toList().orEmpty()
            )
        ) {
            return ApkVerifyResult.Incompatible(minSdkVersion, nativeAbis)
        }

        val archiveCode = PackageInfoCompat.getLongVersionCode(archive)
        val installedCode = PackageInfoCompat.getLongVersionCode(installed)
        return if (isNewerInstall(archiveCode, archive.versionName, installedCode, installed.versionName)) {
            ApkVerifyResult.Ok(archiveCode)
        } else {
            ApkVerifyResult.NotNewer(archiveCode)
        }
    }

    /**
     * API 28 起用 `GET_SIGNING_CERTIFICATES`（含签名轮转信息），26/27 只有旧字段；
     * 显式分支而不是直接传常量，避免在低版本上依赖未知标志位的行为。
     */
    private fun signingFlags(): Int =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }

    /**
     * 取签名证书的 SHA-256 摘要集合。
     *
     * API 28+ 用 [android.content.pm.SigningInfo]：已装 App 取 `signingCertificateHistory`
     * （含签名轮转的历史证书），待装包取 `apkContentsSigners`（这一版实际用什么签的）。
     * API 26/27 没有 SigningInfo，只有旧的 `signatures` 字段。
     */
    private fun signerDigests(info: PackageInfo, installedSide: Boolean): Set<String> {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            val signing = info.signingInfo ?: return emptySet()
            val signers = (if (installedSide) signing.signingCertificateHistory else signing.apkContentsSigners)
                .orEmpty()
            return signers.map { sha256(it.toByteArray()) }.toSet()
        }
        @Suppress("DEPRECATION")
        val legacy = info.signatures.orEmpty()
        return legacy.map { sha256(it.toByteArray()) }.toSet()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

/**
 * 更新包是否值得安装：versionCode 不低于已装且 versionName 严格更高，两者须一致。
 *
 * 同一 commit 上先打 rc、后打正式 tag 时两者 versionCode 相等（versionCode = git 提交数），
 * 只比 versionCode 会把「rc 升正式版」误判成不更新；反之 versionCode 高但
 * versionName 更低（镜像串包/回滚包套了高 code）也不能判更新——检查侧按
 * versionName 判新版，安装侧必须同口径。版本名缺失时无法证明更新，按不更新处理。
 */
internal fun isNewerInstall(
    archiveCode: Long,
    archiveVersionName: String?,
    installedCode: Long,
    installedVersionName: String?
): Boolean {
    if (archiveCode < installedCode) return false
    if (archiveVersionName.isNullOrBlank() || installedVersionName.isNullOrBlank()) return false
    return compareVersions(archiveVersionName, installedVersionName) > 0
}

// 从 APK 条目名提取原生库 ABI：只认 lib/<abi>/*.so，目录条目与嵌套路径不算。
internal fun apkNativeAbis(entryNames: Iterable<String>): Set<String> =
    entryNames.mapNotNull { name ->
        val parts = name.split('/')
        if (parts.size == 3 && parts[0] == "lib" && parts[1].isNotBlank() &&
            parts[2].endsWith(".so", ignoreCase = true)
        ) {
            parts[1]
        } else {
            null
        }
    }.toSet()

private fun apkNativeAbis(apk: File): Set<String> =
    java.util.zip.ZipFile(apk).use { zip ->
        apkNativeAbis(zip.entries().toList().map { it.name })
    }

/**
 * 更新包与本机是否兼容：minSdk 必须已知且不高于本机 SDK；包内带原生库时至少
 * 一个 ABI 在本机支持列表里。无原生库的包视为通用包，不因 ABI 拒绝。
 */
internal fun isApkDeviceCompatible(
    minSdkVersion: Int,
    deviceSdk: Int,
    nativeAbis: Set<String>,
    supportedAbis: List<String>
): Boolean =
    minSdkVersion in 1..deviceSdk &&
        (nativeAbis.isEmpty() || nativeAbis.any { it in supportedAbis })

// 包内版本名与 Release tag 是否同一版本：tag 去 v 前缀后与版本名语义相等
// （rc.113 与 rc113 等价，构建后缀 +hash 不计）。任一解析不出按不一致处理，
// 宁可拒绝安装也不装来路版本不明的包。
internal fun versionNameMatchesTag(versionName: String?, tag: String): Boolean {
    val expected = parseVersionTag(tag) ?: return false
    val actual = versionName?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val actualVersion = parseVersionTag(actual) ?: return false
    return compareVersions(actualVersion, expected) == 0
}
