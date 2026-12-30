package com.hulicode.feature.editor.presentation

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.media.MediaPlayer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.webkit.MimeTypeMap
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.core.content.FileProvider
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.ZoomableImage
import com.hulicode.core.ui.decodeSampledBitmap
import com.hulicode.feature.editor.domain.mediaMimeTypeForMagic
import com.hulicode.feature.editor.domain.MediaFileKind
import com.hulicode.feature.editor.domain.SentFileEntry
import com.hulicode.feature.editor.domain.scaledAnimatedSize
import com.hulicode.feature.editor.domain.selectSentFilesEvictions
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

/**
 * 媒体只读预览：编辑器打开图片/视频/音频/PDF 时替代文本编辑面。
 * [localPath] 已是宿主本地文件（远程模式由 copyToLocal 下载到缓存），
 * 播放/渲染全走平台组件，不引入新依赖。
 */
@Composable
internal fun MediaPreview(
    kind: MediaFileKind,
    fileName: String,
    localPath: String,
    sizeBytes: Long,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(
                    R.string.editor_media_preview_meta,
                    fileName,
                    formatMediaSize(sizeBytes)
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = Spacing.lg, vertical = Spacing.sm)
            )
            TextButton(onClick = {
                scope.launch { openMediaExternally(context, kind, fileName, localPath, share = false) }
            }) {
                Text(stringResource(R.string.editor_media_open_external))
            }
            TextButton(onClick = {
                scope.launch { openMediaExternally(context, kind, fileName, localPath, share = true) }
            }) {
                Text(stringResource(R.string.editor_media_share))
            }
        }
        Box(modifier = Modifier.fillMaxSize()) {
            // 按文件身份 key 化：切标签时旧预览整体销毁（视频停播/音频释放），
            // 不复用旧 AndroidView 继续播上一个文件。
            key(kind, localPath) {
                when (kind) {
                    MediaFileKind.IMAGE -> ImagePreview(localPath)
                    MediaFileKind.VIDEO -> VideoPreview(localPath)
                    MediaFileKind.AUDIO -> AudioPreview(localPath)
                    MediaFileKind.PDF -> PdfPreview(localPath)
                }
            }
        }
    }
}

private fun formatMediaSize(sizeBytes: Long): String = when {
    sizeBytes >= 1024L * 1024 -> "%.1f MB".format(sizeBytes / 1024.0 / 1024.0)
    sizeBytes >= 1024L -> "%.1f KB".format(sizeBytes / 1024.0)
    else -> "$sizeBytes B"
}

/** 图片/PDF 预览总像素上限：ARGB_8888 下约 16MB。 */
private const val MAX_PREVIEW_PIXELS = 4_000_000L

/** 外部打开/分享的单文件上限，与编辑器媒体预览 256MiB 口径一致。 */
private const val MAX_EXTERNAL_MEDIA_BYTES = 256L * 1024 * 1024

/** sent_files 分享缓存：7 天过期、总量 512MB、刚分享 1 小时内不淘汰。 */
private const val SENT_FILES_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
private const val SENT_FILES_QUOTA_BYTES = 512L * 1024 * 1024
private const val SENT_FILES_GRACE_MS = 60L * 60 * 1000

private fun mediaMimeType(kind: MediaFileKind, fileName: String, head: ByteArray? = null): String {
    // 真实内容优先：扩展名写错时按扩展名 MIME 外部应用打不开。
    head?.let { mediaMimeTypeForMagic(it) }?.let { return it }
    val extension = fileName.substringAfterLast('.', "").lowercase()
    // MimeTypeMap 对 mkv/heic/avif/opus 等常返回 null，先查显式表。
    EXPLICIT_MIME[extension]?.let { return it }
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)?.let { return it }
    return when (kind) {
        MediaFileKind.IMAGE -> "image/*"
        MediaFileKind.VIDEO -> "video/*"
        MediaFileKind.AUDIO -> "audio/*"
        MediaFileKind.PDF -> "application/pdf"
    }
}

