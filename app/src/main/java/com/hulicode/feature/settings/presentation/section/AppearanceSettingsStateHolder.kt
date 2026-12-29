package com.hulicode.feature.settings.presentation.section

import android.net.Uri
import com.hulicode.core.theme.ThemePackSlot
import com.hulicode.feature.plugin.domain.PluginManager
import com.hulicode.feature.plugin.domain.PluginTheme
import com.hulicode.feature.settings.data.repository.AppearanceConfiguration
import com.hulicode.feature.settings.data.repository.BackgroundSettingsRepository
import com.hulicode.feature.settings.data.repository.FontSettingsRepository
import com.hulicode.feature.settings.data.repository.NavBarStyleRepository
import com.hulicode.feature.settings.domain.model.NavBarStyle
import com.hulicode.feature.settings.domain.model.FontMode
import com.hulicode.feature.settings.domain.model.FontSettings
import com.hulicode.feature.settings.data.repository.ThemePackRepository
import com.hulicode.feature.settings.data.repository.ThemeSettingsRepository
import com.hulicode.feature.settings.domain.model.AppThemeMode
import com.hulicode.feature.terminal.data.repository.TerminalSettingsRepository
import com.hulicode.feature.terminal.domain.model.TerminalSettings
import dagger.hilt.android.scopes.ViewModelScoped
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@ViewModelScoped
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AppearanceSettingsStateHolder @Inject constructor(
    private val themeSettingsRepository: ThemeSettingsRepository,
    private val themePacks: ThemePackRepository,
    private val pluginManager: PluginManager,
    private val backgroundSettingsRepository: BackgroundSettingsRepository,
    private val terminalSettingsRepository: TerminalSettingsRepository,
    private val fontSettingsRepository: FontSettingsRepository,
    private val navBarStyleRepository: NavBarStyleRepository
) : SectionStateHolder() {
    private companion object {
        /** 背景透明度停止拖动后的落盘延迟。 */
        const val BACKGROUND_ALPHA_WRITE_DEBOUNCE_MS = 80L
    }

    /** 终端个性化配置。 */
    lateinit var terminalSettings: StateFlow<TerminalSettings>
        private set

    fun setTerminalTheme(themeId: String) {
        viewModelScope.launch { terminalSettingsRepository.setThemeId(themeId) }
    }

    fun setTerminalFontSize(sizeSp: Int) {
        viewModelScope.launch { terminalSettingsRepository.setFontSizeSp(sizeSp) }
    }

    fun setTerminalCursorStyle(style: Int) {
        viewModelScope.launch { terminalSettingsRepository.setCursorStyle(style) }
    }

    fun setTerminalFontPath(path: String) {
        viewModelScope.launch { terminalSettingsRepository.setFontPath(path) }
    }

    fun setTerminalShowPluginTabs(enabled: Boolean) {
        viewModelScope.launch { terminalSettingsRepository.setShowPluginTabs(enabled) }
    }

    private val _themeMode = MutableStateFlow(AppThemeMode.AUTO)
    val themeMode: StateFlow<AppThemeMode> = _themeMode.asStateFlow()

    private val _themePresetId = MutableStateFlow<String?>(null)
    val themePresetId: StateFlow<String?> = _themePresetId.asStateFlow()

    private val _dynamicColorEnabled = MutableStateFlow(false)
    val dynamicColorEnabled: StateFlow<Boolean> = _dynamicColorEnabled.asStateFlow()

    internal lateinit var appearance: StateFlow<AppearanceConfiguration>
        private set
    internal lateinit var availableThemePacks: StateFlow<List<PluginTheme>>
        private set
    internal val themePacksLoaded = pluginManager.isLoaded

    /** 全局自定义背景图文件路径（null=未设置），供设置弹窗展示与预览。 */
    private val _backgroundImagePath = MutableStateFlow<String?>(null)
    val backgroundImagePath: StateFlow<String?> = _backgroundImagePath.asStateFlow()

    /** 背景图不透明度（0~0.2，实际范围由 BackgroundSettingsRepository 的 MIN/MAX 决定），实时写 DataStore，全局背景同步变化。 */
    private val _backgroundAlpha = MutableStateFlow(BackgroundSettingsRepository.DEFAULT_ALPHA)
    val backgroundAlpha: StateFlow<Float> = _backgroundAlpha.asStateFlow()

    /** 透明度落盘的节流 job，见 [setBackgroundAlpha]。 */
    private var backgroundAlphaWriteJob: Job? = null

    override fun onAttached() {
        terminalSettings = terminalSettingsRepository.settingsFlow
            .stateIn(viewModelScope, SharingStarted.Eagerly, TerminalSettings())
        appearance = themePacks.appearanceFlow
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppearanceConfiguration.Default)
        availableThemePacks = pluginManager.plugins
            .map { installed -> installed.filter { it.isActive }.flatMap { it.content.themes }.sortedBy { it.spec.name } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

        viewModelScope.launch {
            themeSettingsRepository.themeModeFlow.collectLatest {
                _themeMode.value = it
            }
        }

        viewModelScope.launch {
            themeSettingsRepository.themePresetIdFlow.collectLatest {
                _themePresetId.value = it
            }
        }

        viewModelScope.launch {
            themeSettingsRepository.dynamicColorFlow.collectLatest {
                _dynamicColorEnabled.value = it
            }
        }

        viewModelScope.launch {
            fontSettingsRepository.fontSettingsFlow.collectLatest { _fontSettings.value = it }
        }
        viewModelScope.launch {
            navBarStyleRepository.styleFlow.collectLatest { _navBarStyle.value = it }
        }
        viewModelScope.launch {
            backgroundSettingsRepository.imagePathFlow.collectLatest {
                _backgroundImagePath.value = it
            }
        }

        viewModelScope.launch {
            backgroundSettingsRepository.alphaFlow.collectLatest {
                _backgroundAlpha.value = it
            }
        }
    }

    private val _fontSettings = MutableStateFlow(FontSettings())
    val fontSettings: StateFlow<FontSettings> = _fontSettings.asStateFlow()

    fun setFontMode(mode: FontMode) { viewModelScope.launch { fontSettingsRepository.setMode(mode) } }
    fun importFont(uri: Uri) { viewModelScope.launch { runCatching { fontSettingsRepository.importCustomFont(uri) } } }
    fun clearCustomFont() { viewModelScope.launch { fontSettingsRepository.clearCustomFont() } }
    fun setFontScale(scale: Float) { viewModelScope.launch { fontSettingsRepository.setFontScale(scale) } }
    fun setLineHeightScale(scale: Float) { viewModelScope.launch { fontSettingsRepository.setLineHeightScale(scale) } }

    private val _navBarStyle = MutableStateFlow(NavBarStyle.DEFAULT)
    val navBarStyle: StateFlow<NavBarStyle> = _navBarStyle.asStateFlow()
    fun setNavBarStyle(style: NavBarStyle) { viewModelScope.launch { navBarStyleRepository.setStyle(style) } }

    fun setThemeMode(mode: AppThemeMode) {
        viewModelScope.launch {
            themeSettingsRepository.setThemeMode(mode)
        }
    }

    fun setThemePreset(id: String) {
        viewModelScope.launch {
            themeSettingsRepository.setThemePresetId(id)
        }
    }

    fun setDynamicColorEnabled(enabled: Boolean) {
        viewModelScope.launch {
            themeSettingsRepository.setDynamicColorEnabled(enabled)
        }
    }

    internal fun loadThemePacks() {
        viewModelScope.launch(Dispatchers.IO) { pluginManager.ensureLoaded() }
    }

    internal suspend fun applyThemePack(theme: PluginTheme, slots: Set<ThemePackSlot>): Boolean {
        // 防抖中未落盘的旧值不能在主题包应用后才写入、把包的值覆盖掉。
        discardPendingWrites()
        return pluginManager.applyTheme(theme, slots)
    }

    internal suspend fun selectAppearancePreset(id: String): Boolean = updateThemeSource {
        themeSettingsRepository.setThemePresetId(id)
    }

    internal suspend fun selectDynamicAppearance(): Boolean = updateThemeSource {
        themeSettingsRepository.setDynamicColorEnabled(true)
    }

    internal suspend fun useBuiltInIcons(): Boolean = updateThemeSource {
        themePacks.useBuiltInIcons()
    }

    internal suspend fun selectTerminalAppearance(id: String): Boolean = updateThemeSource {
        terminalSettingsRepository.setThemeId(id)
    }

    internal suspend fun useBuiltInEditorTheme(): Boolean = updateThemeSource {
        themePacks.useBuiltInEditorTheme()
    }

    internal suspend fun useDefaultPersonalization(): Boolean = updateThemeSource {
        discardPendingWrites()
        themePacks.useDefaultPersonalization()
    }

    internal suspend fun selectAppearanceBackground(usePersonal: Boolean): Boolean = updateThemeSource {
        discardPendingWrites()
        themePacks.selectBackground(usePersonal)
    }

    internal suspend fun resetAppearanceSources(): Boolean = updateThemeSource {
        discardPendingWrites()
        themePacks.resetSources()
    }

    private suspend fun updateThemeSource(update: suspend () -> Unit): Boolean = try {
        update()
        true
    } catch (_: IOException) {
        false
    }

    /** 选择新背景图（拷贝到私有目录后替换）。 */
    fun setBackgroundImage(uri: Uri) {
        viewModelScope.launch {
            backgroundSettingsRepository.setBackgroundImage(uri)
        }
    }

    /** 移除背景图。 */
    fun clearBackgroundImage() {
        viewModelScope.launch {
            backgroundSettingsRepository.clearBackground()
        }
    }

    /**
     * 调节背景图透明度（0~0.2，实际范围由 BackgroundSettingsRepository 的 MIN_ALPHA/MAX_ALPHA 决定）。
     *
     * 滑块拖动会连续打进数十个值，DataStore 的写是串行的，逐个落盘会积压出肉眼可见的延迟，
     * 回读又会把整个设置页带着重组。此处只保留最后一个值，停手约 80ms 后写一次。
     */
    fun setBackgroundAlpha(alpha: Float) {
        backgroundAlphaWriteJob?.cancel()
        backgroundAlphaWriteJob = viewModelScope.launch {
            delay(BACKGROUND_ALPHA_WRITE_DEBOUNCE_MS)
            backgroundSettingsRepository.setBackgroundAlpha(alpha)
        }
    }

    // ── 个性化调节 / 自定义配色：防抖落盘，拖动实时预览靠 appearanceFlow 回读 ──
    // 待写项按设置键分别保留：此前共用一个 job，80ms 内先调卡片透明度再调模糊，
    // 前一项会被后一项的 cancel() 直接丢掉（自定义四色连改同样丢色）。
    // 现在新值只覆盖同键旧值，不同键排队在同一轮防抖结束后依次落盘。
    private val pendingPersonalizationWrites = LinkedHashMap<String, suspend () -> Unit>()
    private var personalizationWriteJob: Job? = null
    // 恢复默认/应用主题包时递增：已在执行的旧一轮落盘逐项核对代次，
    // 代次变了就停手，避免旧值在重置之后写回「复活」。
    private var personalizationWriteGeneration = 0

    private var personalizationFlushing = false

    private fun writePersonalization(key: String, block: suspend () -> Unit) {
        pendingPersonalizationWrites[key] = block
        // 正在落盘时不 cancel（会打断进行中的 DataStore 写）：flush 循环会带上新项。
        if (personalizationFlushing) return
        personalizationWriteJob?.cancel()
        val generation = personalizationWriteGeneration
        personalizationWriteJob = viewModelScope.launch {
            delay(BACKGROUND_ALPHA_WRITE_DEBOUNCE_MS)
            flushPendingPersonalization(generation)
        }
    }

    private suspend fun flushPendingPersonalization(generation: Int) {
        personalizationFlushing = true
        try {
            while (generation == personalizationWriteGeneration &&
                pendingPersonalizationWrites.isNotEmpty()
            ) {
                val batch = pendingPersonalizationWrites.values.toList()
                pendingPersonalizationWrites.clear()
                for (block in batch) {
                    if (generation != personalizationWriteGeneration) return
                    block()
                }
            }
        } finally {
            personalizationFlushing = false
        }
    }

    /** 丢弃全部未落盘的防抖写入（背景不透明度 + 个性化），供恢复默认/换整套前调用。 */
    private fun discardPendingWrites() {
        personalizationWriteGeneration++
        pendingPersonalizationWrites.clear()
        personalizationWriteJob?.cancel()
        personalizationWriteJob = null
        backgroundAlphaWriteJob?.cancel()
        backgroundAlphaWriteJob = null
    }

    fun setCardAlpha(alpha: Float) =
        writePersonalization("cardAlpha") { backgroundSettingsRepository.setCardAlpha(alpha) }
    fun setBackgroundBlurDp(dp: Float) =
        writePersonalization("backgroundBlurDp") { backgroundSettingsRepository.setBackgroundBlurDp(dp) }
    fun setNavBarAlpha(alpha: Float) =
        writePersonalization("navBarAlpha") { backgroundSettingsRepository.setNavBarAlpha(alpha) }
    fun setCardCornerRadiusDp(dp: Float) =
        writePersonalization("cardCornerRadiusDp") { backgroundSettingsRepository.setCardCornerRadiusDp(dp) }
    fun setLiquidGlassGlobal(enabled: Boolean) =
        writePersonalization("liquidGlassGlobal") { backgroundSettingsRepository.setLiquidGlassGlobal(enabled) }
    fun setMiuiGlobal(enabled: Boolean) =
        writePersonalization("miuiGlobal") { backgroundSettingsRepository.setMiuiGlobal(enabled) }
    fun setPopupMenuMaterial(material: com.hulicode.core.theme.PopupMenuMaterial) =
        writePersonalization("popupMenuMaterial") { backgroundSettingsRepository.setPopupMenuMaterial(material.name) }
    fun setCustomThemeColor(slot: String, hex: String) =
        writePersonalization("custom:$slot") { backgroundSettingsRepository.setCustomThemeColor(slot, hex) }
}
