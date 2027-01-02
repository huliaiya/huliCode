package com.hulicode.feature.settings.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.hulicode.core.theme.AppThemePreset
import com.hulicode.core.theme.PreparedThemePack
import com.hulicode.core.theme.STARTUP_THEME_ICON_KEYS
import com.hulicode.core.theme.ThemeIconEntry
import com.hulicode.core.theme.ThemeIconRole
import com.hulicode.core.theme.ThemeIconSet
import com.hulicode.core.theme.ThemePackAssetReader
import com.hulicode.core.theme.ThemePackSlot
import com.hulicode.core.theme.ThemePackSpec
import com.hulicode.core.theme.THEME_ICON_KEYS
import com.hulicode.core.theme.isDynamicColorSupported
import com.hulicode.core.theme.themePackColor
import com.hulicode.core.ui.WindowWidthClass
import com.hulicode.core.ui.windowWidthClassOf
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.plugin.data.PluginRegistryStore
import com.hulicode.feature.settings.domain.model.AppThemeMode
import com.hulicode.feature.terminal.domain.model.TerminalThemePreset
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
internal data class ThemePackSelection(
    val packs: Map<ThemePackSlot, PreparedThemePack> = emptyMap(),
    val backgroundOpacity: Float? = null
) {
    fun applying(pack: PreparedThemePack, slots: Set<ThemePackSlot>): ThemePackSelection {
        val supplied = slots.filter(pack.spec::supplies)
        return copy(
            packs = packs + supplied.associateWith { pack.copy(spec = pack.spec.forSlot(it)) },
            backgroundOpacity = backgroundOpacity.takeUnless { ThemePackSlot.BACKGROUND in supplied }
        )
    }

    fun reconcile(pluginId: String, available: Map<String, PreparedThemePack>): ThemePackSelection = copy(
        packs = packs.mapNotNull { (slot, old) ->
            if (old.pluginId != pluginId) slot to old
            else available[old.themeId]?.takeIf { it.spec.supplies(slot) }?.let { slot to it.copy(spec = it.spec.forSlot(slot)) }
        }.toMap(),
        backgroundOpacity = backgroundOpacity.takeIf {
            val old = packs[ThemePackSlot.BACKGROUND]
            old == null || old.pluginId != pluginId || available[old.themeId]?.spec?.background != null
        }
    )

    fun reset(slot: ThemePackSlot): ThemePackSelection = copy(
        packs = packs - slot,
        backgroundOpacity = if (slot == ThemePackSlot.BACKGROUND) null else backgroundOpacity
    )
}

@Serializable
internal data class PendingThemeChange(
    val id: String,
    val pluginId: String,
    val previousRevision: String,
    val nextRevision: String?,
    val selection: ThemePackSelection
) {
    fun wasCommitted(enabled: Boolean, currentRevision: String?): Boolean = if (nextRevision == null) {
        !enabled || currentRevision != previousRevision
    } else {
        enabled && currentRevision == nextRevision
    }
}