private val EXPLICIT_MIME = mapOf(
    "mkv" to "video/x-matroska", "webm" to "video/webm", "mov" to "video/quicktime",
    "heic" to "image/heic", "heif" to "image/heif", "avif" to "image/avif",
    "opus" to "audio/opus", "flac" to "audio/flac", "m4a" to "audio/mp4",
    "m4b" to "audio/mp4", "jfif" to "image/jpeg", "tif" to "image/tiff",
    "tiff" to "image/tiff", "flv" to "video/x-flv", "ogv" to "video/ogg",
    "wmv" to "video/x-ms-wmv", "wma" to "audio/x-ms-wma", "aif" to "audio/aiff",
    "aiff" to "audio/aiff", "mts" to "video/mp2t", "m2ts" to "video/mp2t",
    "3g2" to "video/3gpp2"
)

/** 音频焦点：播放时申请，丢失/duck 时回调暂停，暂停/销毁时释放。 */
private class AudioFocusHelper(
    context: Context,
    private val onLoss: () -> Unit
) {
    private val audioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
    private var request: android.media.AudioFocusRequest? = null
    private val listener = android.media.AudioManager.OnAudioFocusChangeListener { change ->
        if (change == android.media.AudioManager.AUDIOFOCUS_LOSS ||
            change == android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ||
            change == android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
        ) {
            onLoss()
        }
    }

    fun request(): Boolean {
        val manager = audioManager ?: return true
        val req = android.media.AudioFocusRequest.Builder(
            android.media.AudioManager.AUDIOFOCUS_GAIN
        ).setAudioAttributes(
            android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
        ).setOnAudioFocusChangeListener(listener).build()
        request = req
        return manager.requestAudioFocus(req) ==
            android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    fun abandon() {
        val req = request ?: return
        request = null
        runCatching { audioManager?.abandonAudioFocusRequest(req) }
    }
}

/**
 * 用外部应用打开或分享当前媒体。文件不在 FileProvider 声明目录内时
 * （远程/插件缓存、外部工作区）先流式拷进 cacheDir/sent_files 再授权，
 * 拷贝按实际字节计数封顶 256MiB，不信自报大小。
 */
private suspend fun openMediaExternally(
    context: Context,
    kind: MediaFileKind,
    fileName: String,
    localPath: String,
    share: Boolean
) {
    val uri = withContext(Dispatchers.IO) {
        shareableMediaUri(context, fileName, File(localPath))
    }
    if (uri == null) {
        Toast.makeText(
            context,
            context.getString(R.string.editor_media_external_failed),
            Toast.LENGTH_SHORT
        ).show()
        return
    }
    val head = withContext(Dispatchers.IO) {
        runCatching {
            File(localPath).inputStream().use { input ->
                val buf = ByteArray(32)
                var read = 0
                while (read < buf.size) {
                    val n = input.read(buf, read, buf.size - read)
                    if (n < 0) break
                    read += n
                }
                buf.copyOf(read)
            }
        }.getOrNull()
    }
    val mime = mediaMimeType(kind, fileName, head)
    val intent = if (share) {
        Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.let { Intent.createChooser(it, null) }
    } else {
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching { context.startActivity(intent) }.onFailure {
        Toast.makeText(
            context,
            context.getString(R.string.editor_media_external_no_app),
            Toast.LENGTH_SHORT
        ).show()
    }
}

private fun shareableMediaUri(context: Context, fileName: String, source: File): Uri? {
    if (!source.isFile) return null
    runCatching {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", source)
    }.getOrNull()?.let { return it }
    val safeName = fileName.substringAfterLast('/').substringAfterLast('\\')
        .takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "media"
    val sentRoot = File(context.cacheDir, "sent_files")
    // 目录名用路径+大小+mtime 的 SHA-256 前缀：hashCode 易碰撞串文件。
    val identity = java.security.MessageDigest.getInstance("SHA-256")
        .digest(
            "${source.absolutePath}|${source.length()}|${source.lastModified()}"
                .toByteArray(Charsets.UTF_8)
        ).joinToString("") { "%02x".format(it) }.take(24)
    val dir = File(sentRoot, identity)
    if (!dir.mkdirs() && !dir.isDirectory) return null
    val target = File(dir, safeName)
    // 未变化复用缓存，不每次全量拷贝。
    if (target.isFile && target.length() == source.length() &&
        target.lastModified() >= source.lastModified()
    ) {
        // 刷新分享时间并在淘汰时保护本次目标：此前淘汰在拷贝前按 mtime
        // 执行，刚分享/正要分享的文件会被删掉（P2）。
        val now = System.currentTimeMillis()
        target.setLastModified(now)
        dir.setLastModified(now)
        pruneSentFiles(sentRoot, protectDir = dir)
        return runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
        }.getOrNull()
    }
    // 写临时文件后 rename：并发分享同一文件不互相写坏。
    val temp = File(dir, "$safeName.tmp-${System.nanoTime()}")
    val copied = runCatching {
        source.inputStream().use { input ->
            temp.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    total += read
                    if (total > MAX_EXTERNAL_MEDIA_BYTES) {
                        throw IllegalStateException("media_too_large")
                    }
                    output.write(buffer, 0, read)
                }
            }
        }
    }.isSuccess
    if (!copied) {
        runCatching { temp.delete() }
        return null
    }
    runCatching { target.delete() }
    if (!temp.renameTo(target)) {
        runCatching { temp.delete() }
        return null
    }
    // mtime 记分享时刻（仍 >= 源 mtime，复用判定不变），淘汰在拷贝后
    // 执行并保护本次目标，宽限期内刚分享的也不删（P2）。
    val sharedAt = System.currentTimeMillis()
    target.setLastModified(sharedAt)
    dir.setLastModified(sharedAt)
    pruneSentFiles(sentRoot, protectDir = dir)
    return runCatching {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
    }.getOrNull()
}

