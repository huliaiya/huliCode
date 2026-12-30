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
import com.hulicode.core.ui.decodeSampledBitmap
import com.hulicode.feature.editor.domain.MediaFileKind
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

private fun mediaMimeType(kind: MediaFileKind, fileName: String): String {
    val extension = fileName.substringAfterLast('.', "").lowercase()
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)?.let { return it }
    return when (kind) {
        MediaFileKind.IMAGE -> "image/*"
        MediaFileKind.VIDEO -> "video/*"
        MediaFileKind.AUDIO -> "audio/*"
        MediaFileKind.PDF -> "application/pdf"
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
    val mime = mediaMimeType(kind, fileName)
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
    val dir = File(
        File(context.cacheDir, "sent_files"),
        source.absolutePath.hashCode().toString()
    )
    if (!dir.mkdirs() && !dir.isDirectory) return null
    val target = File(dir, safeName)
    val copied = runCatching {
        source.inputStream().use { input ->
            target.outputStream().use { output ->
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
        runCatching { target.delete() }
        return null
    }
    return runCatching {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
    }.getOrNull()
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
    var failed by remember(localPath) { mutableStateOf(false) }
    var scale by remember(localPath) { mutableFloatStateOf(1f) }
    var offset by remember(localPath) { mutableStateOf(Offset.Zero) }

    LaunchedEffect(localPath) {
        val decoded = withContext(Dispatchers.IO) {
            // 最大边之外再按总像素封顶（约 16MB）：4096×4096 方图/细长图都不会整幅进内存。
            runCatching {
                decodeSampledBitmap(localPath, maxEdge = 4096, maxPixels = MAX_PREVIEW_PIXELS)
            }.getOrNull()
        }
        if (decoded == null) failed = true else bitmap = decoded
    }

    when {
        failed -> MediaError()
        bitmap == null -> Box(Modifier.fillMaxSize(), Alignment.Center) {
            CircularProgressIndicator()
        }
        else -> Image(
            bitmap = bitmap!!,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(localPath) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 8f)
                        offset = if (scale <= 1f) Offset.Zero else offset + pan
                    }
                }
                .graphicsLayer(
                    scaleX = scale,
                    scaleY = scale,
                    translationX = offset.x,
                    translationY = offset.y
                )
        )
    }
}

@Composable
private fun VideoPreview(localPath: String) {
    var failed by remember(localPath) { mutableStateOf(false) }
    if (failed) {
        MediaError()
        return
    }
    AndroidView(
        factory = { context ->
            VideoView(context).apply {
                tag = localPath
                setMediaController(MediaController(context).also { it.setAnchorView(this) })
                setOnErrorListener { _, _, _ ->
                    failed = true
                    true
                }
                setOnPreparedListener { it.start() }
                setVideoPath(localPath)
            }
        },
        update = { view ->
            // 同一组合位置换文件时停旧播新，不让上一个视频串播。
            if (view.tag != localPath) {
                view.tag = localPath
                view.stopPlayback()
                view.setOnPreparedListener { it.start() }
                view.setVideoPath(localPath)
            }
        },
        onRelease = { view ->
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
                    } else {
                        if (durationMs > 0 && positionMs >= durationMs) current.seekTo(0)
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

    LaunchedEffect(localPath, pageIndex) {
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

    if (failed) {
        MediaError()
        return
    }
    Column(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val current = bitmap
            if (current == null) {
                CircularProgressIndicator()
            } else {
                Image(
                    bitmap = current,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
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
