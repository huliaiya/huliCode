package com.hulicode.core.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import java.io.File
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

@Serializable
enum class ThemePackSlot { APP, ICONS, TERMINAL, EDITOR, BACKGROUND, PERSONALIZATION }

@Serializable
data class ThemePackSpec(
    val schemaVersion: Int,
    val name: String,
    val app: ThemePackApp? = null,
    val icons: Map<String, ThemePackIcon> = emptyMap(),
    val iconColors: ThemePackIconColors? = null,
    val terminal: ThemePackTerminal? = null,
    val editor: ThemePackEditor? = null,
    val background: ThemePackBackground? = null,
    /** 个性化调节（schemaVersion 2 起）：透明度/圆角/液态玻璃/导航风格/自定义配色等，见 [ThemePackPersonalization]。 */
    val personalization: ThemePackPersonalization? = null
) {
    fun supplies(slot: ThemePackSlot): Boolean = when (slot) {
        ThemePackSlot.APP -> app != null
        ThemePackSlot.ICONS -> icons.isNotEmpty() || iconColors != null
        ThemePackSlot.TERMINAL -> terminal != null
        ThemePackSlot.EDITOR -> editor != null && (editor.light != null || editor.dark != null)
        ThemePackSlot.BACKGROUND -> background != null
        ThemePackSlot.PERSONALIZATION -> personalization?.hasAny == true
    }

    fun forSlot(slot: ThemePackSlot): ThemePackSpec = copy(
        app = app.takeIf { slot == ThemePackSlot.APP },
        icons = if (slot == ThemePackSlot.ICONS) icons else emptyMap(),
        iconColors = iconColors.takeIf { slot == ThemePackSlot.ICONS },
        terminal = terminal.takeIf { slot == ThemePackSlot.TERMINAL },
        editor = editor.takeIf { slot == ThemePackSlot.EDITOR },
        background = background.takeIf { slot == ThemePackSlot.BACKGROUND },
        personalization = personalization.takeIf { slot == ThemePackSlot.PERSONALIZATION }
    )
}

@Serializable
data class ThemePackApp(val light: ThemePackSeed, val dark: ThemePackSeed)

@Serializable
data class ThemePackSeed(
    val primary: String,
    val secondary: String,
    val tertiary: String,
    val background: String,
    val surface: String,
    val surfaceVariant: String,
    val onSurface: String,
    val onSurfaceVariant: String,
    val outline: String,
    val outlineVariant: String
) {
    internal fun values(): List<String> = listOf(
        primary, secondary, tertiary, background, surface, surfaceVariant,
        onSurface, onSurfaceVariant, outline, outlineVariant
    )

    internal fun toSeed(): AppThemeSeed = values().map(::themePackColor).let { colors ->
        AppThemeSeed(
            colors[0], colors[1], colors[2], colors[3], colors[4], colors[5],
            colors[6], colors[7], colors[8], colors[9]
        )
    }
}

@Serializable
data class ThemePackIcon(val file: String? = null, val lightColor: String? = null, val darkColor: String? = null)

@Serializable
data class ThemePackIconColors(val light: ThemePackRoleColors? = null, val dark: ThemePackRoleColors? = null)

@Serializable
data class ThemePackRoleColors(val normal: String? = null, val muted: String? = null, val selected: String? = null) {
    internal fun values(): List<String> = listOfNotNull(normal, muted, selected)
}

@Serializable
data class ThemePackTerminal(val background: String, val foreground: String, val cursor: String, val ansi: List<String>)

/** 主题包提供的编辑器语义色板；light / dark 至少提供一个，缺少的一侧回落到内置预设。 */
@Serializable
data class ThemePackEditor(
    val light: ThemePackEditorColors? = null,
    val dark: ThemePackEditorColors? = null
)

@Serializable
data class ThemePackEditorColors(
    val background: String,
    val foreground: String,
    val comment: String,
    val string: String,
    val keyword: String,
    val number: String,
    val function: String,
    val type: String,
    val variable: String,
    val constant: String,
    val operator: String,
    val selection: String? = null
) {
    internal fun values(): List<String> = listOfNotNull(
        background, foreground, comment, string, keyword, number, function, type,
        variable, constant, operator, selection
    )
}

@Serializable
data class ThemePackBackground(val file: String, val opacity: Float = 0.15f)

