package com.hulicode.feature.editor.presentation

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.media.MediaPlayer
import android.os.ParcelFileDescriptor
import android.widget.MediaController
import android.widget.VideoView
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
import androidx.compose.runtime.remember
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
import kotlinx.coroutines.withContext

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
    Column(modifier = modifier.fillMaxSize()) {
        Text(
            text = stringResource(
                R.string.editor_media_preview_meta,
                fileName,
                formatMediaSize(sizeBytes)
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
        )
        Box(modifier = Modifier.fillMaxSize()) {
            when (kind) {
                MediaFileKind.IMAGE -> ImagePreview(localPath)
                MediaFileKind.VIDEO -> VideoPreview(localPath)
                MediaFileKind.AUDIO -> AudioPreview(localPath)
                MediaFileKind.PDF -> PdfPreview(localPath)
            }
        }
    }
}

private fun formatMediaSize(sizeBytes: Long): String = when {
    sizeBytes >= 1024L * 1024 -> "%.1f MB".format(sizeBytes / 1024.0 / 1024.0)
    sizeBytes >= 1024L -> "%.1f KB".format(sizeBytes / 1024.0)
    else -> "$sizeBytes B"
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
            runCatching { decodeSampledBitmap(localPath, maxEdge = 4096) }.getOrNull()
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
                setMediaController(MediaController(context).also { it.setAnchorView(this) })
                setOnErrorListener { _, _, _ ->
                    failed = true
                    true
                }
                setVideoPath(localPath)
                setOnPreparedListener { it.start() }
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

    DisposableEffect(localPath) {
        val created = runCatching {
            MediaPlayer().apply {
                setDataSource(localPath)
                setOnPreparedListener {
                    durationMs = it.duration.coerceAtLeast(0)
                }
                setOnCompletionListener {
                    playing = false
                    positionMs = durationMs
                }
                setOnErrorListener { _, _, _ ->
                    failed = true
                    true
                }
                prepareAsync()
            }
        }.getOrNull()
        if (created == null) failed = true else player = created
        onDispose {
            created?.runCatching {
                stop()
                release()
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
            onClick = {
                val current = player ?: return@IconButton
                if (playing) {
                    current.pause()
                    playing = false
                } else {
                    if (durationMs > 0 && positionMs >= durationMs) current.seekTo(0)
                    current.start()
                    playing = true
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
                player?.seekTo(positionMs)
                scrubbing = false
            },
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
                                val width = 1440
                                val height = (width.toFloat() * page.height / page.width)
                                    .toInt().coerceAtLeast(1)
                                val target = Bitmap.createBitmap(
                                    width, height, Bitmap.Config.ARGB_8888
                                )
                                target.eraseColor(AndroidColor.WHITE)
                                page.render(
                                    target, null, null,
                                    PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY
                                )
                                target.asImageBitmap()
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