internal data class AppearanceConfiguration(
    val mode: AppThemeMode,
    val presetId: String?,
    val dynamicColor: Boolean,
    val selection: ThemePackSelection,
    val backgroundPath: String?,
    val backgroundAlpha: Float,
    val startupBackgroundPath: String?,
    val terminalThemeId: String? = null,
    val personalBackgroundPath: String? = null,
    /** 卡片不透明度 0.3~1（1=完全不透明，默认）。 */
    val cardAlpha: Float = 1f,
    /** 背景图模糊半径 dp，0~24（默认 0 不模糊；Android 12 以下系统不支持时无效果）。 */
    val backgroundBlurDp: Float = 0f,
    /** 导航栏不透明度 0.4~1（默认 1）。 */
    val navBarAlpha: Float = 1f,
    /** 卡片圆角 dp，0~28（默认 14，与原设置分组卡一致）。 */
    val cardCornerRadiusDp: Float = 14f,
    /** 自定义配色（#RRGGBB），presetId="custom" 时生效。 */
    val customPrimary: String = "#2563EB",
    val customSecondary: String = "#0284C7",
    val customTertiary: String = "#16A34A",
    val customBackground: String = "#F4F5F7",
    /** 全局液态玻璃开关（默认关）：卡片/导航采样背景真折射。 */
    val liquidGlassGlobal: Boolean = false,
    /** 全局 MIUI 开关（默认关）：卡片/导航/抽屉/分段全局 MIUI 材质，与全局液态玻璃互斥。 */
    val miuiGlobal: Boolean = false,
    /** 导航栏风格名（DEFAULT/LIQUID_GLASS/MIUI），主题包个性化槽位可打包。 */
    val navBarStyle: String = "DEFAULT",
    /** 弹出菜单材质名（DEFAULT/GLASS，默认 GLASS），主题包个性化槽位可打包。 */
    val popupMenuMaterial: String = "GLASS",
    val fontMode: String = "SYSTEM",
    val fontScale: Float = 1f,
    val lineHeightScale: Float = 1f
) {
    fun wholeThemePack(dynamicColorActive: Boolean): PreparedThemePack? {
        val appPack = selection.packs[ThemePackSlot.APP] ?: return null
        if (dynamicColorActive) return null
        // 整套 = App 配色来自该包、包提供的每个槽位都已选它、且没有任何槽位混入别的包。
        // 旧包不提供个性化等新槽位时不要求该槽位有选择，老整套包仍算整套。
        // 背景不透明度只是可调数值（个性化 backgroundAlpha / 用户拖滑块都会改），
        // 不参与整套判定，否则整套应用后调一下透明度就被误判成「自定义」；
        // 包不提供背景图时也不要求有背景路径。
        if (ThemePackSlot.entries.any { slot ->
            val pack = selection.packs[slot]
            (pack != null && (pack.key != appPack.key || pack.revision != appPack.revision)) ||
                (pack == null && appPack.spec.supplies(slot))
        }) return null
        return appPack
    }

    fun usesDefaultSources(dynamicColorActive: Boolean): Boolean =
        selection.packs.isEmpty() && !dynamicColorActive &&
            mode == AppThemeMode.AUTO &&
            (presetId == null || presetId == AppThemePreset.DEFAULT.id) &&
            customPrimary == "#2563EB" && customSecondary == "#0284C7" &&
            customTertiary == "#16A34A" && customBackground == "#F4F5F7" &&
            TerminalThemePreset.findById(terminalThemeId ?: TerminalThemePreset.FOLLOW_APP.id).id == TerminalThemePreset.FOLLOW_APP.id &&
            backgroundPath == null &&
            backgroundAlpha == BackgroundSettingsRepository.DEFAULT_ALPHA &&
            cardAlpha == 1f && navBarAlpha == 1f && backgroundBlurDp == 0f &&
            cardCornerRadiusDp == 14f && !liquidGlassGlobal && !miuiGlobal && navBarStyle == "DEFAULT" &&
            popupMenuMaterial == "GLASS" &&
            fontMode == "SYSTEM" && fontScale == 1f && lineHeightScale == 1f

    companion object {
        val Default = AppearanceConfiguration(
            AppThemeMode.AUTO, null, false, ThemePackSelection(), null,
            BackgroundSettingsRepository.DEFAULT_ALPHA, null
        )
    }
}

@Singleton
class ThemePackRepository @Inject constructor(@param:ApplicationContext private val context: Context) {
    private val root = File(context.filesDir, "appearance-packs")
    private val registryFile = File(context.filesDir, "plugin-registry.json")
    private val mutex = Mutex()
    private var recovered = false
    private val resolvedJournal = MutableStateFlow<Pair<String, ThemePackSelection>?>(null)

    private companion object {
        val PENDING = stringPreferencesKey("theme_pack_pending")
        const val DETAIL_FILE = "pack.json"
        const val BACKGROUND_FILE = "background.png"
        const val STARTUP_BACKGROUND_FILE = "background-preview.png"
        const val TAG = "ThemePackRepository"
        const val MAX_STARTUP_BACKGROUND_EDGE = 480
        val WIDE_STARTUP_ICON_KEYS = setOf("navigation.browser", "navigation.settings", "drawer.search")
        val PLUGIN_ID = Regex("^[a-z][a-z0-9-]{0,31}\\.[a-z][a-z0-9-]{0,31}$")
        val THEME_ID = Regex("^[A-Za-z][A-Za-z0-9_-]{0,63}$")
        val REVISION = Regex("^[a-f0-9-]{36}$")
    }

    internal val preferences = flow {
        mutex.withLock { recoverLocked() }
        emitAll(combine(context.themeDataStore.data, resolvedJournal) { prefs, resolved ->
            if (resolved != null && prefs[PENDING] == resolved.first) {
                prefs.toMutablePreferences().also { writeSelection(it, resolved.second) }
            } else prefs
        })
    }.flowOn(Dispatchers.IO)

