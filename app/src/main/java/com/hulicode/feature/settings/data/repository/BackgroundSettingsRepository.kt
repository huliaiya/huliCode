package com.hulicode.feature.settings.data.repository

import android.content.Context
import android.net.Uri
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
        const val DEFAULT_ALPHA = 0.15f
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
    suspend fun setBackgroundImage(uri: Uri) {
        val extension = extensionFor(uri)
        val target = File(context.filesDir, "backgrounds/bg_${System.currentTimeMillis()}.$extension")
        target.parentFile?.mkdirs()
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
                            if (total > MAX_BACKGROUND_BYTES) return@runCatching false
                            output.write(buffer, 0, n)
                        }
                    }
                }
                target.length() in 1..MAX_BACKGROUND_BYTES
            }.getOrDefault(false)
        }
        if (!copied) {
            // 失败/超限不留半成品文件占私有目录，旧背景保持不变。
            withContext(Dispatchers.IO) { runCatching { target.delete() } }
            return
        }
        var oldPath: String? = null
        themePacks.editAppearance {
            oldPath = it[BACKGROUND_IMAGE_KEY]
            it[BACKGROUND_IMAGE_KEY] = target.absolutePath
            it.remove(PERSONAL_BACKGROUND_HIDDEN_KEY)
            themePacks.resetSelection(it, ThemePackSlot.BACKGROUND)
        }
        oldPath?.let { runCatching { File(it).delete() } }
    }

    /** 备份还原：登记已落盘的背景图文件为当前背景（文件须在私有 backgrounds/ 内）。 */
    suspend fun restoreBackgroundImage(file: File) {
        // 与选择新图同一上限：备份还原的超大背景图不登记为当前背景。
        if (!file.isFile || file.length() !in 1..MAX_BACKGROUND_BYTES) return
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
        else -> "jpg"
    }
}
