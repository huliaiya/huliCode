package com.hulicode.feature.settings.data.remote

import android.content.Context
import com.hulicode.R
import com.hulicode.core.net.AppProxy
import com.hulicode.core.net.GitHubMirrorLookup
import com.hulicode.core.net.GitHubMirrorMode
import com.hulicode.core.net.addSensitiveRedirectProtection
import com.hulicode.core.net.applyGitHubMirror
import com.hulicode.core.util.compareVersions
import com.hulicode.core.util.runCatchingNonFatal
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** 更新包下载结果。 */
sealed interface ApkDownloadResult {
    /** 下载完成且（若有摘要）校验通过；[file] 已落在 cacheDir，可直接交给安装器。 */
    data class Success(val file: File, val sha256: String) : ApkDownloadResult

    /** 镜像与直连都失败，[message] 为最后一次失败原因。 */
    data class Failure(val message: String) : ApkDownloadResult
}

/**
 * 更新包下载：偏好设置里配置了 GitHub 加速镜像时先走镜像，失败自动回退直连 GitHub 重试一次。
 *
 * 与 [UpdateCheckService] 一样必须挂 [AppProxy.okHttpAuthenticator]——OkHttp 默认不响应代理的
 * 407 质询，漏挂会让配了代理的用户下载必然失败（检测却正常，现象很迷惑）。
 *
 * 文件落 `cacheDir/update/`（`file_paths.xml` 已声明 cache-path，可直接 FileProvider 授权）；
 * 边下边算 sha256。下载在独立子目录里进行，全部校验通过才替换同名旧包：失败或取消只删
 * 本次半成品，已下载但尚未成功安装的包原样保留，供下次检查更新直接复用、不重下。
 */
