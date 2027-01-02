package com.hulicode.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.imeAnimationSource
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow

/**
 * 页面背景（底色 + 自定义背景图）的 Backdrop 录入层，由 MainActivity 注入。
 *
 * 按 Kyant0/AndroidLiquidGlass 的配对用法：被折射的背景单独录入
 * （Modifier.layerBackdrop），玻璃控件在内容层用 Modifier.drawBackdrop
 * 采样它。背景层是静态的（不随滚动/流式输出变化），录入成本与页面
 * 内容无关，不重蹈对话页全屏内容录入层每帧离屏重录的卡顿/闪退；
 * 主底部胶囊仍单独采样页面内容（见 LiquidGlassBottomBar）。
 *
 * 弹层（ModalBottomSheet/Dialog 独立窗口）内会把此值清掉：跨窗口采样
 * 主窗口的 GraphicsLayer 坐标与生命周期都不可靠，弹层内玻璃控件改用
 * [liquidGlassSurface] 的同材质兜底（半透明 + 高光描边），不冒充折射。
 */
val LocalGlassBackdrop = staticCompositionLocalOf<Backdrop?> { null }

/**
 * 玻璃性能分级（弱档卡片专用，强档滑块/水滴/主按钮数量少恒 FULL 不降）：
 * - FULL：memoryClass>256MB，原配方 vibrancy+blur(1dp)+lens(8/16dp)。
 * - REDUCED：memoryClass 129~256MB 或 isLowRamDevice。仍是真液态玻璃，
 *   照常 drawBackdrop 采样静态背景层（含自定义背景图）做折射，只砍最贵
 *   的逐卡 vibrancy、blur 1dp->0.5dp、lens 8/16->6/12dp、高光/阴影略降。
 *   此前这一档被 degradedWeak 直接踢进无 Backdrop 兜底分支，弱档卡面
 *   alpha 0.88~0.98 近实心白，256MB 真机（OPPO PJV110）整页白/灰实心、
 *   背景图被卡面盖没；注释写只砍 blur/vibrancy、lens 减半，代码却整档
 *   退成实心，注释与实现不一致是根因。
 * - FROSTED：仅极低内存 memoryClass<=128MB，或实际堆占用 >=90% 上限
 *   （2 秒缓存判定，防逐卡调用与滚动中频繁翻档）时才真降级：弱档不再
 *   逐卡采样，改半透明磨砂面（alpha 约 0.44~0.52），页面底透明、
 *   背景图仍从卡面下透出，不退实心白卡。堆压力消退后自动回上一档。
 */
private enum class GlassTier { FULL, REDUCED, FROSTED }

private object GlassPerfTier {
    @Volatile
    private var baseTier: GlassTier? = null

    @Volatile
    private var pressureCheckedAtMs: Long = 0L

    @Volatile
    private var heapPressure: Boolean = false

    fun tier(context: android.content.Context): GlassTier {
        val base = baseTier ?: run {
            val am = context.applicationContext
                .getSystemService(android.content.Context.ACTIVITY_SERVICE)
                as? android.app.ActivityManager
            val result = when {
                am == null -> GlassTier.FULL
                am.memoryClass <= 128 -> GlassTier.FROSTED
                am.isLowRamDevice || am.memoryClass <= 256 -> GlassTier.REDUCED
                else -> GlassTier.FULL
            }
            baseTier = result
            result
        }
        if (base == GlassTier.FROSTED) return base
        val now = android.os.SystemClock.uptimeMillis()
        if (now - pressureCheckedAtMs >= 2_000L) {
            pressureCheckedAtMs = now
            val runtime = Runtime.getRuntime()
            val max = runtime.maxMemory()
            val used = runtime.totalMemory() - runtime.freeMemory()
            heapPressure = max > 0 && used.toDouble() / max.toDouble() >= 0.90
        }
        return if (heapPressure) GlassTier.FROSTED else base
    }
}

