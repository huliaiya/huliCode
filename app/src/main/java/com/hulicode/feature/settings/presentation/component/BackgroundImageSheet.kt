package com.hulicode.feature.settings.presentation.component

import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import com.hulicode.core.ui.AppPrimaryButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import com.hulicode.core.ui.AppSecondaryButton
import com.hulicode.core.ui.AppSlider
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.feature.settings.data.repository.BackgroundSettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 按目标尺寸采样解码背景图（inSampleSize 2 的幂缩放，控制峰值内存），失败返回 null。
 * 全局背景层与设置弹窗缩略图共用。
 */
internal fun decodeBackgroundBitmap(path: String, maxWidth: Int, maxHeight: Int): ImageBitmap? {
    // 解码结果不得超过目标尺寸：此前按 2 倍边长采样，全屏背景常驻最高约 41MB，
    // 256MB memoryClass 机型上直接把堆顶满。背景层还要叠透明度/玻璃模糊，
    // 采样到目标尺寸以内画质足够。OOM 是 Error，runCatching 抓不到，须显式降采样重试。
    if (isVideoBackground(path)) return decodeVideoFrame(path, maxWidth, maxHeight)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    // inJustDecodeBounds 模式 decodeFile 必然返回 null bitmap，尺寸只写进
    // bounds。此前把返回值当成败判据（getOrNull() ?: return null），
    // 任何壁纸都在这里被判失败：选图成功、文件在、百分比对，
    // 预览与整页永远无图（rc.37 真机红字解码失败的真正根因）。
    try {
        BitmapFactory.decodeFile(path, bounds)
    } catch (e: Exception) {
        com.hulicode.core.util.FileLogger.w(
            "BackgroundImage", "bounds decode failed: ${e.javaClass.simpleName}: ${e.message}"
        )
    }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
        return decodeWithImageDecoder(path, maxWidth, maxHeight)
    }
    var sample = 1
    while (bounds.outWidth / sample > maxWidth || bounds.outHeight / sample > maxHeight) {
        sample *= 2
    }
    // OOM 降采样重试给足档位（sample 最高再翻 16 倍）：堆压力下首档
    // 解码失败就放弃会让背景图整页消失且无重试入口，宁可更糊也要画出来。
    for (attempt in 0 until 5) {
        try {
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeFile(path, opts)
            if (decoded != null) return decoded.asImageBitmap()
            // bounds 能过、全量解码返回 null 的图（CMYK/渐进 JPEG 等）
            // 此前直接放弃：选图 toast 成功、弹窗状态行有文件大小，
            // 但预览与整页背景永远不画（rc.36 真机）。落到下方
            return decodeWithImageDecoder(path, maxWidth, maxHeight)
        } catch (e: OutOfMemoryError) {
            sample *= 2
        } catch (e: Exception) {
            com.hulicode.core.util.FileLogger.w(
                "BackgroundImage", "decode failed: ${e.javaClass.simpleName}: ${e.message}"
            )
            return decodeWithImageDecoder(path, maxWidth, maxHeight)
        }
    }
    return decodeWithImageDecoder(path, maxWidth, maxHeight)
}

/** ImageDecoder 兜底解码（API 28+），失败日志带异常类型。 */
internal fun decodeWithImageDecoder(path: String, maxWidth: Int, maxHeight: Int): ImageBitmap? {
    if (Build.VERSION.SDK_INT < 28) return null
    return try {
        val bitmap = ImageDecoder.decodeBitmap(
            ImageDecoder.createSource(java.io.File(path))
        ) { decoder, info, _ ->
            val scale = minOf(
                maxWidth.toFloat() / info.size.width.coerceAtLeast(1),
                maxHeight.toFloat() / info.size.height.coerceAtLeast(1),
                1f
            )
            if (scale < 1f) {
                decoder.setTargetSize(
                    (info.size.width * scale).toInt().coerceAtLeast(1),
                    (info.size.height * scale).toInt().coerceAtLeast(1)
                )
            }
        }
        bitmap.asImageBitmap()
    } catch (e: Exception) {
        com.hulicode.core.util.FileLogger.w(
            "BackgroundImage", "ImageDecoder failed: ${e.javaClass.simpleName}: ${e.message}"
        )
        null
    } catch (e: OutOfMemoryError) {
        com.hulicode.core.util.FileLogger.w("BackgroundImage", "ImageDecoder OOM")
        null
    }
}

private val VIDEO_EXTENSIONS = setOf("mp4", "webm", "mov", "m4v", "3gp", "mkv")
private val ANIMATED_EXTENSIONS = setOf("gif", "webp")

/** 背景文件是否为视频（按落盘扩展名判定，选图时已按 MIME 规范化扩展名）。 */
internal fun isVideoBackground(path: String?): Boolean =
    path?.substringAfterLast('.', "")?.lowercase() in VIDEO_EXTENSIONS

/** 背景文件是否可能为动图（gif/动态 webp，实际动画由解码 drawable 判定）。 */
internal fun isAnimatedBackground(path: String?): Boolean =
    path?.substringAfterLast('.', "")?.lowercase() in ANIMATED_EXTENSIONS