/**
 * sent_files 清理：拷贝完成后执行，7 天过期删除、总量超 512MB 按旧到新
 * 删；本次目标 [protectDir] 与宽限期内刚分享的目录永不淘汰（P2）。
 * 符号链接目录不碰，删除不跟随链接。
 */
private fun pruneSentFiles(root: File, protectDir: File) {
    runCatching {
        val dirs = root.listFiles()
            ?.filter { it.isDirectory && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
            ?: return
        val entries = dirs.map { dir ->
            SentFileEntry(
                name = dir.name,
                lastModifiedMs = dir.lastModified(),
                sizeBytes = dir.walkTopDown()
                    .onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }
                    .filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
                    .sumOf { it.length() }
            )
        }
        val evict = selectSentFilesEvictions(
            entries = entries,
            nowMs = System.currentTimeMillis(),
            protectedName = protectDir.name,
            maxAgeMs = SENT_FILES_MAX_AGE_MS,
            quotaBytes = SENT_FILES_QUOTA_BYTES,
            graceMs = SENT_FILES_GRACE_MS
        )
        dirs.filter { it.name in evict }.forEach { deleteTreeNoFollow(it) }
    }
}

/** 递归删除但不跟随符号链接：链接只删链接本身，不进目标目录。 */
private fun deleteTreeNoFollow(file: File) {
    runCatching {
        java.nio.file.Files.walkFileTree(
            file.toPath(),
            object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                override fun visitFile(
                    path: java.nio.file.Path,
                    attrs: java.nio.file.attribute.BasicFileAttributes
                ): java.nio.file.FileVisitResult {
                    runCatching { java.nio.file.Files.delete(path) }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(
                    dir: java.nio.file.Path,
                    exc: java.io.IOException?
                ): java.nio.file.FileVisitResult {
                    runCatching { java.nio.file.Files.delete(dir) }
                    return java.nio.file.FileVisitResult.CONTINUE
                }
            }
        )
    }
}