    internal val appearanceFlow = preferences.map(::configuration)
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    private fun configuration(prefs: Preferences): AppearanceConfiguration {
        val selected = readSelection(prefs).let { stored ->
            stored.copy(packs = stored.packs.filterValues {
                packDir(it.pluginId, it.revision, it.themeId)?.resolve(DETAIL_FILE)?.isFile == true
            })
        }
        val background = selected.packs[ThemePackSlot.BACKGROUND]
        val packagedImage = background?.let { asset(it, it.spec.background?.file) }
        val activeSelection = if (background != null && packagedImage == null) {
            selected.reset(ThemePackSlot.BACKGROUND)
        } else selected
        // 个人图文件已不存在（被清/备份还原路径对不上）时不进
        // backgroundPath：此前路径非空、页面透明、设置显示已设置，
        // 却永远画不出图。失效路径按未设置处理。
        val personalImage = prefs[BACKGROUND_IMAGE_KEY]
            ?.takeIf { java.io.File(it).isFile }
        val activePersonalImage = personalImage.takeUnless { prefs[PERSONAL_BACKGROUND_HIDDEN_KEY] == true }
        val personalAlpha = (prefs[BACKGROUND_ALPHA_KEY] ?: BackgroundSettingsRepository.DEFAULT_ALPHA)
            .coerceIn(BackgroundSettingsRepository.MIN_ALPHA, BackgroundSettingsRepository.MAX_ALPHA)
        return AppearanceConfiguration(
            mode = prefs.appThemeMode(),
            presetId = prefs[THEME_PRESET_KEY],
            dynamicColor = prefs[DYNAMIC_COLOR_KEY] == true,
            selection = activeSelection,
            backgroundPath = packagedImage?.absolutePath ?: activePersonalImage,
            backgroundAlpha = if (packagedImage != null) {
                selected.backgroundOpacity ?: background?.spec?.background?.opacity ?: personalAlpha
            } else personalAlpha,
            startupBackgroundPath = if (packagedImage != null) background?.let { asset(it, STARTUP_BACKGROUND_FILE)?.absolutePath } else null,
            terminalThemeId = prefs[TERMINAL_THEME_KEY],
            personalBackgroundPath = personalImage,
            cardAlpha = (prefs[CARD_ALPHA_KEY] ?: 1f).coerceIn(0.3f, 1f),
            backgroundBlurDp = (prefs[BACKGROUND_BLUR_KEY] ?: 0f).coerceIn(0f, 24f),
            navBarAlpha = (prefs[NAV_BAR_ALPHA_KEY] ?: 1f).coerceIn(0.4f, 1f),
            cardCornerRadiusDp = (prefs[CARD_CORNER_RADIUS_KEY] ?: 14f).coerceIn(0f, 28f),
            customPrimary = prefs[CUSTOM_PRIMARY_KEY] ?: "#2563EB",
            customSecondary = prefs[CUSTOM_SECONDARY_KEY] ?: "#0284C7",
            customTertiary = prefs[CUSTOM_TERTIARY_KEY] ?: "#16A34A",
            customBackground = prefs[CUSTOM_BACKGROUND_KEY] ?: "#F4F5F7",
            liquidGlassGlobal = prefs[LIQUID_GLASS_GLOBAL_KEY] == true,
            miuiGlobal = prefs[MIUI_GLOBAL_KEY] ?: isXiaomiFamilyDevice(), // 小米系首启默认开 MIUI，用户关过后存 false 不再覆盖
            navBarStyle = prefs[NAV_BAR_STYLE_KEY] ?: "DEFAULT",
            popupMenuMaterial = prefs[POPUP_MENU_MATERIAL_KEY] ?: "GLASS",
            fontMode = prefs[FONT_MODE_KEY] ?: "SYSTEM",
            fontScale = (prefs[FONT_SCALE_KEY] ?: 1f).coerceIn(0.85f, 1.3f),
            lineHeightScale = (prefs[FONT_LINE_HEIGHT_SCALE_KEY] ?: 1f).coerceIn(0.9f, 1.5f)
        )
    }

    internal fun terminalPack(prefs: Preferences): PreparedThemePack? = readSelection(prefs).packs[ThemePackSlot.TERMINAL]
        ?.takeIf { packDir(it.pluginId, it.revision, it.themeId)?.resolve(DETAIL_FILE)?.isFile == true }