/**
 * 主题包可打包的个性化调节项，全部可选、只写想改的项；应用主题包时逐项写入外观偏好，
 * 未提供的项保持用户当前值。数值范围与「外观主题 → 个性化调节」滑块一致，越界的包会被拒绝导入。
 */
@Serializable
data class ThemePackPersonalization(
    /** 卡片不透明度 0.3~1（1=完全不透明；UI 卡片透明度 0%~70% 的反向值）。 */
    val cardAlpha: Float? = null,
    /** 导航栏不透明度 0.4~1（UI 导航栏透明度 0%~60% 的反向值）。 */
    val navBarAlpha: Float? = null,
    /** 背景图模糊半径 dp，0~24。 */
    val backgroundBlurDp: Float? = null,
    /** 卡片圆角 dp，0~28。 */
    val cardCornerRadiusDp: Float? = null,
    /** 全局液态玻璃开关（与 miuiGlobal 互斥，双开时 MIUI 优先）。 */
    val liquidGlassGlobal: Boolean? = null,
    /** 全局 MIUI 开关（与 liquidGlassGlobal 互斥，双开时 MIUI 优先）。 */
    val miuiGlobal: Boolean? = null,
    /** 导航栏风格：DEFAULT / LIQUID_GLASS / MIUI。 */
    val navBarStyle: String? = null,
    /** 弹出菜单材质：DEFAULT / GLASS。 */
    val popupMenuMaterial: String? = null,
    /** 明暗模式：AUTO / LIGHT / DARK。 */
    val themeMode: String? = null,
    /**
     * 内置配色方案 id（default/coffee/graphite/forest）或 custom。
     * 生效优先级：主题包 App 色板 > 动态取色 > 本方案/自定义四色；同时应用 App
     * 槽位时本项与 dynamicColor=true 不落盘。presetId=custom 时没给的色位清回
     * 默认四色，不启用用户此前存的旧四色。
     */
    val presetId: String? = null,
    /** 动态取色开关；给了配色方案/四色却没给本项时自动关闭动态取色让方案生效。 */
    val dynamicColor: Boolean? = null,
    /** 自定义配色四色（#RRGGBB）：主色/强调色/点缀色/背景色。 */
    val customPrimary: String? = null,
    val customSecondary: String? = null,
    val customTertiary: String? = null,
    val customBackground: String? = null,
    /** 背景图不透明度 0~0.2（作用于个人背景图；主题包自带背景图仍用 background.opacity）。 */
    val backgroundAlpha: Float? = null,
    /** 字体来源：SYSTEM / SANS_SERIF / SERIF / MONOSPACE（自定义字体文件不进主题包）。 */
    val fontMode: String? = null,
    /** 字号倍率 0.85~1.3。 */
    val fontScale: Float? = null,
    /** 行高倍率 0.9~1.5。 */
    val lineHeightScale: Float? = null
) {
    val hasAny: Boolean
        get() = listOf<Any?>(
            cardAlpha, navBarAlpha, backgroundBlurDp, cardCornerRadiusDp, liquidGlassGlobal, miuiGlobal,
            navBarStyle, popupMenuMaterial, themeMode, presetId, dynamicColor, customPrimary, customSecondary,
            customTertiary, customBackground, backgroundAlpha, fontMode, fontScale, lineHeightScale
        ).any { it != null }

    internal fun customColors(): List<String> =
        listOfNotNull(customPrimary, customSecondary, customTertiary, customBackground)
}

@Serializable
data class PreparedThemePack(val pluginId: String, val themeId: String, val revision: String, val spec: ThemePackSpec) {
    val key: String get() = "$pluginId:$themeId"
}

internal val themePackColorPattern = Regex("^#[0-9a-fA-F]{6}$")
internal fun themePackArgb(value: String): Int = (0xFF000000L or value.substring(1).toLong(16)).toInt()
internal fun themePackColor(value: String): Color = Color(themePackArgb(value))

object ThemePackAssetReader {
    private const val MAX_SPEC_BYTES = 128L * 1024
    internal const val MAX_ICON_BYTES = 256L * 1024
    internal const val MAX_BACKGROUND_BYTES = 4L * 1024 * 1024
    private val iconKey = Regex("^[a-z][a-zA-Z0-9]*(\\.[a-z][a-zA-Z0-9]*)+$")
    private val iconExtensions = setOf("png", "webp")
    private val backgroundExtensions = setOf("png", "webp", "jpg", "jpeg")