/**
 * GIF/动画 WebP 降采样解码：按最大边 4096 + 总像素封顶 setTargetSize，
 * 不再全尺寸解码（此前绕过静态图 4M 像素上限，大 GIF 打开即 OOM）。
 * OOM/解码失败返回 null，调用方回退静态首帧采样解码。
 */
private fun decodeAnimatedDrawable(
    localPath: String
): android.graphics.drawable.AnimatedImageDrawable? {
    return try {
        val source = android.graphics.ImageDecoder.createSource(File(localPath))
        val drawable = android.graphics.ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
            val target = scaledAnimatedSize(
                width = info.size.width,
                height = info.size.height,
                maxEdge = 4096,
                maxPixels = MAX_PREVIEW_PIXELS
            )
            if (target != null &&
                (target.first != info.size.width || target.second != info.size.height)
            ) {
                decoder.setTargetSize(target.first, target.second)
            }
        }
        drawable as? android.graphics.drawable.AnimatedImageDrawable
    } catch (e: OutOfMemoryError) {
        // runCatching 不捕 Error：显式接住 OOM，回退静态首帧。
        null
    } catch (e: Exception) {
        null
    }
}

@Composable
private fun MediaError() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            text = stringResource(R.string.editor_media_preview_failed),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ImagePreview(localPath: String) {
    var bitmap by remember(localPath) { mutableStateOf<ImageBitmap?>(null) }
    var animated by remember(localPath) {
        mutableStateOf<android.graphics.drawable.AnimatedImageDrawable?>(null)
    }
    var failed by remember(localPath) { mutableStateOf(false) }
    val context = LocalContext.current

    LaunchedEffect(localPath) {
        // GIF/动画 WebP 用 ImageDecoder 播放（API 28+），此前只显示首帧。
        val ext = localPath.substringAfterLast('.', "").lowercase()
        if ((ext == "gif" || ext == "webp") &&
            android.os.Build.VERSION.SDK_INT >= 28
        ) {
            val drawable = withContext(Dispatchers.IO) {
                decodeAnimatedDrawable(localPath)
            }
            if (drawable != null) {
                animated = drawable
                return@LaunchedEffect
            }
        }
        val decoded = withContext(Dispatchers.IO) {
            runCatching {
                decodeSampledBitmap(localPath, maxEdge = 4096, maxPixels = MAX_PREVIEW_PIXELS)
            }.getOrNull()
        }
        if (decoded == null) failed = true else bitmap = decoded
    }

    when {
        failed -> MediaError()
        animated != null -> AndroidView(
            factory = { ctx ->
                android.widget.ImageView(ctx).apply {
                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                    setImageDrawable(animated)
                    animated?.start()
                }
            },
            update = { view ->
                if (view.drawable !== animated) {
                    view.setImageDrawable(animated)
                    animated?.start()
                }
            },
            onRelease = { animated?.stop() },
            modifier = Modifier.fillMaxSize()
        )
        bitmap == null -> Box(Modifier.fillMaxSize(), Alignment.Center) {
            CircularProgressIndicator()
        }
        // 复用查看器缩放（夹取/双击/锚点），此前手势可把图拖丢。
        else -> ZoomableImage(
            bitmap = bitmap!!,
            contentDescription = null,
            onTap = {},
            modifier = Modifier.fillMaxSize()
        )
    }
}