/**
 * 液态玻璃面：有背景 Backdrop 时真采样折射（上游 LiquidButton 配方
 * vibrancy + blur(2dp) + lens(12dp, 24dp)，tint 只做低透明提亮，
 * 不是整块白雾盖住背景）；无 Backdrop（弹层/预览）时退化为半透明
 * 白/黑面 + 渐变高光描边。调用方不要再叠 .background(白雾) 或
 * 大阴影，否则又变回灰胶囊/白覆盖。
 *
 * @param tintAlpha 折射之上的提亮层不透明度，轨道类取低值、滑块取高值。
 * @param lensScale 折射强度倍率，滑块/水滴取 >1，容器取 1。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Modifier.liquidGlassSurface(
    shape: Shape,
    tintAlpha: Float = 0.25f,
    lensScale: Float = 1f,
    alphaScale: Float = 1f,
    strongRefraction: Boolean = true,
    tintColor: Color? = null,
    // 弹层内磨砂档：容器本身已高不透明（0.94）兜底不透字，卡面可更透
    // 露出弹层磨砂底 + 高光描边，而不是 0.68~0.88 的近实心白面。
    frostedOverlay: Boolean = false,
    highlightAlphaScale: Float = 1f,
    // 高卡（编辑页片段内容等 minLines=8 大输入框组）关折射走磨砂
    // 兜底：卡高接近/超出视口时 drawBackdrop 采样到背景层外区域
    // 整面纯黑（新建提示词页片段内容大黑块），低 tint 压不住。
    refraction: Boolean = true,
    // 整屏抽屉面恰好铺满视口、采样静态背景层不越界，豁免高卡降磨砂；
    // 此前抽屉整高必触发 tallWeak，退成 0.50~0.72 磨砂再叠容器 0.92，
    // 合成近实心白、壁纸只剩百分之几且下层文字 faint 透出（真机截图）。
    allowTallRefraction: Boolean = false
): Modifier {
    // 弹层清理：AlertDialog/Popup/BottomSheet 都是独立窗口，CompositionLocal
    // 会把主窗口 Backdrop 原样带进去，跨窗口采样坐标/生命周期不可靠。
    // 底栏已显式清掉，这里再按窗口父链兜底识别（DialogWindowProvider 或
    // WindowManager 布局参数），所有弹层内的玻璃控件统一走磨砂兜底，
    // 不依赖每个 AlertDialog/Popup 调用点记得手动清。
    val hostView = LocalView.current
    val inOverlayWindow = remember(hostView) { isOverlayWindow(hostView) }
    // 主窗口是否有背景层（弹层内为 false）：高卡/关折射降级磨砂时靠它
    // 区分「主窗口卡面可半透明透壁纸」与「弹层内必须近不透明防透字」，
    // 此前 backdrop 被清成 null 后两者无法区分、长组一律实心白块。
    val hasBackdrop = !inOverlayWindow && LocalGlassBackdrop.current != null
    val backdrop = if (inOverlayWindow || !refraction) null else LocalGlassBackdrop.current
    // 系统性兜底：弱档卡高超过视口 55% 自动降磨砂，不依赖每个
    // 高卡调用点记得关折射。只在翻档时写状态，滚动帧不重组。
    val screenHeightPx = with(LocalDensity.current) {
        LocalConfiguration.current.screenHeightDp.dp.toPx()
    }
    var tallWeak by remember { mutableStateOf(false) }
    val tallGuard = if (!strongRefraction && refraction && !allowTallRefraction) {
        Modifier.onGloballyPositioned { coordinates ->
            val tall = coordinates.size.height > screenHeightPx * 0.55f
            if (tall != tallWeak) tallWeak = tall
        }
    } else Modifier
    // 弱档性能分级见 GlassTier：256MB 档仍真折射只减档，不退实心。
    val glassContext = LocalContext.current
    // Android 12 以下无 RenderEffect blur：弱档按 REDUCED 采样背景。
    val belowBlurApi = android.os.Build.VERSION.SDK_INT < 31
    // REDUCED 仍真采样折射只减档；FROSTED 才走半透明磨砂兜底；
    // API<31 弱档按 REDUCED（无 blur/vibrancy、lens 减半、仍采样背景）。
    val tier = if (strongRefraction) GlassTier.FULL else GlassPerfTier.tier(glassContext)
    val reducedWeak = !strongRefraction && (belowBlurApi || tier == GlassTier.REDUCED)
    val frostedWeak = !strongRefraction && tier == GlassTier.FROSTED
    // 键盘弹出/收起动画期间逐帧位移：每张玻璃卡都重跑 blur+lens 着色器
    // 采样，是全局液态玻璃点输入框卡顿主因。只读动画起止布尔（derivedStateOf
    // 仅在动画开始/结束翻转，不随 inset 逐帧重组），动画期间暂停折射
    // （跳过 vibrancy/blur/lens，保留高光描边与略提 tint 保可读，不回
    // 毛玻璃白雾），动画结束自动恢复真折射。
    val imeDensity = LocalDensity.current
    // imeAnimationSource/Target 是 @Composable getter（且为实验 API），
    // 必须在组合上下文读取后捕获进 derivedStateOf，不能在 lambda 里读。
    val imeAnimationSourceInsets = WindowInsets.imeAnimationSource
    val imeAnimationTargetInsets = WindowInsets.imeAnimationTarget
    val imeAnimating by remember(imeAnimationSourceInsets, imeAnimationTargetInsets, imeDensity) {
        derivedStateOf {
            imeAnimationSourceInsets.getBottom(imeDensity) !=
                imeAnimationTargetInsets.getBottom(imeDensity)
        }
    }
    val light = MaterialTheme.colorScheme.background.luminance() >= 0.5f
    // frostedOverlay 此前只声明未生效：弹层容器已高不透明兜底，
    // 卡面 tint 减半露出磨砂底，不再近实心白面。
    val effectiveTintAlpha = if (frostedOverlay) tintAlpha * 0.5f else tintAlpha
    // tint 不再乘 alphaScale：整层 graphicsLayer 已乘一次，此前双乘使
    // 导航透明度滑杆非线性（navAlpha=0.4 时 tint 只剩 0.064 倍）。
    val tint = tintColor?.copy(alpha = effectiveTintAlpha)
        ?: if (light) Color.White.copy(alpha = effectiveTintAlpha)
        else Color.Black.copy(alpha = effectiveTintAlpha)
    // alphaScale 是导航透明度：必须作用于整个折射面，只乘 tint 时采样层仍不透明、滑块像没用。
    // graphicsLayer 会连内容一起淡，钳下限保图标/文字可读。
    // 导航透明度滑杆范围 0.4~1：此前钳下限 0.65，滑杆后半程无效。
    // 只钳到滑杆本身的下限 0.4，整段行程都有效。
    val surfaceAlpha = if (alphaScale < 1f) Modifier.graphicsLayer { alpha = alphaScale.coerceIn(0.4f, 1f) } else Modifier
    // Kyant lens 只支持 CornerBasedShape，非此类 shape 传入会在绘制期抛
    // UnsupportedOperationException（rc.9 抽屉 RectangleShape 真机崩溃）。
    // RectangleShape 归一为 0 圆角（轮廓不变、保留 lens）；其他非
    // CornerBasedShape（如 GenericShape）保留原轮廓、降级为无 lens。
    val lensSupported = shape is CornerBasedShape || shape == RectangleShape
    val backdropShape = if (shape == RectangleShape) RoundedCornerShape(0.dp) else shape
    return if (backdrop != null && !frostedWeak && !tallWeak) {
        this.then(tallGuard).then(surfaceAlpha).then(
        // 卡片/轨道类同样真折射：此前弱档只 blur(6dp) 无 lens，叠高 tint
        // 就是白毛玻璃（rc.8 首页/对话/设置卡片）；现照 Kyant0 卡片配方
        // vibrancy + blur(2dp) + lens，强度略低于滑块水滴。
        Modifier.drawBackdrop(
            backdrop = backdrop,
            shape = { backdropShape },
            effects = {
                // 性能分级：全局玻璃时列表里每张卡都是一个 drawBackdrop，
                // 滚动时逐卡跑 blur+lens 着色器采样静态背景层，是卡顿主因。
                // 弱档（卡片）blur 2dp->1dp、lens 10/20->8/16dp，边缘折射与
                // 高光保留不回毛玻璃；强档（滑块/水滴/主按钮）保持原配方。
                if (!imeAnimating && !belowBlurApi) {
                    if (!reducedWeak) vibrancy()
                    blur((when {
                        strongRefraction -> 2f
                        reducedWeak -> 0.5f
                        else -> 1f
                    }).dp.toPx())
                }
                if (lensSupported && !imeAnimating) {
                    val lensFactor = when {
                        belowBlurApi -> 0.5f
                        reducedWeak -> 0.75f
                        else -> 1f
                    }
                    lens(
                        (if (strongRefraction) 12f else 8f).dp.toPx() * lensScale * lensFactor,
                        (if (strongRefraction) 24f else 16f).dp.toPx() * lensScale * lensFactor
                    )
                }
            },
            highlight = {
                // 高光只做边缘反光，不再与描边/InnerShadow 三层叠成双框线。
                val base = if (strongRefraction) 0.85f else if (imeAnimating) 0.22f else if (reducedWeak) 0.24f else 0.30f
                Highlight.Default.copy(alpha = base * highlightAlphaScale)
            },
            shadow = { Shadow(alpha = if (imeAnimating) 0.02f else if (strongRefraction) 0.28f else if (reducedWeak) 0.015f else 0.03f) },
            innerShadow = {
                InnerShadow(
                    radius = if (strongRefraction) 5.dp else 3.dp,
                    alpha = (if (strongRefraction) 0.18f else if (reducedWeak) 0.025f else 0.035f) * highlightAlphaScale
                )
            },
            onDrawSurface = { drawRect(if (imeAnimating) tint.copy(alpha = (tint.alpha + 0.08f).coerceAtMost(0.6f)) else tint) }
        ))
    } else {
        // 无 Backdrop 兜底（弹层/抽屉内）：高不透明主题面，不透字；
        // 此前深色只给白 15% 左右，下层文字直接透上来。
        this.then(tallGuard).clip(shape)
            .background(
                // 强档（分段滑块/水滴）兜底用更高一档色阶：此前轨道与滑块
                // 同为 surfaceContainerHigh 只差 alpha，弹层内选中态几乎不可见。
                (tintColor ?: if (strongRefraction) {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                }).copy(
                    // 无 Backdrop 多在弹层/菜单/抽屉：下层是对话文字，
                    // 0.68~0.88 会透字并露出下层边框成横线，兜底近不透明。
                    alpha = if (hasBackdrop && (frostedWeak || tallWeak || !refraction)) {
                        // 主窗口降级磨砂（极低内存/高卡防黑块/显式关折射）：
                        // 背景层就在卡面之后，半透明磨砂让壁纸透出且随卡片
                        // 透明度滑块变化，不再与短组真折射拼成实心白块、
                        // 拖滑块长组纹丝不动。弹层无背景层不走这里。
                        // 长组/极低内存磨砂改吃卡片透明度滑块全程映射
                        // 0.40~0.72：此前 tint 公式实际只在 0.55~0.62 间动，
                        // 滑杆全程只变 0.067 且与短组真折射材质断层。
                        // 与短组真折射低 tint 对齐：此前 0.45~0.72 白面与
                        // 上下短组半透明卡拼成整块色差（AI 配置大白卡）。
                        (0.30f + 0.28f * ((com.hulicode.core.theme.LocalCardAlpha.current
                            .coerceIn(0.3f, 1f) - 0.3f) / 0.7f)) * alphaScale
                    } else if (frostedOverlay || !hasBackdrop && !strongRefraction) {
                        // 弹层内弱档卡面默认按磨砂口径：容器已全不透明兜底
                        // 防透字，卡面再 0.88 起与容器同色成白板贴白卡；
                        // 此前靠调用方记得传 frostedOverlay，21 处仅 3 处传。
                        // 弹层容器本身不透明，卡面可透出磨砂底。
                        ((0.62f + tintAlpha * 0.30f) * alphaScale)
                            .coerceIn(0.62f, 0.90f)
                    } else {
                        ((0.88f + tintAlpha * 0.30f) * alphaScale)
                            .coerceIn(0.88f, 0.98f)
                    }
                )
            )
            // 不再叠描边：高光/内阴影已给边缘，再加 border 就是一圈圈线。
    }
}

/**
 * 全局卡片面：全局液态玻璃开时采样背景真折射（低 tint，卡片透明度滑块
 * 只在 0.06~0.26 间调提亮，不再默认 0.70 白雾）；全局 MIUI 开时照
 * compose-miuix-ui/miuix 的 Card 配方（CardDefaults.CornerRadius=16dp、
 * defaultColors=surfaceContainer 纯色面、squircleSurface 无描边无主题色
 * 微染，靠页面灰底与白卡的明度差分层）；两者都关时用调用方默认卡面色。
 * 此前 MIUI 卡面叠 primary 7% 微染 + primary 18% 描边 + 3dp 阴影 +
 * 至少 20dp 圆角，是凭印象的「主题色卡片」，与 HyperOS 中性面不符。
 * 两开关互斥（仓库层保证），异常双开时 MIUI 优先，与主题层一致。
 */