    /**
     * 读取并校验主题包。[strictContrast] 为 true 时（导入/预览）对比度
     * 不达标直接拒绝；false 时（已安装包加载）对比度只降级为警告不拒绝：
     * 对比度校验是后加的门槛，存量包升级后若在每次加载时被拒会静默
     * 消失。结构/路径/颜色格式等硬校验两种模式都照常拒绝。
     */
    @Throws(IOException::class)
    fun read(root: File, relativePath: String, strictContrast: Boolean = true): ThemePackSpec {
        val file = asset(root, relativePath, setOf("json"), MAX_SPEC_BYTES)
        val spec = try {
            Json.decodeFromString<ThemePackSpec>(file.readText())
        } catch (e: SerializationException) {
            throw IOException("theme: invalid JSON", e)
        }
        checkAsset(spec.schemaVersion in 1..2, "schemaVersion")
        checkAsset(spec.name.isNotBlank() && spec.name.length <= 80 && spec.name.none { it.isISOControl() }, "name")
        checkAsset(ThemePackSlot.entries.any(spec::supplies), "theme: no appearance data")
        spec.app?.let {
            colors(it.light.values() + it.dark.values())
            // 部分现有界面通过主题底色判断明暗。
            checkAsset(themePackColor(it.light.background).luminance() >= 0.5f &&
                themePackColor(it.dark.background).luminance() < 0.5f, "app: light/dark background")
            // 对比度校验防看不见字：正文 ≥4.5、次要文字与主色（图标/选中态）≥3。
            for ((label, seed) in listOf("light" to it.light, "dark" to it.dark)) {
                for (base in listOf(seed.background, seed.surface)) {
                    checkContrast(
                        colorContrastRatio(themePackColor(seed.onSurface), themePackColor(base)) >= 4.5f,
                        "app.$label.onSurface contrast", strictContrast
                    )
                    checkContrast(
                        colorContrastRatio(themePackColor(seed.onSurfaceVariant), themePackColor(base)) >= 3f,
                        "app.$label.onSurfaceVariant contrast", strictContrast
                    )
                    checkContrast(
                        colorContrastRatio(themePackColor(seed.primary), themePackColor(base)) >= 3f,
                        "app.$label.primary contrast", strictContrast
                    )
                }
            }
        }
        checkAsset(spec.icons.size <= 256, "icons: too many entries")
        for ((key, icon) in spec.icons) {
            checkAsset(key.length <= 80 && iconKey.matches(key), "icons: invalid key")
            checkAsset(icon.file != null || icon.lightColor != null || icon.darkColor != null, "icons.$key")
            colors(listOfNotNull(icon.lightColor, icon.darkColor))
            icon.file?.let { iconAsset(root, it) }
        }
        spec.iconColors?.let {
            val values = it.light?.values().orEmpty() + it.dark?.values().orEmpty()
            checkAsset(values.isNotEmpty(), "iconColors")
            colors(values)
            // 包同时给了 App 配色时，图标色须能在对应明暗底色上看清（≥3）。
            spec.app?.let { app ->
                for ((label, role, base) in listOf(
                    Triple("light", it.light, app.light.background),
                    Triple("dark", it.dark, app.dark.background)
                )) {
                    role?.values()?.forEach { value ->
                        // 图标色对比度：导入严格，已装存量只警告不消失。
                        checkContrast(
                            colorContrastRatio(themePackColor(value), themePackColor(base)) >= 3f,
                            "iconColors.$label contrast", strictContrast
                        )
                    }
                }
            }
        }
        spec.terminal?.let {
            checkAsset(it.ansi.size == 16, "terminal.ansi: expected 16 colors")
            colors(listOf(it.background, it.foreground, it.cursor) + it.ansi)
            checkContrast(
                colorContrastRatio(themePackColor(it.foreground), themePackColor(it.background)) >= 4.5f,
                "terminal.foreground contrast", strictContrast
            )
        }
        spec.editor?.let {
            checkAsset(it.light != null || it.dark != null, "editor: expected light or dark")
            it.light?.let { palette ->
                colors(palette.values())
                checkAsset(themePackColor(palette.background).luminance() >= 0.5f, "editor.light.background")
                checkEditorContrast("light", palette, strictContrast)
            }
            it.dark?.let { palette ->
                colors(palette.values())
                checkAsset(themePackColor(palette.background).luminance() < 0.5f, "editor.dark.background")
                checkEditorContrast("dark", palette, strictContrast)
            }
        }
        spec.background?.let {
            checkAsset(it.opacity in 0f..0.2f, "background.opacity")
            backgroundAsset(root, it.file)
        }
        spec.personalization?.let { p ->
            checkAsset(spec.schemaVersion >= 2, "personalization: requires schemaVersion 2")
            checkAsset(p.hasAny, "personalization: empty")
            p.cardAlpha?.let { checkAsset(it in 0.3f..1f, "personalization.cardAlpha") }
            p.navBarAlpha?.let { checkAsset(it in 0.4f..1f, "personalization.navBarAlpha") }
            p.backgroundBlurDp?.let { checkAsset(it in 0f..24f, "personalization.backgroundBlurDp") }
            p.cardCornerRadiusDp?.let { checkAsset(it in 0f..28f, "personalization.cardCornerRadiusDp") }
            p.backgroundAlpha?.let { checkAsset(it in 0f..0.2f, "personalization.backgroundAlpha") }
            p.fontScale?.let { checkAsset(it in 0.85f..1.3f, "personalization.fontScale") }
            p.lineHeightScale?.let { checkAsset(it in 0.9f..1.5f, "personalization.lineHeightScale") }
            p.navBarStyle?.let { checkAsset(it in setOf("DEFAULT", "LIQUID_GLASS", "MIUI"), "personalization.navBarStyle") }
            p.popupMenuMaterial?.let { checkAsset(it in setOf("DEFAULT", "GLASS"), "personalization.popupMenuMaterial") }
            p.themeMode?.let { checkAsset(it in setOf("AUTO", "LIGHT", "DARK"), "personalization.themeMode") }
            p.presetId?.let {
                checkAsset(it in setOf("default", "coffee", "graphite", "forest", "custom"), "personalization.presetId")
            }
            p.fontMode?.let {
                checkAsset(it in setOf("SYSTEM", "SANS_SERIF", "SERIF", "MONOSPACE"), "personalization.fontMode")
            }
            colors(p.customColors())
        }
        return spec
    }