@Singleton
class ApkDownloader @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val mirrorLookup: GitHubMirrorLookup
) {
    private val client by lazy { buildClient(direct = false) }

    /** 真直连客户端：镜像与代理路线都用不了时绕开全局代理直连 GitHub。 */
    private val directClient by lazy { buildClient(direct = true) }

    private fun buildClient(direct: Boolean): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .apply { if (direct) proxy(Proxy.NO_PROXY) }
        .proxyAuthenticator(AppProxy.okHttpAuthenticator)
        .addSensitiveRedirectProtection()
        // 更新包只走 https：禁止 https 降级 http 的重定向，防镜像/中间人换包。
        .followSslRedirects(false)
        .build()

    /**
     * 下载 [url] 指向的更新包。偏好设置里的镜像非空且合法时先试镜像，再回退直连。
     *
     * [expectedSize] / [expectedSha256] 任一不符都视为该地址失败（继续换下一个地址），
     * 因为镜像返回 HTML 错误页或半截文件时 HTTP 状态码可能仍是 200。
     */
    suspend fun download(
        url: String,
        fileName: String,
        expectedSize: Long,
        expectedSha256: String?,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ): ApkDownloadResult = withContext(Dispatchers.IO) {
        // 文件名只取末段并限定字符：tag 来自远端 JSON，含 ../ 时不能写出 update 目录。
        val safeName = sanitizeApkFileName(fileName)
            ?: return@withContext ApkDownloadResult.Failure(
                context.getString(R.string.about_update_download_failed)
            )
        if (!url.startsWith("https://", ignoreCase = true)) {
            return@withContext ApkDownloadResult.Failure(
                context.getString(R.string.about_update_download_failed)
            )
        }
        val dir = File(context.cacheDir, UPDATE_DIR).apply { mkdirs() }
        val taskDir = File(dir, java.util.UUID.randomUUID().toString()).apply { mkdirs() }
        val dest = File(taskDir, safeName)

        // 有 sha256 摘要时才允许走镜像（镜像换包会被摘要拦下，失败回退直连）；
        // 无摘要时镜像返回旧版/异版签名包只能靠版本自检兜底，风险不值得，
        // 故只直连 GitHub。更新专用代理自动测速排名（AUTO 只试测通的免费节点、
        // CUSTOM 只试用户镜像、DIRECT 不试镜像）；镜像都用不了时先经全局代理
        // 直连，最后真直连（绕开全局代理）兜底。
        val mirrors = if (expectedSha256.isNullOrBlank()) {
            emptyList()
        } else {
            runCatchingNonFatal { mirrorLookup.rankedUpdateMirrors() }.getOrDefault(emptyList())
        }
        // 按用户所选路由：PROXY 只经当前代理、DIRECT 只真直连，均不被自动测速/兜底改道；
        // AUTO/CUSTOM 保持镜像→代理直连→真直连的既有兜底链。
        val mode = runCatchingNonFatal { mirrorLookup.mode.first() }.getOrDefault(GitHubMirrorMode.AUTO)
        val candidates = when (mode) {
            GitHubMirrorMode.PROXY -> listOf(url to client)
            GitHubMirrorMode.DIRECT -> listOf(url to directClient)
            GitHubMirrorMode.AUTO, GitHubMirrorMode.CUSTOM ->
                apkDownloadCandidates(url, mirrors).map { it to client } + (url to directClient)
        }

        val errors = mutableListOf<String>()
        for ((candidate, candidateClient) in candidates) {
            val result = runCatching {
                fetch(candidate, candidateClient, dest, expectedSize, expectedSha256, onProgress)
            }
            result.getOrNull()?.let { sha256 ->
                val finalDest = File(dir, safeName)
                // 新包先落同目录临时文件并复核 sha，再原子 rename 替换同名旧包；
                // 原子替换不可用时走备份/恢复。任一步失败都不删旧包——之前已下载好、
                // 还没装上的包不能被一次失败的替换毁掉（见 replaceDownloadedApkAtomically）。
                if (replaceDownloadedApkAtomically(dest, finalDest, sha256)) {
                    taskDir.deleteRecursively()
                    return@withContext ApkDownloadResult.Success(finalDest, sha256)
                }
                errors += context.getString(R.string.about_update_download_failed)
                dest.delete()
                // 落盘失败换下一个地址也无济于事，但保留旧包后继续走统一的失败出口
                taskDir.deleteRecursively()
                return@withContext ApkDownloadResult.Failure(
                    context.getString(
                        R.string.about_update_download_all_failed,
                        candidates.size,
                        errors.distinct().joinToString("；")
                    )
                )
            }
            if (result.exceptionOrNull() is kotlinx.coroutines.CancellationException) {
                taskDir.deleteRecursively()
                throw result.exceptionOrNull()!!
            }
            errors += result.exceptionOrNull()?.message.orEmpty()
                .ifBlank { context.getString(R.string.about_update_download_failed) }
            dest.delete()
        }
        taskDir.deleteRecursively()
        ApkDownloadResult.Failure(
            context.getString(
                R.string.about_update_download_all_failed,
                candidates.size,
                errors.distinct().joinToString("；")
            )
        )
    }

    /** 单地址下载：返回实际文件的 sha256，任一步不符直接抛异常（由调用方换下一个地址）。 */
    private suspend fun fetch(
        url: String,
        fetchClient: OkHttpClient,
        dest: File,
        expectedSize: Long,
        expectedSha256: String?,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ): String = suspendCancellableCoroutine { cont ->
        val call = fetchClient.newCall(Request.Builder().url(url).build())
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isCancelled) return
                cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    val body = response.body ?: throw IOException(context.getString(R.string.update_error_empty_body))
                    // 流式上限：已知大小时以它为界，未知（Atom 回退）时用绝对上限，
                    // 边下边判，超限立即断开，防异常镜像用无限流填满磁盘。
                    val cap = apkDownloadCapBytes(expectedSize)
                    if (body.contentLength() > cap) {
                        throw IOException(context.getString(R.string.update_error_size_mismatch, body.contentLength(), cap))
                    }
                    if (expectedSize > 0 && dest.parentFile?.usableSpace?.let { it in 1 until cap } == true) {
                        throw IOException(context.getString(R.string.about_update_download_failed))
                    }
                    // 镜像可能不给 Content-Length，退回 API 报的大小用于进度显示
                    val total = body.contentLength().takeIf { it > 0 } ?: expectedSize
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var read = 0L
                    var lastNotify = 0L
                    body.byteStream().use { input ->
                        dest.outputStream().use { output ->
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                read += n
                                if (read > cap) {
                                    throw IOException(
                                        context.getString(R.string.update_error_size_mismatch, read, cap)
                                    )
                                }
                                output.write(buffer, 0, n)
                                digest.update(buffer, 0, n)
                                // 节流：大文件逐块回调会把进度状态刷成重组风暴
                                val now = System.currentTimeMillis()
                                if (now - lastNotify >= PROGRESS_INTERVAL_MS) {
                                    lastNotify = now
                                    onProgress(read, total)
                                }
                            }
                        }
                    }
                    onProgress(read, total)
                    if (expectedSize > 0 && read != expectedSize) {
                        throw IOException(context.getString(R.string.update_error_size_mismatch, read, expectedSize))
                    }
                    val sha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!expectedSha256.isNullOrBlank() && !sha.equals(expectedSha256, ignoreCase = true)) {
                        throw IOException(context.getString(R.string.update_error_digest_mismatch))
                    }
                    cont.resume(sha)
                } catch (e: Exception) {
                    dest.delete()
                    if (cont.isCancelled) return
                    cont.resumeWithException(e)
                }
            }
        })
    }

    private companion object {
        const val UPDATE_DIR = "update"
        const val CONNECT_TIMEOUT_SECONDS = 15L
        const val READ_TIMEOUT_SECONDS = 30L
        const val PROGRESS_INTERVAL_MS = 100L
    }
}