    internal fun editorPack(prefs: Preferences): PreparedThemePack? = readSelection(prefs).packs[ThemePackSlot.EDITOR]
        ?.takeIf { packDir(it.pluginId, it.revision, it.themeId)?.resolve(DETAIL_FILE)?.isFile == true }

    internal fun startupIconSet(selection: ThemePackSelection, dark: Boolean, widthDp: Int): ThemeIconSet {
        val keys = if (windowWidthClassOf(widthDp) == WindowWidthClass.EXPANDED) {
            STARTUP_THEME_ICON_KEYS + WIDE_STARTUP_ICON_KEYS
        } else STARTUP_THEME_ICON_KEYS
        return iconSet(selection, dark, keys)
    }

    private fun iconSet(selection: ThemePackSelection, dark: Boolean, preload: Set<String>): ThemeIconSet {
        val pack = selection.packs[ThemePackSlot.ICONS]
        val entries = pack?.spec?.icons.orEmpty()
        val colors = pack?.spec?.iconColors?.let { if (dark) it.dark else it.light }
        return ThemeIconSet(
            entries = entries.filterKeys { it in THEME_ICON_KEYS }.mapValues { (key, icon) ->
                val file = pack?.let { asset(it, icon.file, checkExists = false) }
                val tint = if (dark) icon.darkColor else icon.lightColor
                val bitmap = if (key in preload) decode(file) else null
                ThemeIconEntry(bitmap = bitmap, file = file, tint = tint?.let(::themePackColor))
            },
            colors = mapOf(
                ThemeIconRole.NORMAL to colors?.normal,
                ThemeIconRole.MUTED to colors?.muted,
                ThemeIconRole.SELECTED to colors?.selected
            ).mapNotNull { (key, value) -> value?.let { key to themePackColor(it) } }.toMap()
        )
    }

    internal fun startupBackground(config: AppearanceConfiguration): ImageBitmap? =
        if (config.backgroundAlpha > 0f) decode(config.startupBackgroundPath?.let(::File)) else null

    fun prepare(pluginId: String, revision: String, root: File, packs: Map<String, ThemePackSpec>): Map<String, PreparedThemePack> {
        if (packs.isEmpty()) return emptyMap()
        val generation = generationDir(pluginId, revision) ?: throw IOException("Invalid theme revision")
        try {
            return packs.mapValues { (themeId, spec) ->
                val dir = packDir(pluginId, revision, themeId) ?: throw IOException("Invalid theme ID")
                if (!dir.mkdirs()) throw IOException("Unable to prepare theme assets")
                val normalized = spec.copy(
                    icons = spec.icons.entries.withIndex().associate { (index, entry) ->
                        val name = entry.value.file?.let { path ->
                            "icon-$index.png".also { target ->
                                val source = ThemePackAssetReader.iconAsset(root, path)
                                val bitmap = readImage(source, icon = true)
                                try { writeImage(bitmap, File(dir, target), 96) } finally { bitmap.recycle() }
                            }
                        }
                        entry.key to entry.value.copy(file = name)
                    },
                    background = spec.background?.let { background ->
                        val bitmap = readImage(ThemePackAssetReader.backgroundAsset(root, background.file), icon = false)
                        try {
                            writeImage(bitmap, File(dir, BACKGROUND_FILE), 1440)
                            writeImage(bitmap, File(dir, STARTUP_BACKGROUND_FILE), MAX_STARTUP_BACKGROUND_EDGE)
                        } finally { bitmap.recycle() }
                        background.copy(file = BACKGROUND_FILE)
                    }
                )
                val prepared = PreparedThemePack(pluginId, themeId, revision, normalized)
                File(dir, DETAIL_FILE).writeText(Json.encodeToString(prepared))
                prepared
            }
        } catch (e: Exception) {
            generation.deleteRecursively()
            throw if (e is IOException) e else IOException("Unable to prepare theme assets", e)
        }
    }

    fun loadPrepared(pluginId: String, revision: String, themeId: String): PreparedThemePack? {
        val file = packDir(pluginId, revision, themeId)?.resolve(DETAIL_FILE) ?: return null
        return runCatching { Json.decodeFromString<PreparedThemePack>(file.readText()) }.getOrNull()
            ?.takeIf { it.pluginId == pluginId && it.revision == revision && it.themeId == themeId }
    }

    fun prunePrepared(pluginId: String, keepRevision: String?) {
        if (!PLUGIN_ID.matches(pluginId)) return
        runCatching {
            val dir = File(root, pluginId)
            if (keepRevision == null) dir.deleteRecursively()
            else dir.listFiles().orEmpty().filter { REVISION.matches(it.name) && it.name != keepRevision }.forEach { it.deleteRecursively() }
        }
    }

