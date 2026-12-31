package com.hulicode.feature.settings.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.widget.Toast
import com.hulicode.R
import com.hulicode.core.theme.ThemePackSlot
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 全局自定义背景图：图片文件拷贝到应用私有目录持久化（不依赖 content URI 授权），
 * 透明度与图片路径存 DataStore。路径为 null 表示未设置背景。
 */
@Singleton
class BackgroundSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val themePacks: ThemePackRepository
) {
    companion object {
        // 默认 85%：此前 15% 压在白色底色上若有若无，用户选完图
        // 以为没生效（rc.31 真机仍报）。选新图时存量 alpha 过低
        // 也会抬到这一档，之后拖滑块仍以滑块为准。
        const val DEFAULT_ALPHA = 0.85f
        /**
         * 背景不透明度上限 1：滑块百分比即实际不透明度，100% 为背景图
         * 完全显示、0% 完全透明。此前上限压到 0.2 且滑块 100% 只等于
         * 20% 不透明度，与「背景不透明度」字面语义不符，用户拉满也看
         * 不到完整背景。存量值本就是实际 alpha，视觉不变、只是百分比
         * 显示回到真实值（旧 75% 显示 = 实际 15%）。
         */
        const val MAX_ALPHA = 1f
        /** 最小透明度：0 表示完全透明（背景不可见）。 */
        const val MIN_ALPHA = 0f

        /** 背景图文件大小上限：无上限拷贝可被超大图片撑爆私有目录。 */
        const val MAX_BACKGROUND_BYTES = 32L * 1024 * 1024

        /** 视频壁纸大小上限。 */
        const val MAX_BACKGROUND_VIDEO_BYTES = 100L * 1024 * 1024

        /**
         * 视频/动图壁纸分辨率上限（长边与总像素，任一超限即拒绝登记）：
         * 此前只有文件大小上限（视频 100MB / 动图 32MB），小体积的
         * 8K 视频、超大尺寸 GIF 照样登记，播放/解码与玻璃采样帧的
         * 内存和解码开销按像素涨，低内存机型上直接卡死/OOM。静态图
         * 登记时已转码封顶长边 2560，不受此限。3840×2160 以内
         * （含 4K 竖屏 2160×3840）照常可用。
         */
        const val MAX_BACKGROUND_LONG_EDGE = 3840
        const val MAX_BACKGROUND_PIXELS = 3840L * 2160L

        /** 视频/动图尺寸是否超分辨率上限（尺寸无效按超限外处理，由可解码校验拒绝）。 */
        fun exceedsResolutionLimit(width: Int, height: Int): Boolean =
            width > 0 && height > 0 &&
                (maxOf(width, height) > MAX_BACKGROUND_LONG_EDGE ||
                    width.toLong() * height.toLong() > MAX_BACKGROUND_PIXELS)

        /** 把 UI 百分比（0~100）线性映射为实际透明度（0~MAX_ALPHA）。 */
        fun sliderToAlpha(percent: Float): Float =
            MAX_ALPHA * (percent / 100f).coerceIn(0f, 1f)

        /** 把实际透明度反映射为 UI 百分比（0~100）。 */
        fun alphaToSlider(alpha: Float): Float =
            (alpha / MAX_ALPHA).coerceIn(0f, 1f) * 100f
    }

    /** 当前背景图文件绝对路径；null 表示未设置。 */
    val imagePathFlow: Flow<String?> = themePacks.appearanceFlow.map { it.backgroundPath }.distinctUntilChanged()

    val alphaFlow: Flow<Float> = themePacks.appearanceFlow.map { it.backgroundAlpha }.distinctUntilChanged()

    /**
     * 选择新背景图：把 [uri] 拷贝到私有目录 backgrounds/ 后替换旧图。
     * 先写新文件成功再更新 DataStore，失败时旧背景保持不变。
     */
    suspend fun setBackgroundImage(uri: Uri): Boolean {
        val mime = context.contentResolver.getType(uri).orEmpty()
        val isVideo = mime.startsWith("video/")
        val maxBytes = if (isVideo) MAX_BACKGROUND_VIDEO_BYTES else MAX_BACKGROUND_BYTES
        val extension = extensionFor(uri)
        var target = File(context.filesDir, "backgrounds/bg_${System.currentTimeMillis()}.$extension")
        target.parentFile?.mkdirs()
        var failureReason = R.string.settings_background_image_copy_failed
        val copied = withContext(Dispatchers.IO) {
            runCatching {
                val input = context.contentResolver.openInputStream(uri)
                    ?: return@runCatching false
                input.use { stream ->
                    target.outputStream().use { output ->
                        // 流式限量拷贝：超过上限立即中止，不先把整张
                        // 超大图写满磁盘再判失败。
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = stream.read(buffer)
                            if (n < 0) break
                            total += n
                            if (total > maxBytes) {
                                failureReason = R.string.settings_background_image_too_large
                                return@runCatching false
                            }
                            output.write(buffer, 0, n)
                        }
                    }
                }
                target.length() in 1..maxBytes
            }.getOrDefault(false)
        }
        // 落盘前验可解码：HEIC/AVIF 等 BitmapFactory 解不出的格式此前
        // 路径照样写进 DataStore，背景层解码失败静默不画、设置里还
        // 显示已设置。先试 ImageDecoder 转码 jpg，仍不行就拒绝并提示，
        // 不写路径、旧背景保持不变。
        if (copied) failureReason = R.string.settings_background_image_undecodable
        // 落盘前完整校验，不再只查 bounds：截断/损坏文件 bounds 能过、
        // 全量解码失败此前照样登记，背景永远画不出还报成功。
        // 静态图完整解码转码为标准 JPEG/PNG；动图/视频保留原文件
        // 只验可解码/可播放与分辨率上限，不压成静态。分辨率超限
        // 单独提示，拒绝登记、旧背景保持不变。
        val check = if (!copied) BackgroundCheck.UNDECODABLE else withContext(Dispatchers.IO) {
            when {
                isVideo -> checkVideo(target)
                isAnimatedFile(target) -> checkAnimated(target)
                else -> {
                    val transcoded = transcodeStatic(target)
                    if (transcoded != null) {
                        if (transcoded.absolutePath != target.absolutePath) {
                            runCatching { target.delete() }
                            target = transcoded
                        }
                        BackgroundCheck.OK
                    } else BackgroundCheck.UNDECODABLE
                }
            }
        }
        if (check == BackgroundCheck.RESOLUTION_TOO_LARGE) {
            failureReason = R.string.settings_background_image_resolution_too_large
        }
        val usable = copied && check == BackgroundCheck.OK
        if (!usable) {
            // 失败/超限/无法解码不留半成品文件，旧背景保持不变，并
            // 明确提示，不再静默失败让用户以为设上了。
            withContext(Dispatchers.IO) { runCatching { target.delete() } }
            withContext(Dispatchers.Main) {
                Toast.makeText(context, failureReason, Toast.LENGTH_LONG).show()
            }
            return false
        }
        var oldPath: String? = null
        themePacks.editAppearance {
            oldPath = it[BACKGROUND_IMAGE_KEY]
            it[BACKGROUND_IMAGE_KEY] = target.absolutePath
            it.remove(PERSONAL_BACKGROUND_HIDDEN_KEY)
            themePacks.resetSelection(it, ThemePackSlot.BACKGROUND)
            // 存量不透明度过低（含曾拖到 0）时选新图直接抬到默认档：
            // 此前 alpha=0 选图后背景层直接 return、整页无图，弹窗
            // 预览却照常显示。resetSelection 之后再写，确保写进个人
            // alpha 而不是主题包槽位。用户之后拖滑块仍以滑块为准。
            val currentAlpha = it[BACKGROUND_ALPHA_KEY] ?: DEFAULT_ALPHA
            if (currentAlpha < 0.5f) {
                themePacks.setBackgroundOpacity(it, DEFAULT_ALPHA)
            }
        }
        oldPath?.let { runCatching { File(it).delete() } }
        // 成功明确反馈：此前选图无任何提示，壁纸又被近不透明卡面/抽屉
        // 盖住，用户无法区分没落盘还是没透出。
        withContext(Dispatchers.Main) {
            Toast.makeText(context, R.string.settings_background_image_set, Toast.LENGTH_SHORT).show()
        }
        return true
    }

    private fun isAnimatedFile(file: File): Boolean =
        file.extension.lowercase() in setOf("gif", "webp")

    private fun isVideoFile(file: File): Boolean =
        file.extension.lowercase() in setOf("mp4", "webm", "mov", "m4v", "3gp", "mkv")

    /** 登记校验结果：分辨率超限与无法解码分开提示，处置相同（不登记、保留旧背景）。 */
    private enum class BackgroundCheck { OK, UNDECODABLE, RESOLUTION_TOO_LARGE }

    /** 动图验完整可解码（首帧 + 动画 drawable）与分辨率上限，保留动画不转码。 */
    private fun checkAnimated(file: File): BackgroundCheck {
        if (Build.VERSION.SDK_INT < 28) {
            // 无 ImageDecoder：先查 bounds 尺寸再完整解码，超限不进解码。
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching { BitmapFactory.decodeFile(file.absolutePath, bounds) }
            if (exceedsResolutionLimit(bounds.outWidth, bounds.outHeight)) {
                return BackgroundCheck.RESOLUTION_TOO_LARGE
            }
            return if (isFullyDecodable(file)) BackgroundCheck.OK
            else BackgroundCheck.UNDECODABLE
        }
        return try {
            val drawable = ImageDecoder.decodeDrawable(ImageDecoder.createSource(file))
            val width = drawable.intrinsicWidth
            val height = drawable.intrinsicHeight
            when {
                width <= 0 || height <= 0 -> BackgroundCheck.UNDECODABLE
                exceedsResolutionLimit(width, height) ->
                    BackgroundCheck.RESOLUTION_TOO_LARGE
                else -> BackgroundCheck.OK
            }
        } catch (e: Exception) {
            logDecodeFailure("animated", e); BackgroundCheck.UNDECODABLE
        } catch (e: OutOfMemoryError) {
            logDecodeFailure("animated", e); BackgroundCheck.UNDECODABLE
        }
    }

    /** 视频验可播放（有视频轨、尺寸与时长有效）与分辨率上限。 */
    private fun checkVideo(file: File): BackgroundCheck {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val hasVideo = retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO
            ) == "yes"
            val width = retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
            )?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
            )?.toIntOrNull() ?: 0
            val duration = retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: 0L
            when {
                !hasVideo || width <= 0 || height <= 0 || duration <= 0 ->
                    BackgroundCheck.UNDECODABLE
                // 旋转元数据只交换宽高，长边/像素口径不变，不必换算。
                exceedsResolutionLimit(width, height) ->
                    BackgroundCheck.RESOLUTION_TOO_LARGE
                else -> BackgroundCheck.OK
            }
        } catch (e: Exception) {
            logDecodeFailure("video", e); BackgroundCheck.UNDECODABLE
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** 静态图完整解码（采样到长边 2560）转码标准 JPEG（有透明通道转 PNG）。 */
    private fun transcodeStatic(source: File): File? {
        val bitmap = decodeFull(source) ?: return null
        val hasAlpha = bitmap.hasAlpha()
        val out = File(
            source.parentFile,
            source.nameWithoutExtension + if (hasAlpha) ".png" else ".jpg"
        )
        return try {
            out.outputStream().use { stream ->
                val ok = if (hasAlpha) {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
                } else {
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 90, stream)
                }
                if (!ok) throw java.io.IOException("compress returned false")
            }
            if (out.length() in 1..MAX_BACKGROUND_BYTES && isFullyDecodable(out)) out
            else {
                runCatching { out.delete() }; null
            }
        } catch (e: Exception) {
            logDecodeFailure("transcode", e)
            runCatching { out.delete() }; null
        } finally {
            bitmap.recycle()
        }
    }

    /** 完整解码一张静态图（长边封顶 2560），失败返回 null 并记异常类型。 */
    private fun decodeFull(file: File): Bitmap? {
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val longest = maxOf(info.size.width, info.size.height)
                    if (longest > 2560) {
                        val scale = 2560f / longest
                        decoder.setTargetSize(
                            (info.size.width * scale).toInt().coerceAtLeast(1),
                            (info.size.height * scale).toInt().coerceAtLeast(1)
                        )
                    }
                }
            } catch (e: Exception) {
                logDecodeFailure("ImageDecoder", e)
            } catch (e: OutOfMemoryError) {
                logDecodeFailure("ImageDecoder", e); return null
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2560) sample *= 2
        return try {
            BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample }
            )
        } catch (e: Exception) {
            logDecodeFailure("BitmapFactory", e); null
        } catch (e: OutOfMemoryError) {
            logDecodeFailure("BitmapFactory", e); null
        }
    }

    /** 文件能否完整解码（小尺寸全量解码校验，不是只查 bounds）。 */
    private fun isFullyDecodable(file: File): Boolean {
        val bitmap = decodeFull(file) ?: return false
        val ok = bitmap.width > 0 && bitmap.height > 0
        bitmap.recycle()
        return ok
    }

    private fun logDecodeFailure(stage: String, e: Throwable) {
        com.hulicode.core.util.FileLogger.w(
            "BackgroundImage",
            "$stage decode failed: ${e.javaClass.simpleName}: ${e.message}"
        )
    }

    /** 备份还原：登记已落盘的背景图文件为当前背景（文件须在私有 backgrounds/ 内）。 */
    suspend fun restoreBackgroundImage(file: File) {
        // 与选择新图同一上限：备份还原的超大背景图不登记为当前背景。
        val limit = if (isVideoFile(file)) MAX_BACKGROUND_VIDEO_BYTES else MAX_BACKGROUND_BYTES
        if (!file.isFile || file.length() !in 1..limit) return
        // 备份里的背景完整验可解码/可播放与分辨率上限才登记，
        // 避免路径非空却画不出、或超限视频/动图绕过选入校验登记。
        val usable = withContext(Dispatchers.IO) {
            when {
                isVideoFile(file) -> checkVideo(file) == BackgroundCheck.OK
                isAnimatedFile(file) -> checkAnimated(file) == BackgroundCheck.OK
                else -> isFullyDecodable(file)
            }
        }
        if (!usable) return
        var oldPath: String? = null
        themePacks.editAppearance {
            oldPath = it[BACKGROUND_IMAGE_KEY]
            it[BACKGROUND_IMAGE_KEY] = file.absolutePath
            it.remove(PERSONAL_BACKGROUND_HIDDEN_KEY)
            themePacks.resetSelection(it, ThemePackSlot.BACKGROUND)
        }
        oldPath?.takeIf { it != file.absolutePath }
            ?.let { runCatching { File(it).delete() } }
    }

    /** 移除背景：删图片文件并清路径。 */
    suspend fun clearBackground() {
        var oldPath: String? = null
        themePacks.editAppearance {
            oldPath = it.remove(BACKGROUND_IMAGE_KEY)
            it.remove(PERSONAL_BACKGROUND_HIDDEN_KEY)
            themePacks.resetSelection(it, ThemePackSlot.BACKGROUND)
        }
        oldPath?.let { runCatching { File(it).delete() } }
    }

    suspend fun setBackgroundAlpha(alpha: Float) {
        themePacks.editAppearance { themePacks.setBackgroundOpacity(it, alpha.coerceIn(MIN_ALPHA, MAX_ALPHA)) }
    }

    // ── 个性化调节（外观主题） ──
    suspend fun setCardAlpha(alpha: Float) =
        themePacks.editAppearance { it[CARD_ALPHA_KEY] = alpha.coerceIn(0.3f, 1f) }
    suspend fun setBackgroundBlurDp(dp: Float) =
        themePacks.editAppearance { it[BACKGROUND_BLUR_KEY] = dp.coerceIn(0f, 24f) }
    suspend fun setNavBarAlpha(alpha: Float) =
        themePacks.editAppearance { it[NAV_BAR_ALPHA_KEY] = alpha.coerceIn(0.4f, 1f) }
    suspend fun setCardCornerRadiusDp(dp: Float) =
        themePacks.editAppearance { it[CARD_CORNER_RADIUS_KEY] = dp.coerceIn(0f, 28f) }
    // 全局液态玻璃与全局 MIUI 互斥：开一个自动关另一个（UI/AI 同走这里）。
    suspend fun setLiquidGlassGlobal(enabled: Boolean) =
        themePacks.editAppearance {
            it[LIQUID_GLASS_GLOBAL_KEY] = enabled
            if (enabled) it[MIUI_GLOBAL_KEY] = false
        }
    suspend fun setMiuiGlobal(enabled: Boolean) =
        themePacks.editAppearance {
            it[MIUI_GLOBAL_KEY] = enabled
            if (enabled) it[LIQUID_GLASS_GLOBAL_KEY] = false
        }
    suspend fun setPopupMenuMaterial(material: String) =
        themePacks.editAppearance { it[POPUP_MENU_MATERIAL_KEY] = material }
    suspend fun setCustomThemeColor(slot: String, hex: String) =
        themePacks.editAppearance {
            when (slot) {
                "primary" -> it[CUSTOM_PRIMARY_KEY] = hex
                "secondary" -> it[CUSTOM_SECONDARY_KEY] = hex
                "tertiary" -> it[CUSTOM_TERTIARY_KEY] = hex
                "background" -> it[CUSTOM_BACKGROUND_KEY] = hex
            }
        }

    private fun extensionFor(uri: Uri): String = when (context.contentResolver.getType(uri)) {
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        "image/heic" -> "heic"
        "image/heif" -> "heif"
        "image/avif" -> "avif"
        "image/bmp", "image/x-ms-bmp" -> "bmp"
        "video/mp4" -> "mp4"
        "video/webm" -> "webm"
        "video/quicktime" -> "mov"
        "video/x-m4v" -> "m4v"
        "video/3gpp" -> "3gp"
        "video/x-matroska" -> "mkv"
        else -> "jpg"
    }
}