@Composable
private fun VideoPreview(localPath: String) {
    var failed by remember(localPath) { mutableStateOf(false) }
    val context = LocalContext.current
    var videoView by remember(localPath) { mutableStateOf<VideoView?>(null) }
    val focusHelper = remember(localPath) {
        AudioFocusHelper(context) { runCatching { videoView?.pause() } }
    }
    DisposableEffect(localPath) {
        onDispose { focusHelper.abandon() }
    }
    if (failed) {
        MediaError()
        return
    }
    AndroidView(
        factory = { context ->
            VideoView(context).apply {
                videoView = this
                tag = localPath
                setMediaController(MediaController(context).also { it.setAnchorView(this) })
                setOnErrorListener { _, _, _ ->
                    failed = true
                    true
                }
                setOnPreparedListener { focusHelper.request(); it.start() }
                setVideoPath(localPath)
            }
        },
        update = { view ->
            // 同一组合位置换文件时停旧播新，不让上一个视频串播。
            if (view.tag != localPath) {
                view.tag = localPath
                view.stopPlayback()
                view.setOnPreparedListener { focusHelper.request(); it.start() }
                view.setVideoPath(localPath)
            }
        },
        onRelease = { view ->
            focusHelper.abandon()
            view.stopPlayback()
        },
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    )
}