@Composable
fun Modifier.globalCardSurface(
    shape: Shape,
    defaultColor: Color,
    tintColor: Color? = null,
    frostedOverlay: Boolean = false,
    refraction: Boolean = true,
    alphaScale: Float = 1f,
    // 长设置组豁免高卡降磨砂：组高超屏高 55% 时此前退成白磨砂，
    // 与上下短组真折射半透明卡色差明显（AI 配置整块大白卡）。
    // 设置组可见段在视口内采样静态背景层，与抽屉同理不越界。
    allowTallRefraction: Boolean = false,
    // 语义色面（如用户消息气泡 primaryContainer + onPrimaryContainer 白字）：
    // MIUI 中性卡面覆盖会把底色换成浅灰 secondaryContainer，白字压浅灰
    // 几乎看不见（rc.50 真机）。这类面在 MIUI 下保持调用方语义色实色，
    // 不吃中性覆盖、也不吃壁纸卡面 alpha，保证字底对比。
    semanticSurface: Boolean = false
): Modifier {
    val miui = com.hulicode.core.theme.LocalMiuiGlobal.current
    val glass = com.hulicode.core.theme.LocalLiquidGlassGlobal.current
    return when {
        // miuix Card 无外阴影无描边，靠明度差分层；阴影轮廓在
        // 自定义背景/灰底上会成一圈线。
        miui && semanticSurface -> clip(shape)
            .background(defaultColor.copy(alpha = defaultColor.alpha * alphaScale))
        miui -> clip(shape)
            // 带 tint 的卡（置顶会话等）在 MIUI 下用中性灰 secondaryContainer
            // 区分，不叠主题色微染，照 miuix 选中 pill 口径。
            .background(
                (if (tintColor != null) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.surfaceContainer).copy(
                    // 与主题层 miuiCardAlpha 同口径：有自定义背景图时
                    // （MIUI 下 background.alpha<1 只可能来自背景图，
                    // 玻璃已被互斥关掉）卡面 alpha 吃卡片透明度滑块并
                    // 钳 0.82~0.94，背景图在间隙全露、卡面下 faint 透出，
                    // 不再整页纯色卡面把背景图盖到只剩 8dp 间隙细条
                    // （rc.30 真机仍报失效）；无背景图时维持原公式，
                    // 滑块低档微微透出 miuix 灰底/黑底、默认纯色面。
                    alpha = (if (MaterialTheme.colorScheme.background.alpha < 1f) {
                        // 与主题层 miuiCardAlpha 同映射 0.80~0.94：此前
                        // 0.52~0.80 白卡半透、很多地方白得透明（真机）。
                        0.80f + 0.14f * ((com.hulicode.core.theme.LocalCardAlpha.current
                            .coerceIn(0.3f, 1f) - 0.3f) / 0.7f)
                    } else {
                        // 无壁纸纯色不变，与主题层语义卡面恒 1 统一；此前
                        // 0.79~1.0 透灰底，同一页两种卡拖滑块一个变一个不变。
                        1f
                    }) * alphaScale
                )
            )
        glass -> liquidGlassSurface(
            shape,
            // tint 映射放大 0.11~0.32：此前 0.088~0.20 滑杆效果弱，
            // 且与外观预览语义卡面 0.20~0.68 透度不一致。
            tintAlpha = 0.02f + 0.30f * com.hulicode.core.theme.LocalCardAlpha.current,
            strongRefraction = false,
            tintColor = tintColor,
            frostedOverlay = frostedOverlay,
            refraction = refraction,
            alphaScale = alphaScale,
            allowTallRefraction = allowTallRefraction
        )
        else -> clip(shape).background(defaultColor.copy(alpha = defaultColor.alpha * alphaScale))
    }
}

