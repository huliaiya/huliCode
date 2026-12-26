package com.hulicode.feature.settings.data.repository

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.hulicode.feature.settings.domain.model.FontMode
import com.hulicode.feature.settings.domain.model.FontSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** 全局字体设置持久化；自定义字体文件存应用私有目录 filesDir/fonts。 */
@Singleton
class FontSettingsRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val themePacks: ThemePackRepository
) {
    val fontSettingsFlow: Flow<FontSettings> = themePacks.preferences.map { prefs ->
        FontSettings(
            mode = runCatching { FontMode.valueOf(prefs[FONT_MODE_KEY] ?: "") }.getOrDefault(FontMode.SYSTEM),
            customFontPath = prefs[CUSTOM_FONT_PATH_KEY],
            customFontName = prefs[CUSTOM_FONT_NAME_KEY],
            fontScale = prefs[FONT_SCALE_KEY] ?: 1f,
            lineHeightScale = prefs[FONT_LINE_HEIGHT_SCALE_KEY] ?: 1f
        ).normalized()
    }

    suspend fun setMode(mode: FontMode) {
        themePacks.editAppearance { it[FONT_MODE_KEY] = mode.name }
    }

    suspend fun setFontScale(scale: Float) {
        themePacks.editAppearance {
            it[FONT_SCALE_KEY] = scale.coerceIn(FontSettings.MIN_FONT_SCALE, FontSettings.MAX_FONT_SCALE)
        }
    }

    suspend fun setLineHeightScale(scale: Float) {
        themePacks.editAppearance {
            it[FONT_LINE_HEIGHT_SCALE_KEY] =
                scale.coerceIn(FontSettings.MIN_LINE_HEIGHT_SCALE, FontSettings.MAX_LINE_HEIGHT_SCALE)
        }
    }

    /** 导入 ttf/otf/ttc 字体：校验大小与文件头，拷贝到私有目录后启用。失败抛 IOException。 */
    suspend fun importCustomFont(uri: Uri): FontSettings = withContext(Dispatchers.IO) {
        val name = queryDisplayName(uri) ?: "custom-font"
        val ext = name.substringAfterLast('.', "").lowercase()
        require(ext in setOf("ttf", "otf", "ttc")) { "仅支持 ttf/otf/ttc 字体文件" }
        val dir = File(context.filesDir, "fonts").apply { mkdirs() }
        val target = File(dir, "custom.$ext")
        val tmp = File(dir, "custom.$ext.tmp")
        var total = 0L
        val header = ByteArray(4)
        var headerRead = 0
        context.contentResolver.openInputStream(uri)?.use { input ->
            tmp.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (headerRead < 4) {
                        val copy = minOf(4 - headerRead, read)
                        System.arraycopy(buffer, 0, header, headerRead, copy)
                        headerRead += copy
                    }
                    total += read
                    require(total <= FontSettings.MAX_FONT_FILE_BYTES) { "字体文件不能超过 30 MB" }
                    output.write(buffer, 0, read)
                }
            }
        } ?: throw IOException("无法读取字体文件")
        require(FontSettings.isSupportedFontHeader(header)) { "不是有效的字体文件" }
        // Android Typeface 再验一次，坏字体不启用。
        require(runCatching { android.graphics.Typeface.createFromFile(tmp) }.isSuccess) { "字体文件已损坏" }
        dir.listFiles()?.filter { it.name.startsWith("custom.") && it != tmp }?.forEach { it.delete() }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true); tmp.delete()
        }
        themePacks.editAppearance {
            it[FONT_MODE_KEY] = FontMode.CUSTOM.name
            it[CUSTOM_FONT_PATH_KEY] = target.absolutePath
            it[CUSTOM_FONT_NAME_KEY] = name
        }
        fontSettingsFlow.first()
    }

    /** 删除自定义字体并恢复跟随系统。 */
    suspend fun clearCustomFont() = withContext(Dispatchers.IO) {
        File(context.filesDir, "fonts").listFiles()?.forEach { it.delete() }
        themePacks.editAppearance {
            it[FONT_MODE_KEY] = FontMode.SYSTEM.name
            it.remove(CUSTOM_FONT_PATH_KEY)
            it.remove(CUSTOM_FONT_NAME_KEY)
        }
    }

    /** 备份快照（不含字体文件本身，导入后需重新导入字体文件）。 */
    suspend fun snapshot(): FontSettings = fontSettingsFlow.first()

    suspend fun restore(settings: FontSettings?) {
        if (settings == null) return
        val normalized = settings.normalized()
        themePacks.editAppearance {
            // 备份不带字体文件：自定义模式无文件时回退系统，其余设置照常还原。
            val path = normalized.customFontPath?.takeIf { File(it).isFile }
            it[FONT_MODE_KEY] = if (normalized.mode == FontMode.CUSTOM && path == null) {
                FontMode.SYSTEM.name
            } else normalized.mode.name
            if (path == null) {
                it.remove(CUSTOM_FONT_PATH_KEY); it.remove(CUSTOM_FONT_NAME_KEY)
            } else {
                it[CUSTOM_FONT_PATH_KEY] = path
                normalized.customFontName?.let { name -> it[CUSTOM_FONT_NAME_KEY] = name }
            }
            it[FONT_SCALE_KEY] = normalized.fontScale
            it[FONT_LINE_HEIGHT_SCALE_KEY] = normalized.lineHeightScale
        }
    }

    private fun queryDisplayName(uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
}
