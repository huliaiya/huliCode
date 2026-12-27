package com.hulicode.feature.settings.data.remote

import android.content.Context
import com.hulicode.R
import com.hulicode.core.net.AppProxy
import com.hulicode.core.net.FREE_GITHUB_MIRRORS
import com.hulicode.core.net.GitHubMirrorLookup
import com.hulicode.core.net.GitHubMirrorMode
import com.hulicode.core.net.addSensitiveRedirectProtection
import com.hulicode.core.net.applyGitHubMirror
import com.hulicode.core.util.compareVersions
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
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
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .proxyAuthenticator(AppProxy.okHttpAuthenticator)
            .addSensitiveRedirectProtection()
            // 更新包只走 https：禁止 https 降级 http 的重定向，防镜像/中间人换包。
            .followSslRedirects(false)
            .build()
    }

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
        // 故只直连 GitHub。配置镜像优先，其余免费镜像轮换，最后直连兜底。
        val mirrors = if (expectedSha256.isNullOrBlank()) {
            emptyList()
        } else {
            // 尊重用户镜像策略：DIRECT 只直连、CUSTOM 只用其填写的镜像，
            // 不得擅自轮换免费镜像；只有 AUTO 才轮换免费节点兜底。
            when (mirrorLookup.mode.first()) {
                GitHubMirrorMode.DIRECT -> emptyList()
                GitHubMirrorMode.CUSTOM -> listOf(mirrorLookup.mirror.first())
                GitHubMirrorMode.AUTO -> buildList {
                    add(mirrorLookup.mirror.first())
                    addAll(FREE_GITHUB_MIRRORS)
                }
            }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        }
        val candidates = apkDownloadCandidates(url, mirrors)

        val errors = mutableListOf<String>()
        for (candidate in candidates) {
            val result = runCatching {
                fetch(candidate, dest, expectedSize, expectedSha256, onProgress)
            }
            result.getOrNull()?.let { sha256 ->
                val finalDest = File(dir, safeName)
                // 先把同名旧包挪到任务子目录里再落新包：落盘失败时把旧包挪回来，
                // 不让一次失败的替换毁掉之前已下载好、还没装上的包。
                val backup = File(taskDir, "previous-$safeName")
                val hadPrevious = finalDest.exists() && finalDest.renameTo(backup)
                val moved = dest.renameTo(finalDest) ||
                    runCatching { dest.copyTo(finalDest, overwrite = true) }.isSuccess
                if (moved) {
                    taskDir.deleteRecursively()
                    return@withContext ApkDownloadResult.Success(finalDest, sha256)
                }
                runCatching { finalDest.delete() }
                if (hadPrevious) backup.renameTo(finalDest)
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
        dest: File,
        expectedSize: Long,
        expectedSha256: String?,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ): String = suspendCancellableCoroutine { cont ->
        val call = client.newCall(Request.Builder().url(url).build())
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

// 本地已下载包与远端资产的 size、sha256 是否相符（复用判定的一环，包名、签名、
// 版本自检另由 ApkVerifier 把关）。只有候选版本与目标 tag 同版时资产的 size、sha256
// 才对得上这个包，任一已知且不符即不可复用；候选比目标 tag 更新、或没有目标资产信息
// （断网时）时无从比对，靠签名自检兜底，直接放行。资产没给 size 或 sha256 时跳过该项。
internal fun reusableApkMatchesAsset(
    candidateVersion: String,
    targetTag: String?,
    fileSize: Long,
    fileSha256: String,
    expectedSize: Long,
    expectedSha256: String?
): Boolean {
    if (targetTag.isNullOrBlank()) return true
    if (compareVersions(candidateVersion, targetTag) != 0) return true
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