// 更新包绝对上限：当前包约 20MB，256MB 足够多年增长，又能挡住无限流填盘。
internal const val MAX_APK_BYTES: Long = 256L * 1024 * 1024

// 本次下载的流式上限：API 报了大小就以它为界（多一字节即异常），没报用绝对上限。
internal fun apkDownloadCapBytes(expectedSize: Long): Long =
    if (expectedSize > 0) minOf(expectedSize, MAX_APK_BYTES) else MAX_APK_BYTES

// 候选地址：镜像改写在前、直连兜底；调用方在无摘要时传空镜像表即只直连。
internal fun apkDownloadCandidates(url: String, mirrors: List<String>): List<String> = buildList {
    mirrors.forEach { mirror ->
        applyGitHubMirror(url, mirror).takeIf { it != url && it !in this }?.let(::add)
    }
    add(url)
}

// 本地已下载包与远端目标是否相符（复用判定的一环，包名、签名、版本自检另由
// ApkVerifier 把关）。远端已给出目标 tag 时只复用同 tag 的包：本地更高版本可能
// 来自另一个通道或已被远端撤下，不能越过目标 tag 硬装；同 tag 时资产的 size、
// sha256 任一已知且不符即不可复用，资产没给则跳过该项。没有目标 tag（断网时）
// 才放行高于当前版本的本地包，靠签名/兼容自检兜底。
internal fun reusableApkMatchesAsset(
    candidateVersion: String,
    targetTag: String?,
    fileSize: Long,
    fileSha256: String,
    expectedSize: Long,
    expectedSha256: String?
): Boolean {
    if (targetTag.isNullOrBlank()) return true
    if (compareVersions(candidateVersion, targetTag) != 0) return false
    if (expectedSize > 0 && fileSize != expectedSize) return false
    if (!expectedSha256.isNullOrBlank() &&
        !fileSha256.equals(expectedSha256, ignoreCase = true)
    ) {
        return false
    }
    return true
}

// 文件名清洗：只留末段、限定安全字符且必须以 .apk 结尾，非法返回 null。
internal fun sanitizeApkFileName(fileName: String): String? {
    val base = fileName.substringAfterLast('/').substringAfterLast('\\').trim()
    if (!base.endsWith(".apk", ignoreCase = true)) return null
    if (base.length > 128) return null
    return base.takeIf { name -> name.all { it.isLetterOrDigit() || it in "._-+" } && !name.startsWith(".") }
}

// ── 安装失败标记 ──
// 包已确认装不上（自检不过、没有安装程序、安装前复检失败）时在同目录留一个
// 带 sha256 的标记：复用判定命中同 sha 即排除，点重试会重新下载而不是拿同一
// 个坏包反复装。重新下载成功替换后标记清除；sha 对不上（包已被换过）不排除。
internal fun apkInstallFailureMarker(apk: File): File =
    File(apk.parentFile, ".${apk.name}.install-failed")

internal fun markApkInstallFailed(apk: File, sha256: String): Boolean = runCatching {
    val marker = apkInstallFailureMarker(apk)
    marker.parentFile?.mkdirs()
    marker.writeText(sha256.trim().lowercase())
    true
}.getOrDefault(false)

internal fun isApkInstallFailed(apk: File, sha256: String): Boolean {
    val marker = apkInstallFailureMarker(apk)
    if (!marker.isFile) return false
    // sha 未知时保守排除：宁可重下，也不要再装一个已标记失败的包。
    if (sha256.isBlank()) return true
    val marked = runCatching { marker.readText().trim() }.getOrNull() ?: return true
    return marked.isBlank() || marked.equals(sha256, ignoreCase = true)
}

internal fun clearApkInstallFailure(apk: File) {
    runCatching { apkInstallFailureMarker(apk).delete() }
}