    fun pruneStalePrepared(installed: Map<String, String>) {
        root.listFiles().orEmpty().filter { PLUGIN_ID.matches(it.name) }.forEach {
            prunePrepared(it.name, installed[it.name])
        }
    }

    suspend fun <T> commitPluginChange(pluginId: String, available: Map<String, PreparedThemePack>, commit: () -> T): T =
        withContext(NonCancellable + Dispatchers.IO) {
            mutex.withLock {
                requireRecoveredLocked()
                val previous = readSelection(context.themeDataStore.data.first())
                val next = previous.reconcile(pluginId, available)
                if (next == previous) return@withLock commit()
                val previousRevision = previous.packs.values.first { it.pluginId == pluginId }.revision
                val pending = PendingThemeChange(
                    UUID.randomUUID().toString(), pluginId, previousRevision, available.values.firstOrNull()?.revision, next
                )
                val encoded = Json.encodeToString(pending)
                context.themeDataStore.edit { it[PENDING] = encoded }
                val result = try {
                    commit()
                } catch (e: Exception) {
                    finishChange(encoded, previous)
                    throw e
                }
                finishChange(encoded, next)
                result
            }
        }

    private suspend fun finishChange(encoded: String, selection: ThemePackSelection) {
        // 插件记录已决定使用哪一代资源，界面不应等第二次写盘才切换。
        resolvedJournal.value = encoded to selection
        recovered = try {
            context.themeDataStore.edit {
                writeSelection(it, selection)
                it.remove(PENDING)
            }
            true
        } catch (e: IOException) {
            FileLogger.w(TAG, "Appearance transaction will be recovered", e)
            false
        }
    }

    private suspend fun recoverLocked() {
        if (recovered) return
        // 旧版背景不透明度上限 0.2（滑块 100%=0.2、默认存 0.15）：升级后
        // 按新口径只剩 15% 不透明，壁纸若有若无且用户不重选图永远不抬升。
        // 一次性迁移：存量 alpha 在 (0,0.2] 且有个人图时乘 5 还原旧滑块
        // 百分比（0.15->75%）；迁移后用户再拖到低值按新口径原样保留。
        val initialPrefs = context.themeDataStore.data.first()
        if (initialPrefs[BACKGROUND_ALPHA_MIGRATED_KEY] != true) {
            context.themeDataStore.edit { prefs ->
                val alpha = prefs[BACKGROUND_ALPHA_KEY]
                if (alpha != null && alpha > 0f && alpha <= 0.2f &&
                    prefs[BACKGROUND_IMAGE_KEY] != null
                ) {
                    prefs[BACKGROUND_ALPHA_KEY] = (alpha * 5f).coerceIn(0f, 1f)
                }
                prefs[BACKGROUND_ALPHA_MIGRATED_KEY] = true
            }
        }
        val prefs = context.themeDataStore.data.first()
        val encoded = prefs[PENDING]
        if (encoded != null) {
            val resolved = resolvedJournal.value?.takeIf { it.first == encoded }?.second
            val pending = decodeValue<PendingThemeChange>(encoded)
            val selection = if (resolved != null) resolved else if (pending != null) {
                val store = PluginRegistryStore(registryFile)
                val record = store.load().firstOrNull { it.id == pending.pluginId }
                when {
                    store.loadFailed || record == null -> readSelection(prefs).reconcile(pending.pluginId, emptyMap())
                    pending.wasCommitted(record.enabled, record.installRevision) -> pending.selection
                    else -> readSelection(prefs)
                }
            } else readSelection(prefs)
            finishChange(encoded, selection)
        } else recovered = true
    }

    private suspend fun requireRecoveredLocked() {
        recoverLocked()
        if (!recovered) throw IOException("Pending appearance transaction could not be saved")
    }

    suspend fun apply(pack: PreparedThemePack, slots: Set<ThemePackSlot>) {
        editAppearance { prefs ->
            writeSelection(prefs, readSelection(prefs).applying(pack, slots))
            if (ThemePackSlot.APP in slots && pack.spec.supplies(ThemePackSlot.APP) && isDynamicColorSupported) {
                prefs.remove(DYNAMIC_COLOR_KEY)
            }
            if (ThemePackSlot.PERSONALIZATION in slots) {
                pack.spec.personalization?.let { applyPersonalization(prefs, it, appSlotApplied = ThemePackSlot.APP in slots && pack.spec.supplies(ThemePackSlot.APP)) }
            }
        }
    }