@Composable
private fun AudioPreview(localPath: String) {
    var player by remember(localPath) { mutableStateOf<MediaPlayer?>(null) }
    var playing by remember(localPath) { mutableStateOf(false) }
    var positionMs by remember(localPath) { mutableIntStateOf(0) }
    var durationMs by remember(localPath) { mutableIntStateOf(0) }
    var failed by remember(localPath) { mutableStateOf(false) }
    var scrubbing by remember(localPath) { mutableStateOf(false) }
    // prepareAsync 完成前 MediaPlayer 处于 Preparing，start/pause/seek 都会抛
    // IllegalStateException；未就绪时禁用播放与拖动。
    var prepared by remember(localPath) { mutableStateOf(false) }
    val context = LocalContext.current
    val focusHelper = remember(localPath) {
        AudioFocusHelper(context) {
            // 焦点丢失/耳机拔出等：暂停并同步 UI 状态。
            runCatching { player?.pause() }
            playing = false
        }
    }

    DisposableEffect(localPath) {
        val created = runCatching {
            MediaPlayer().apply {
                setDataSource(localPath)
                setOnPreparedListener {
                    durationMs = it.duration.coerceAtLeast(0)
                    prepared = true
                }
                setOnCompletionListener {
                    playing = false
                    positionMs = durationMs
                    focusHelper.abandon()
                }
                setOnErrorListener { _, _, _ ->
                    playing = false
                    prepared = false
                    failed = true
                    true
                }
                prepareAsync()
            }
        }.getOrNull()
        if (created == null) failed = true else player = created
        onDispose {
            // stop 在 Preparing/Error 状态会抛错，绝不能因此跳过 release 泄漏播放器。
            if (created != null) {
                runCatching { created.stop() }
                runCatching { created.release() }
            }
            player = null
            focusHelper.abandon()
        }
    }

    LaunchedEffect(playing, scrubbing) {
        while (playing && !scrubbing) {
            positionMs = player?.runCatching { currentPosition }?.getOrNull() ?: positionMs
            delay(250)
        }
    }

    if (failed) {
        MediaError()
        return
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(Spacing.lg),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        IconButton(
            enabled = prepared,
            onClick = {
                val current = player ?: return@IconButton
                if (!prepared) return@IconButton
                runCatching {
                    if (playing) {
                        current.pause()
                        playing = false
                        focusHelper.abandon()
                    } else {
                        if (durationMs > 0 && positionMs >= durationMs) current.seekTo(0)
                        focusHelper.request()
                        current.start()
                        playing = true
                    }
                }.onFailure {
                    playing = false
                    failed = true
                }
            }
        ) {
            Icon(
                imageVector = if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                contentDescription = stringResource(
                    if (playing) R.string.editor_media_pause else R.string.editor_media_play
                )
            )
        }
        Slider(
            value = if (durationMs > 0) positionMs.toFloat() / durationMs else 0f,
            onValueChange = { fraction ->
                scrubbing = true
                positionMs = (fraction * durationMs).toInt()
            },
            onValueChangeFinished = {
                if (prepared) runCatching { player?.seekTo(positionMs) }
                scrubbing = false
            },
            enabled = prepared,
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            text = "${formatMediaTime(positionMs)} / ${formatMediaTime(durationMs)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

private fun formatMediaTime(ms: Int): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}

/**
 * 按宽/高/总像素三重上限渲染 PDF 页：细长页（宽小高极大）此前按固定宽
 * 1440 等比放大高度，位图可达数亿像素直接 OOM。OOM 时再降一档重试，
 * 不把 Error 抛穿组合。
 */
private fun renderPdfPageBounded(page: PdfRenderer.Page): ImageBitmap? {
    if (page.width <= 0 || page.height <= 0) return null
    val maxWidth = 1440.0
    val maxHeight = 2048.0
    var scale = minOf(
        maxWidth / page.width,
        maxHeight / page.height,
        sqrt(MAX_PREVIEW_PIXELS.toDouble() / (page.width.toDouble() * page.height))
    )
    repeat(3) {
        var width = (page.width * scale).toInt().coerceIn(1, maxWidth.toInt())
        var height = (page.height * scale).toInt().coerceIn(1, maxHeight.toInt())
        // 取整后仍可能略超总像素，再等比收一档。
        while (width.toLong() * height > MAX_PREVIEW_PIXELS && (width > 1 || height > 1)) {
            width = (width * 0.9).toInt().coerceAtLeast(1)
            height = (height * 0.9).toInt().coerceAtLeast(1)
        }
        try {
            val target = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            target.eraseColor(AndroidColor.WHITE)
            page.render(
                target, null, null,
                PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY
            )
            return target.asImageBitmap()
        } catch (e: OutOfMemoryError) {
            scale *= 0.5
        }
    }
    return null
}

@Composable
private fun PdfPreview(localPath: String) {
    var pageCount by remember(localPath) { mutableIntStateOf(0) }
    var pageIndex by remember(localPath) { mutableIntStateOf(0) }
    var bitmap by remember(localPath) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(localPath) { mutableStateOf(false) }
    var retryTick by remember(localPath) { mutableIntStateOf(0) }

    LaunchedEffect(localPath, pageIndex, retryTick) {
        // 翻页先清旧页位图：此前旧页图配新页码标签，失败还粘滞。
        bitmap = null
        failed = false
        val rendered = withContext(Dispatchers.IO) {
            runCatching {
                ParcelFileDescriptor.open(File(localPath), ParcelFileDescriptor.MODE_READ_ONLY)
                    .use { descriptor ->
                        PdfRenderer(descriptor).use { renderer ->
                            pageCount = renderer.pageCount
                            val index = pageIndex.coerceIn(0, (renderer.pageCount - 1).coerceAtLeast(0))
                            renderer.openPage(index).use { page ->
                                renderPdfPageBounded(page)
                            }
                        }
                    }
            }.getOrNull()
        }
        if (rendered == null) failed = true else bitmap = rendered
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val current = bitmap
            when {
                failed -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = stringResource(R.string.editor_media_preview_failed),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(onClick = { retryTick++ }) {
                        Text(stringResource(R.string.editor_media_retry))
                    }
                }
                current == null -> CircularProgressIndicator()
                else -> ZoomableImage(
                    bitmap = current,
                    contentDescription = null,
                    onTap = {},
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(
                onClick = { if (pageIndex > 0) pageIndex-- },
                enabled = pageIndex > 0
            ) {
                Text(stringResource(R.string.editor_media_prev_page))
            }
            Text(
                text = stringResource(
                    R.string.editor_media_page_of,
                    pageIndex + 1,
                    pageCount.coerceAtLeast(1)
                ),
                style = MaterialTheme.typography.bodySmall
            )
            TextButton(
                onClick = { if (pageIndex < pageCount - 1) pageIndex++ },
                enabled = pageIndex < pageCount - 1
            ) {
                Text(stringResource(R.string.editor_media_next_page))
            }
        }
    }
}