    internal fun iconAsset(root: File, path: String): File = asset(root, path, iconExtensions, MAX_ICON_BYTES)
    internal fun backgroundAsset(root: File, path: String): File = asset(root, path, backgroundExtensions, MAX_BACKGROUND_BYTES)

    private fun checkEditorContrast(label: String, palette: ThemePackEditorColors, strictContrast: Boolean) {
        checkContrast(
            colorContrastRatio(themePackColor(palette.foreground), themePackColor(palette.background)) >= 4.5f,
            "editor.$label.foreground contrast", strictContrast
        )
        // comment 本就是弱化色、存量包普遍低于 3：已装加载只警告不拒绝。
        checkContrast(
            colorContrastRatio(themePackColor(palette.comment), themePackColor(palette.background)) >= 3f,
            "editor.$label.comment contrast", strictContrast
        )
    }

    /** 对比度门槛：导入时严格拒绝；已装加载降级警告，存量包不消失。 */
    private fun checkContrast(valid: Boolean, message: String, strictContrast: Boolean) {
        if (valid) return
        if (strictContrast) throw IOException(message)
        System.err.println("ThemePack contrast warning (installed pack kept): $message")
    }

    private fun colors(values: List<String>) = checkAsset(values.all(themePackColorPattern::matches), "color: expected #RRGGBB")

    private fun asset(root: File, path: String, extensions: Set<String>, maxBytes: Long): File {
        val parts = path.split('/')
        checkAsset(path.length in 1..200 && parts.size <= 8 && path.none { it == '\\' || it.isISOControl() } &&
            parts.none { it.isEmpty() || it == "." || it == ".." }, "unsafe theme path")
        val directory = root.canonicalFile
        val file = File(directory, path)
        // 超限单独报错并给出上限，导入失败时能直接看出是图太大而非路径问题。
        if (file.isFile && file.length() > maxBytes) {
            throw IOException(
                "theme asset too large: $path (${file.length()} bytes, max $maxBytes bytes)"
            )
        }
        checkAsset(file.canonicalFile == file && file.extension.lowercase() in extensions &&
            file.isFile && file.length() in 1..maxBytes, "invalid theme asset: $path")
        return file
    }

    private fun checkAsset(valid: Boolean, message: String) {
        if (!valid) throw IOException(message)
    }
}