/**
 * 全站顶栏统一材质：与对话顶栏/输入框同一 [globalCardSurface] 口径。
 * 全局液态玻璃采样背景真折射、低 tint 透明露出背景图；全局 MIUI
 * 纯色面；默认档保持近不透明 surface。所有 TopAppBar/整宽顶栏都
 * 挂本修饰符且容器色设 Transparent，禁止再用 settingsPageBackground
 * 或 0.97 高不透明色把顶栏刷成一块白底（设置页截图）。
 */
@Composable
fun Modifier.globalTopBarSurface(): Modifier = globalCardSurface(
    RectangleShape,
    MaterialTheme.colorScheme.surface.copy(
        alpha = maxOf(MaterialTheme.colorScheme.surface.alpha, 0.92f)
    ),
    // 顶栏吃导航透明度滑杆：此前只吃卡片透明度，拖导航滑杆顶栏不动。
    alphaScale = com.hulicode.core.theme.LocalNavBarAlpha.current
)

/** 全局 MIUI 时卡片圆角照 miuix CardDefaults.CornerRadius 固定 16dp，其余用调用方圆角。 */
@Composable
fun globalCardCornerDp(defaultDp: Float): Float =
    if (com.hulicode.core.theme.LocalMiuiGlobal.current) 16f else defaultDp