    /** 主题包个性化逐项落盘：只写包里提供的项，未提供的保持用户当前值。 */
    private fun applyPersonalization(
        prefs: MutablePreferences,
        p: com.hulicode.core.theme.ThemePackPersonalization,
        appSlotApplied: Boolean
    ) {
        p.cardAlpha?.let { prefs[CARD_ALPHA_KEY] = it.coerceIn(0.3f, 1f) }
        p.navBarAlpha?.let { prefs[NAV_BAR_ALPHA_KEY] = it.coerceIn(0.4f, 1f) }
        p.backgroundBlurDp?.let { prefs[BACKGROUND_BLUR_KEY] = it.coerceIn(0f, 24f) }
        p.cardCornerRadiusDp?.let { prefs[CARD_CORNER_RADIUS_KEY] = it.coerceIn(0f, 28f) }
        // 互斥：包内双开时 MIUI 优先；只开一个时关掉另一个，避免与当前值叠加双开。
        when {
            p.miuiGlobal == true -> {
                prefs[MIUI_GLOBAL_KEY] = true
                prefs[LIQUID_GLASS_GLOBAL_KEY] = false
            }
            p.liquidGlassGlobal == true -> {
                prefs[LIQUID_GLASS_GLOBAL_KEY] = true
                prefs[MIUI_GLOBAL_KEY] = false
            }
            else -> {
                p.liquidGlassGlobal?.let { prefs[LIQUID_GLASS_GLOBAL_KEY] = it }
                p.miuiGlobal?.let { prefs[MIUI_GLOBAL_KEY] = it }
            }
        }
        p.navBarStyle?.let { prefs[NAV_BAR_STYLE_KEY] = it }
        p.popupMenuMaterial?.let { prefs[POPUP_MENU_MATERIAL_KEY] = it }
        p.themeMode?.let { prefs[THEME_MODE_KEY] = it }
        p.fontMode?.let { prefs[FONT_MODE_KEY] = it }
        p.fontScale?.let { prefs[FONT_SCALE_KEY] = it.coerceIn(0.85f, 1.3f) }
        p.lineHeightScale?.let { prefs[FONT_LINE_HEIGHT_SCALE_KEY] = it.coerceIn(0.9f, 1.5f) }
        // backgroundAlpha 只作用于个人背景图（见 ThemePackPersonalization 注释）：
        // 不能写进主题包背景槽位的 opacity 覆盖包自带值，否则整套判定与包背景都被改掉。
        p.backgroundAlpha?.let { prefs[BACKGROUND_ALPHA_KEY] = it.coerceIn(0f, 1f) }
        // 生效优先级：主题包 App 色板 > 动态取色 > 配色方案/自定义四色。
        // 同时应用 App 槽位时，包内 presetId / dynamicColor=true 不落盘，
        // 免得日后移除 App 槽位时旧方案突然生效；四色只存下供日后切自定义时用。
        val switchesToCustom = !appSlotApplied &&
            (p.presetId == com.hulicode.core.theme.CUSTOM_THEME_PRESET_ID ||
                (p.presetId == null && p.customColors().isNotEmpty()))
        if (switchesToCustom) {
            // 切到自定义时包里没给的色位清回默认，不能启用用户此前存的旧四色凑数；
            // preset=custom 且四色全缺时即整套回默认四色。
            if (p.customPrimary == null) prefs.remove(CUSTOM_PRIMARY_KEY)
            if (p.customSecondary == null) prefs.remove(CUSTOM_SECONDARY_KEY)
            if (p.customTertiary == null) prefs.remove(CUSTOM_TERTIARY_KEY)
            if (p.customBackground == null) prefs.remove(CUSTOM_BACKGROUND_KEY)
        }
        p.customPrimary?.let { prefs[CUSTOM_PRIMARY_KEY] = it }
        p.customSecondary?.let { prefs[CUSTOM_SECONDARY_KEY] = it }
        p.customTertiary?.let { prefs[CUSTOM_TERTIARY_KEY] = it }
        p.customBackground?.let { prefs[CUSTOM_BACKGROUND_KEY] = it }
        when {
            appSlotApplied -> Unit
            p.presetId != null -> prefs[THEME_PRESET_KEY] = p.presetId
            // 只带自定义四色、没带 App 配色时切到自定义方案让四色生效。
            p.customColors().isNotEmpty() ->
                prefs[THEME_PRESET_KEY] = com.hulicode.core.theme.CUSTOM_THEME_PRESET_ID
        }
        when {
            p.dynamicColor == true && !appSlotApplied && isDynamicColorSupported ->
                prefs[DYNAMIC_COLOR_KEY] = true
            p.dynamicColor == false -> prefs.remove(DYNAMIC_COLOR_KEY)
            // 包明确给了配色方案/四色却没提动态取色时关掉动态取色，
            // 否则方案落盘了却被莫奈取色盖住、看起来没生效。
            !appSlotApplied && (p.presetId != null || p.customColors().isNotEmpty()) ->
                prefs.remove(DYNAMIC_COLOR_KEY)
        }
    }