internal fun sha256OfFile(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private fun atomicMoveFile(source: File, dest: File): Boolean = runCatching {
    java.nio.file.Files.move(
        source.toPath(),
        dest.toPath(),
        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
        java.nio.file.StandardCopyOption.REPLACE_EXISTING
    )
    true
}.getOrDefault(false)

private fun fileMatches(file: File, expectedSize: Long, expectedSha256: String?): Boolean =
    file.isFile && file.length() == expectedSize &&
        (expectedSha256.isNullOrBlank() ||
            runCatching { sha256OfFile(file) }.getOrNull()
                ?.equals(expectedSha256, ignoreCase = true) == true)

/**
 * 把下载好的 [downloaded] 替换到 [finalDest]，失败时绝不毁掉同名旧包。
 *
 * 先复制到同目录临时文件并复核大小/sha，再原子 rename 覆盖旧包（rename 本身
 * 要么全成要么不动旧包）；原子移动不可用时退回备份舞步：旧包先挪到同目录
 * 备份、临时文件落位，落位失败就把备份恢复回来（rename 不行再复制恢复），
 * 恢复也失败时备份留在更新目录里不删，供人工/后续清理找回。替换成功后清除
 * 该包的安装失败标记，让新包可以正常复用。
 *
 * [atomicMove]/[plainMove] 可注入以便单测各失败分支。
 */
internal fun replaceDownloadedApkAtomically(
    downloaded: File,
    finalDest: File,
    expectedSha256: String? = null,
    atomicMove: (File, File) -> Boolean = ::atomicMoveFile,
    plainMove: (File, File) -> Boolean = { source, dest -> source.renameTo(dest) }
): Boolean {
    if (!downloaded.isFile || downloaded.length() <= 0L) return false
    val dir = finalDest.parentFile ?: return false
    if (!dir.exists() && !dir.mkdirs()) return false
    val expectedSize = downloaded.length()
    val temp = File(dir, ".${finalDest.name}.${java.util.UUID.randomUUID()}.tmp")
    val copied = runCatching {
        downloaded.inputStream().use { input ->
            java.io.FileOutputStream(temp).use { output ->
                input.copyTo(output)
                output.channel.force(true)
            }
        }
        true
    }.getOrDefault(false)
    if (!copied || !fileMatches(temp, expectedSize, expectedSha256)) {
        runCatching { temp.delete() }
        return false
    }

    if (runCatching { atomicMove(temp, finalDest) }.getOrDefault(false) &&
        fileMatches(finalDest, expectedSize, expectedSha256)
    ) {
        runCatching { temp.delete() }
        clearApkInstallFailure(finalDest)
        return true
    }
    // 原子移动报失败但其实已落位（极少数实现抛错前已完成 rename）：复核通过即算成功。
    if (!temp.exists() && fileMatches(finalDest, expectedSize, expectedSha256)) {
        clearApkInstallFailure(finalDest)
        return true
    }
    if (!temp.isFile) return false

    // 备份舞步：旧包先挪开，临时文件落位；任一步失败都把旧包恢复回原位。
    val backup = if (finalDest.exists()) {
        File(dir, ".${finalDest.name}.${java.util.UUID.randomUUID()}.bak").also { candidate ->
            if (!runCatching { plainMove(finalDest, candidate) }.getOrDefault(false)) {
                runCatching { temp.delete() }
                return false
            }
        }
    } else {
        null
    }
    if (runCatching { plainMove(temp, finalDest) }.getOrDefault(false) &&
        fileMatches(finalDest, expectedSize, expectedSha256)
    ) {
        backup?.let { runCatching { it.delete() } }
        clearApkInstallFailure(finalDest)
        return true
    }
    // 落位失败：finalDest 处若有文件，只可能是本次半成品（旧包已挪到备份），删掉再恢复。
    if (backup != null) {
        runCatching { finalDest.delete() }
        val restored = runCatching { plainMove(backup, finalDest) }.getOrDefault(false) ||
            run {
                val restoreTemp =
                    File(dir, ".${finalDest.name}.${java.util.UUID.randomUUID()}.restore")
                val ok = runCatching {
                    backup.copyTo(restoreTemp, overwrite = true)
                    plainMove(restoreTemp, finalDest)
                }.getOrDefault(false)
                if (!ok) runCatching { restoreTemp.delete() }
                ok
            }
        if (restored) {
            runCatching { backup.delete() }
        }
        // 恢复也失败时备份留在更新目录（不在任务子目录里），不随失败清理被删。
    }
    runCatching { temp.delete() }
    return false
}