/**
 * 全局主按钮：页面级主操作（新建对话等）统一走这里，不要再裸用 Material3
 * Button——裸 Button 恒 primary 实心蓝，开全局液态玻璃时整页玻璃唯独它
 * 一块实心蓝（rc.12 对话页右上角「新建对话」）。
 * - 全局液态玻璃：采样背景真折射 + 高光，primary 低透明 tint 提亮，
 *   文字用 onSurface（玻璃面明暗随背景，onPrimary 白字在浅色玻璃上看不清）；
 * - 全局 MIUI：照 compose-miuix-ui/miuix Button——primary 实心面、白字、
 *   16dp 圆角（miuix ButtonDefaults.CornerRadius），不用胶囊；
 * - 两者都关：原 Material 主按钮观感（primary 实心胶囊 + onPrimary）。
 * 两开关互斥，异常双开时 MIUI 优先，与卡片/导航口径一致。
 */
@Composable
fun GlobalPrimaryButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit
) {
    val miui = com.hulicode.core.theme.LocalMiuiGlobal.current
    val glass = com.hulicode.core.theme.LocalLiquidGlassGlobal.current
    val shape = if (miui) RoundedCornerShape(16.dp) else RoundedCornerShape(50)
    val primary = MaterialTheme.colorScheme.primary
    val miuiTokens = com.hulicode.core.theme.LocalMiuiTokens.current
    val surface = when {
        // A1/A2：MIUI 禁用主按钮照 miuix disabledPrimaryButton 实色，
        // 不再 primary 叠 alpha 0.5。
        miui && !enabled -> Modifier.clip(shape).background(miuiTokens.disabledPrimaryButton)
        miui -> Modifier.clip(shape).background(primary)
        glass -> Modifier.liquidGlassSurface(
            shape,
            tintAlpha = 0.30f,
            strongRefraction = true,
            tintColor = primary
        )
        else -> Modifier.clip(shape).background(primary)
    }
    // 弹层内无 Backdrop 兜底是 primary 实心面，文字须 onPrimary；
    // 真折射时才用 onSurface（浅色玻璃上白字看不清）。
    val inOverlay = LocalGlassBackdrop.current == null
    val contentColor = if (miui && !enabled) {
        miuiTokens.disabledOnPrimaryButton
    } else if (!miui && glass && !inOverlay) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onPrimary
    }
    CompositionLocalProvider(LocalContentColor provides contentColor) {
        Row(
            modifier = modifier
                .then(surface)
                .alpha(if (enabled || miui) 1f else 0.5f)
                // 无障碍：合并图标+文字为一个 Button 节点（此前裸
                // clickable 无 role，读屏只读到文字不报按钮）。
                .semantics(mergeDescendants = true) { role = Role.Button }
                .clickable(enabled = enabled, onClick = onClick)
                .heightIn(min = 40.dp)
                .padding(
                    horizontal = if (miui) 16.dp else 20.dp,
                    vertical = if (miui) 13.dp else 10.dp
                ),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
            content = content
        )
    }
}

