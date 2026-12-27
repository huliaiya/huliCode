package com.hulicode.feature.settings.data.remote

import android.content.Context
import android.net.Uri
import com.hulicode.R
import com.hulicode.core.net.addSensitiveRedirectProtection
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 把镜像 rootfs 下载到 App 私有目录 filesDir/rootfs_images/（与手动导入镜像的副本同目录），
 * 返回 file:// uri，后续由 [com.hulicode.feature.execution.domain.ContainerInstaller] 解压。
 * 协程取消时同步 cancel 底层 call，半成品文件一并清理。
 */
@Singleton
class ContainerImageDownloader @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val client by lazy {
        OkHttpClient.Builder()
            .proxyAuthenticator(com.hulicode.core.net.AppProxy.okHttpAuthenticator)
            .addSensitiveRedirectProtection()
            .followSslRedirects(false)
            .build()
    }

    suspend fun download(
        url: String,
        fileName: String,
        /**
         * 官方公布的 SHA-256；为空表示上游不提供校验和（如 Debian 的 Jenkins artifact），此时跳过校验。
         * 校验失败会删掉半成品并抛 [IOException]，避免把一个被截断/篡改的 rootfs 交给安装器解压。
         */
        expectedSha256: String? = null,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit
    ): String = withContext(Dispatchers.IO) {
        // 下载地址由目录钉扎，仍只接受 https，防调用方误传明文地址。
        if (!url.startsWith("https://")) throw IOException("container image url must be https")
        val dir = File(context.filesDir, "rootfs_images").apply { mkdirs() }
        val dest = File(dir, fileName)
        val call = client.newCall(Request.Builder().url(url).build())
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isCancelled) return
                    cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                        val body = response.body ?: throw IOException("响应体为空")
                        val total = body.contentLength()
                        if (total > MAX_DOWNLOAD_BYTES) {
                            throw IOException("container image too large")
                        }
                        val usable = runCatching { dir.usableSpace }.getOrDefault(0L)
                        if (total > 0 && usable in 1 until total + MIN_FREE_BYTES) {
                            throw IOException("not enough free space for container image")
                        }
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var read = 0L
                        // 边写盘边算摘要，不额外读一遍文件
                        val digest = MessageDigest.getInstance("SHA-256")
                        body.byteStream().use { input ->
                            dest.outputStream().use { output ->
                                while (true) {
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    read += n
                                    if (read > MAX_DOWNLOAD_BYTES) {
                                        throw IOException("container image too large")
                                    }
                                    output.write(buffer, 0, n)
                                    digest.update(buffer, 0, n)
                                    onProgress(read, total)
                                }
                            }
                        }
                        if (!expectedSha256.isNullOrBlank()) {
                            val actual = digest.digest().joinToString("") { "%02x".format(it) }
                            if (!actual.equals(expectedSha256, ignoreCase = true)) {
                                throw IOException(context.getString(R.string.container_download_checksum_failed))
                            }
                        }
                        cont.resume(Uri.fromFile(dest).toString())
                    } catch (e: Exception) {
                        dest.delete()
                        if (cont.isCancelled) return
                        cont.resumeWithException(e)
                    }
                }
            })
        }
    }

    private companion object {
        const val MAX_DOWNLOAD_BYTES = 4L * 1024 * 1024 * 1024
        const val MIN_FREE_BYTES = 256L * 1024 * 1024
    }
}