    /**
     * 个性化槽位恢复默认：个性化段能打包的项全部清回默认——含明暗、配色方案、
     * 动态取色、自定义四色与背景不透明度（个人值 + 主题包背景槽位覆盖值），
     * 否则包写入的这些值在选「默认个性化」后仍残留生效。
     */
    internal fun resetPersonalization(prefs: MutablePreferences) {
        prefs.remove(CARD_ALPHA_KEY)
        prefs.remove(NAV_BAR_ALPHA_KEY)
        prefs.remove(BACKGROUND_BLUR_KEY)
        prefs.remove(CARD_CORNER_RADIUS_KEY)
        prefs.remove(LIQUID_GLASS_GLOBAL_KEY)
        prefs.remove(MIUI_GLOBAL_KEY)
        prefs.remove(POPUP_MENU_MATERIAL_KEY)
        prefs.remove(NAV_BAR_STYLE_KEY)
        prefs.remove(FONT_MODE_KEY)
        // 自定义字体路径/名称一并清：只清模式时旧路径残留，
        // 日后切回自定义会复活已重置的字体。
        prefs.remove(CUSTOM_FONT_PATH_KEY)
        prefs.remove(CUSTOM_FONT_NAME_KEY)
        prefs.remove(FONT_SCALE_KEY)
        prefs.remove(FONT_LINE_HEIGHT_SCALE_KEY)
        prefs.remove(THEME_MODE_KEY)
        prefs.remove(DARK_THEME_KEY)
        prefs.remove(THEME_PRESET_KEY)
        prefs.remove(DYNAMIC_COLOR_KEY)
        prefs.remove(CUSTOM_PRIMARY_KEY)
        prefs.remove(CUSTOM_SECONDARY_KEY)
        prefs.remove(CUSTOM_TERTIARY_KEY)
        prefs.remove(CUSTOM_BACKGROUND_KEY)
        prefs.remove(BACKGROUND_ALPHA_KEY)
        val selection = readSelection(prefs)
        if (selection.backgroundOpacity != null) {
            writeSelection(prefs, selection.copy(backgroundOpacity = null))
        }
    }

    /** 个人背景图是否被隐藏（图文件保留、只是不展示）；appControl 快照/写入共用。 */
    internal val personalBackgroundHiddenFlow = preferences
        .map { it[PERSONAL_BACKGROUND_HIDDEN_KEY] == true }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    /** 某槽位恢复内置来源（只清该槽位选择，不动个人背景隐藏标记等其它偏好）。 */
    internal suspend fun resetSlot(slot: ThemePackSlot) {
        editAppearance { prefs ->
            resetSelection(prefs, slot)
            if (slot == ThemePackSlot.PERSONALIZATION) resetPersonalization(prefs)
        }
    }

    internal suspend fun useDefaultPersonalization() = resetSlot(ThemePackSlot.PERSONALIZATION)

    /** 隐藏/恢复个人背景图展示，不删图文件、不清主题包背景槽位。 */
    internal suspend fun setPersonalBackgroundHidden(hidden: Boolean) {
        editAppearance { prefs ->
            if (hidden) prefs[PERSONAL_BACKGROUND_HIDDEN_KEY] = true
            else prefs.remove(PERSONAL_BACKGROUND_HIDDEN_KEY)
        }
    }

    internal suspend fun useBuiltInIcons() {
        editAppearance { resetSelection(it, ThemePackSlot.ICONS) }
    }

    internal suspend fun useBuiltInEditorTheme() {
        editAppearance { resetSelection(it, ThemePackSlot.EDITOR) }
    }