/**
 * 当前组合是否在独立弹层窗口（Dialog/BottomSheet 的 DialogWindowProvider，
 * 或 Popup 的 WindowManager 布局参数）。主窗口内容两者皆无。
 * 与 SecureOverlayWindowEffect 同一识别口径。
 */
private fun isOverlayWindow(view: android.view.View): Boolean {
    var parent: android.view.ViewParent? = view.parent
    while (parent != null) {
        if (parent is androidx.compose.ui.window.DialogWindowProvider) return true
        parent = parent.parent
    }
    var current: android.view.View? = view
    while (current != null) {
        // PopupLayout 等弹层根以 WindowManager.LayoutParams 挂载；但
        // Activity 的 DecorView 同样是 WindowManager.LayoutParams，
        // 不排除它主窗口每个 View 都会被误判为弹层，Backdrop 被清掉、
        // 全站玻璃退回近不透明白兜底（抽屉/导航栏变大白）。
        if (current.layoutParams is android.view.WindowManager.LayoutParams &&
            current.javaClass.simpleName != "DecorView"
        ) return true
        current = current.parent as? android.view.View
    }
    return false
}

/** 弹层内容显式清理 Backdrop 的包装：菜单/弹窗入口统一用它包内容。 */
@Composable
fun OverlayGlassContent(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalGlassBackdrop provides null) { content() }
}