/** 视频壁纸抽一帧供玻璃折射采样与弹窗预览；主背景层真播放，不用静态帧。 */
internal fun decodeVideoFrame(path: String, maxWidth: Int, maxHeight: Int): ImageBitmap? {
    val retriever = android.media.MediaMetadataRetriever()
    return try {
        retriever.setDataSource(path)
        val frame = if (android.os.Build.VERSION.SDK_INT >= 27) {
            retriever.getScaledFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxWidth, maxHeight)
        } else retriever.getFrameAtTime(0)
        frame ?: return null
        val scale = minOf(
            maxWidth.toFloat() / frame.width.coerceAtLeast(1),
            maxHeight.toFloat() / frame.height.coerceAtLeast(1),
            1f
        )
        val scaled = if (scale < 1f) {
            android.graphics.Bitmap.createScaledBitmap(
                frame,
                (frame.width * scale).toInt().coerceAtLeast(1),
                (frame.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else frame
        val result = scaled.asImageBitmap()
        if (scaled !== frame) runCatching { frame.recycle() }
        result
    } catch (e: OutOfMemoryError) {
        null
    } catch (e: Exception) {
        com.hulicode.core.util.FileLogger.w(
            "BackgroundImage", "video frame failed: ${e.javaClass.simpleName}: ${e.message}"
        )
        null
    } finally {
        runCatching { retriever.release() }
    }
}

/**
 * 自定义背景图设置弹窗：缩略图预览 + 透明度滑块 + 选图/移除。
 *
 * @param imagePath 当前背景图路径，null 表示未设置。
 * @param alpha 当前透明度（0.05~1.0）。
 * @param onPickImage 用户选定图片后回调。
 * @param onAlphaChange 透明度变化回调（写 DataStore，全局背景随之变化；落盘节流在 ViewModel 侧）。
 * @param onRemove 移除背景回调。
 * @param onDismiss 关闭弹窗。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BackgroundImageSheet(
    imagePath: String?,
    alpha: Float,
    onPickImage: (Uri) -> Unit,
    onAlphaChange: (Float) -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState()
    val context = LocalContext.current
    // OpenDocument 放开多格式图片与视频：相册选择器会过滤 bmp/avif/视频等。
    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) onPickImage(uri) }

    // 缩略图预览：按屏幕宽度采样，避免大图全量解码
    val previewBitmap by produceState<ImageBitmap?>(initialValue = null, imagePath) {
        value = imagePath?.let { path ->
            withContext(Dispatchers.IO) {
                decodeBackgroundBitmap(path, 512, 512)
            }
        }
    }

    // 滑块位置由本地状态驱动：直接绑外部 alpha 会让每次拖动都走「写 DataStore → 回读 → 整个设置页重组」
    // 的往返，滑块因此跟不上手指。弹窗每次打开都重建，初值取当前设置即可。
    // 按 imagePath 重建：选新图会把过低不透明度抬到默认档，滑块
    // 须跟着新 alpha 显示，不能停在旧百分比。拖动中 imagePath
    // 不变，不会与手指打架。
    var sliderPercent by remember(imagePath) {
        mutableFloatStateOf(BackgroundSettingsRepository.alphaToSlider(alpha))
    }
    // alpha 提交节流（同外观设置页滑杆）：拖动中只更新本地位置，
    // 至多每 250ms 提交一次预览、松手必提交终值，避免连续落盘
    // 回读带着主题/玻璃层整树重组。
    var alphaLastCommitMs by remember { mutableLongStateOf(0L) }

    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl)
        ) {
            Text(
                text = stringResource(R.string.settings_background_image),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = Spacing.md)
            )

            if (imagePath != null && previewBitmap == null) {
                Text(
                    text = "背景文件已损坏或无法解码，请重新选择图片或视频",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(bottom = Spacing.sm)
                )
            }
            if (previewBitmap != null) {
                Image(
                    bitmap = previewBitmap!!,
                    contentDescription = stringResource(R.string.settings_background_image),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(160.dp)
                        .clip(RoundedCornerShape(12.dp))
                )
                Spacer(Modifier.height(Spacing.sm))
            }
            // 可观测状态：文件/大小/解码结果直接写清，真机选图后能核对
            // 是没落盘、解码失败还是已生效，不再靠猜。
            if (imagePath != null) {
                val file = remember(imagePath) { java.io.File(imagePath) }
                Text(
                    text = "${file.name} · ${file.length() / 1024} KB · ${sliderPercent.toInt()}%",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = Spacing.md)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.settings_background_image_alpha),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "${sliderPercent.toInt()}%",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            AppSlider(
                value = sliderPercent,
                onValueChange = { percent ->
                    sliderPercent = percent
                    val nowMs = android.os.SystemClock.uptimeMillis()
                    if (nowMs - alphaLastCommitMs >= 250L) {
                        alphaLastCommitMs = nowMs
                        onAlphaChange(BackgroundSettingsRepository.sliderToAlpha(percent))
                    }
                },
                onValueChangeFinished = {
                    alphaLastCommitMs = android.os.SystemClock.uptimeMillis()
                    onAlphaChange(BackgroundSettingsRepository.sliderToAlpha(sliderPercent))
                },
                valueRange = 0f..100f
            )
            if (imagePath != null && sliderPercent <= 0f) {
                Text(
                    text = stringResource(R.string.settings_background_image_alpha_zero),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = Spacing.sm),
                horizontalArrangement = Arrangement.spacedBy(Spacing.md)
            ) {
                AppPrimaryButton(
                    onClick = {
                        imagePicker.launch(
                            arrayOf(
                                "image/jpeg", "image/png", "image/webp", "image/gif",
                                "image/heic", "image/heif", "image/avif", "image/bmp",
                                "image/x-ms-bmp", "video/mp4", "video/webm",
                                "video/quicktime", "video/x-m4v", "video/3gpp",
                                "video/x-matroska"
                            )
                        )
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(stringResource(R.string.settings_background_image_pick))
                }
                AppSecondaryButton(
                    onClick = {
                        onRemove()
                        onDismiss()
                    },
                    enabled = imagePath != null,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(stringResource(R.string.settings_background_image_remove))
                }
            }
        }
    }
}