    internal suspend fun selectBackground(usePersonal: Boolean) {
        editAppearance { prefs ->
            resetSelection(prefs, ThemePackSlot.BACKGROUND)
            if (usePersonal) prefs.remove(PERSONAL_BACKGROUND_HIDDEN_KEY)
            else prefs[PERSONAL_BACKGROUND_HIDDEN_KEY] = true
        }
    }

    internal suspend fun resetSources() {
        editAppearance { it.resetAppearanceSourcePreferences() }
    }

    internal fun resetSelection(prefs: MutablePreferences, slot: ThemePackSlot) {
        writeSelection(prefs, readSelection(prefs).reset(slot))
    }

    internal suspend fun editAppearance(update: (MutablePreferences) -> Unit) = mutex.withLock {
        requireRecoveredLocked()
        context.themeDataStore.edit(update)
    }

    internal fun setBackgroundOpacity(prefs: MutablePreferences, alpha: Float) {
        val selection = readSelection(prefs)
        if (selection.packs[ThemePackSlot.BACKGROUND] != null) {
            writeSelection(prefs, selection.copy(backgroundOpacity = alpha))
        } else prefs[BACKGROUND_ALPHA_KEY] = alpha
    }

    private fun readSelection(prefs: Preferences): ThemePackSelection =
        decodeValue<ThemePackSelection>(prefs[THEME_PACK_SELECTION_KEY]) ?: ThemePackSelection()

    private fun writeSelection(prefs: MutablePreferences, selection: ThemePackSelection) {
        if (selection == ThemePackSelection()) prefs.remove(THEME_PACK_SELECTION_KEY)
        else prefs[THEME_PACK_SELECTION_KEY] = Json.encodeToString(selection)
    }

    private inline fun <reified T> decodeValue(value: String?): T? = try {
        value?.let { Json.decodeFromString<T>(it) }
    } catch (_: SerializationException) {
        null
    }

    private fun generationDir(pluginId: String, revision: String): File? =
        if (PLUGIN_ID.matches(pluginId) && REVISION.matches(revision)) File(root, "$pluginId/$revision") else null

    private fun packDir(pluginId: String, revision: String, themeId: String): File? =
        generationDir(pluginId, revision)?.takeIf { THEME_ID.matches(themeId) }?.resolve(themeId)

    private fun asset(pack: PreparedThemePack, name: String?, checkExists: Boolean = true): File? = name
        ?.takeIf { '/' !in it && '\\' !in it && it.endsWith(".png") }
        ?.let { packDir(pack.pluginId, pack.revision, pack.themeId)?.resolve(it) }
        ?.takeUnless { checkExists && !it.isFile }

    private fun decode(file: File?): ImageBitmap? = file?.let {
        runCatching { BitmapFactory.decodeFile(it.absolutePath)?.asImageBitmap() }.getOrNull()
    }

    private fun readImage(file: File, icon: Boolean): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        val maxEdge = if (icon) 256 else 8192
        val validType = bounds.outMimeType == "image/png" || bounds.outMimeType == "image/webp" ||
            (!icon && bounds.outMimeType == "image/jpeg")
        if (!validType || width !in 1..maxEdge || height !in 1..maxEdge || width.toLong() * height > 24_000_000L) {
            throw IOException("Invalid theme image: ${file.name}")
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = if (icon) 1 else sampleSize(width, height, 1440) }
        val bitmap = BitmapFactory.decodeFile(file.absolutePath, opts) ?: throw IOException("Unable to decode ${file.name}")
        if (icon && !bitmap.hasAlpha()) {
            bitmap.recycle()
            throw IOException("Theme icons must support transparency: ${file.name}")
        }
        return bitmap
    }

    private fun writeImage(bitmap: Bitmap, target: File, maxEdge: Int) {
        val scale = maxEdge.toFloat() / maxOf(bitmap.width, bitmap.height)
        val scaled = if (scale >= 1f) bitmap else Bitmap.createScaledBitmap(
            bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1), true
        )
        try {
            target.outputStream().use {
                if (!scaled.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("Unable to encode ${target.name}")
            }
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    private fun sampleSize(width: Int, height: Int, edge: Int): Int {
        var size = 1
        while (maxOf(width, height) / size > edge * 2) size *= 2
        return size
    }
}

/** 小米系判定（首启默认开全局 MIUI 用）。 */
internal fun isXiaomiFamilyDevice(): Boolean {
    val m = android.os.Build.MANUFACTURER.orEmpty().lowercase()
    val b = android.os.Build.BRAND.orEmpty().lowercase()
    return m.contains("xiaomi") || b in setOf("xiaomi", "redmi", "poco")
}
