package com.hulicode

import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.core.plugin.PluginEntryContext
import com.hulicode.core.plugin.PluginUiEntry
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.ContentWidth
import com.hulicode.core.ui.ImageSource
import com.hulicode.core.ui.ImageViewerRequest
import com.hulicode.core.ui.ImageViewerState
import com.hulicode.core.ui.settingsPageBackground
import com.hulicode.core.util.ApkInstaller
import com.hulicode.feature.agent.domain.model.AgentAttachment
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.presentation.AIAgentViewModel
import com.hulicode.feature.agent.presentation.AgentUIState
import com.hulicode.feature.agent.presentation.WorkspaceSessionGroup
import com.hulicode.feature.agent.presentation.component.FileTreeTab
import com.hulicode.feature.agent.presentation.component.FileTreeTabState
import com.hulicode.feature.agent.presentation.component.openSentAttachment
import com.hulicode.feature.settings.domain.model.NavBarStyle
import com.hulicode.feature.settings.presentation.SettingsViewModel
import com.hulicode.feature.settings.presentation.component.SettingsAccountEntry
import com.hulicode.feature.workspace.presentation.WorkspaceViewModel
import com.hulicode.feature.workspace.presentation.component.WorkspaceChip
import compose.icons.FeatherIcons
import compose.icons.feathericons.Folder
import compose.icons.feathericons.Home
import compose.icons.feathericons.MessageCircle
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs

/** 底部导航四栏：首页 / 对话 / 文件 / 设置。 */
internal enum class MainTab(val route: String, val labelRes: Int, val icon: ImageVector) {
    HOME("home", R.string.main_tab_home, FeatherIcons.Home),
    CHAT("chat", R.string.main_tab_chat, FeatherIcons.MessageCircle),
    FILES("files", R.string.main_tab_files, FeatherIcons.Folder),
    SETTINGS("settings", R.string.main_tab_settings, FeatherIcons.Settings);

    companion object {
        fun fromRoute(route: String?): MainTab? = entries.firstOrNull { it.route == route }
    }
}

/** 对话是否运行中（决定对话 tab 小点）。 */
internal fun isChatRunning(states: Map<String, AgentUIState>): Boolean =
    states.values.any { it is AgentUIState.Loading || it is AgentUIState.Streaming }

/** 最近会话：跨工作区按更新时间倒序，去重后取前 [limit] 条。 */
internal data class RecentSession(val session: ChatSession, val group: WorkspaceSessionGroup)

internal fun selectRecentSessions(
    groups: List<WorkspaceSessionGroup>,
    limit: Int = 10
): List<RecentSession> =
    groups.flatMap { group -> group.sessions.map { RecentSession(it, group) } }
        .distinctBy { it.session.id }
        .sortedByDescending { it.session.updatedAt }
        .take(limit)

/** 底部导航栏，按外观设置切换默认 / 液态玻璃 / MIUI 三种风格。 */
@Composable
internal fun MainBottomBar(
    current: MainTab?,
    chatRunning: Boolean,
    style: NavBarStyle,
    onSelect: (MainTab) -> Unit
) {
    when (style) {
        NavBarStyle.DEFAULT -> NavigationBar {
            MainTab.entries.forEach { tab ->
                NavigationBarItem(
                    selected = tab == current,
                    onClick = { onSelect(tab) },
                    icon = { TabIcon(tab, chatRunning, decorative = true) },
                    label = { Text(stringResource(tab.labelRes)) }
                )
            }
        }
        NavBarStyle.LIQUID_GLASS -> {
            // 液态玻璃（参考 Kyant0/AndroidLiquidGlass 的效果构成）：窄悬浮胶囊居中，
            // 选中项是一颗凸出胶囊上下边缘的玻璃水滴。底栏在布局流内、页面内容不从
            // 胶囊下方穿过，拿不到背景像素做真折射/真背景模糊，故用分层绘制模拟：
            // 色散边缘（青/品红错位描边）、径向透镜增亮、随水滴位置移动的斜向光泽、
            // 顶部镜面高光、底部内阴影与边缘高光；API 31+ 时高光与光晕层走真
            // RenderEffect 模糊（Modifier.blur），低版本退回渐变柔边。切换时水滴
            // spring 滑动并按速度拉伸挤压、轻微倾斜；按压时水滴微胀回弹。
            val surface = MaterialTheme.colorScheme.surface
            val primary = MaterialTheme.colorScheme.primary
            val selectedIndex = MainTab.entries.indexOf(current).coerceAtLeast(0)
            // 用 Animatable 读速度做拉伸挤压，比只看位移差更像果冻。
            val dropletAnim = remember { Animatable(selectedIndex.toFloat()) }
            LaunchedEffect(selectedIndex) {
                dropletAnim.animateTo(
                    targetValue = selectedIndex.toFloat(),
                    animationSpec = spring(dampingRatio = 0.68f, stiffness = 280f)
                )
            }
            val dropletIndex = dropletAnim.value
            val dropletVelocity = dropletAnim.velocity
            val stretchX = 1f + (abs(dropletVelocity) * 0.045f).coerceAtMost(0.20f)
            val squashY = 1f - (abs(dropletVelocity) * 0.028f).coerceAtMost(0.12f)
            val dropletTilt = (dropletVelocity * 1.1f).coerceIn(-3f, 3f)
            // 按压微胀：交互源提到父层，才能让水滴感知按的是哪一栏。
            val interactions = remember {
                MainTab.entries.map { MutableInteractionSource() }
            }
            val pressedStates = interactions.map { it.collectIsPressedAsState() }
            val pressedIndex = pressedStates.indexOfFirst { it.value }
            val swell by animateFloatAsState(
                targetValue = when {
                    pressedIndex == selectedIndex -> 1.07f
                    pressedIndex >= 0 -> 1.03f
                    else -> 1f
                },
                animationSpec = spring(dampingRatio = 0.5f, stiffness = 520f),
                label = "liquid-droplet-swell"
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 44.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                BoxWithConstraints(modifier = Modifier.widthIn(max = 380.dp).fillMaxWidth()) {
                    val itemWidth = maxWidth / MainTab.entries.size
                    val dropletWidth = itemWidth * 1.22f
                    val dropletOffsetX =
                        itemWidth * dropletIndex - (dropletWidth - itemWidth) / 2
                    // 胶囊本体。
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .fillMaxWidth()
                            .height(62.dp)
                            .shadow(14.dp, RoundedCornerShape(31.dp))
                            .clip(RoundedCornerShape(31.dp))
                            .background(
                                Brush.verticalGradient(
                                    listOf(
                                        surface.copy(alpha = 0.82f),
                                        surface.copy(alpha = 0.58f)
                                    )
                                )
                            )
                            .liquidGlassLayers(
                                primary = primary,
                                fringeAlpha = 0.10f,
                                sheenShift = dropletIndex / MainTab.entries.size,
                                intensity = 0.7f
                            )
                    ) {
                        // 顶部镜面高光带，API 31+ 真模糊柔边。
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 5.dp)
                                .fillMaxWidth(0.72f)
                                .height(14.dp)
                                .liquidBlur(9.dp)
                                .clip(RoundedCornerShape(50))
                                .background(
                                    Brush.verticalGradient(
                                        listOf(
                                            Color.White.copy(alpha = 0.50f),
                                            Color.White.copy(alpha = 0f)
                                        )
                                    )
                                )
                        )
                    }
                    // 水滴光晕：主色柔光垫在水滴下，API 31+ 真模糊。
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .offset(x = dropletOffsetX, y = 0.dp)
                            .width(dropletWidth)
                            .height(76.dp)
                            .graphicsLayer {
                                scaleX = stretchX * swell
                                scaleY = squashY * swell
                            }
                            .liquidBlur(16.dp)
                            .clip(RoundedCornerShape(38.dp))
                            .background(primary.copy(alpha = 0.22f))
                    )
                    // 选中水滴：比胶囊高，上下各凸出约 7dp。
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .offset(x = dropletOffsetX, y = 0.dp)
                            .width(dropletWidth)
                            .height(76.dp)
                            .graphicsLayer {
                                scaleX = stretchX * swell
                                scaleY = squashY * swell
                                rotationZ = dropletTilt
                            }
                            .shadow(10.dp, RoundedCornerShape(38.dp))
                            .clip(RoundedCornerShape(38.dp))
                            .background(
                                Brush.verticalGradient(
                                    listOf(
                                        lerp(surface, primary, 0.10f).copy(alpha = 0.66f),
                                        surface.copy(alpha = 0.34f),
                                        lerp(surface, primary, 0.16f).copy(alpha = 0.24f)
                                    )
                                )
                            )
                            .liquidGlassLayers(
                                primary = primary,
                                fringeAlpha = 0.20f,
                                sheenShift = dropletIndex / MainTab.entries.size,
                                intensity = 1f
                            )
                    ) {
                        // 水滴顶部镜面高光斑，API 31+ 真模糊柔边。
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 6.dp)
                                .fillMaxWidth(0.56f)
                                .height(18.dp)
                                .liquidBlur(10.dp)
                                .clip(RoundedCornerShape(50))
                                .background(
                                    Brush.verticalGradient(
                                        listOf(
                                            Color.White.copy(alpha = 0.65f),
                                            Color.White.copy(alpha = 0f)
                                        )
                                    )
                                )
                        )
                    }
                    Row(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .fillMaxWidth()
                            .height(76.dp)
                            .selectableGroup(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        MainTab.entries.forEachIndexed { index, tab ->
                            val selected = tab == current
                            val pressed = pressedStates[index].value
                            val pressScale by animateFloatAsState(
                                targetValue = if (pressed) 1.12f else 1f,
                                animationSpec = spring(
                                    dampingRatio = 0.5f,
                                    stiffness = 520f
                                ),
                                label = "liquid-tab-press"
                            )
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxSize()
                                    .clip(RoundedCornerShape(31.dp))
                                    // Tab 语义 + 选中态供读屏播报；涟漪裁在胶囊内，
                                    // 按压图标微胀而非缩小，贴合玻璃受压鼓起的手感。
                                    .selectable(
                                        selected = selected,
                                        interactionSource = interactions[index],
                                        indication = ripple(bounded = true),
                                        role = Role.Tab
                                    ) { onSelect(tab) }
                                    .semantics(mergeDescendants = true) {}
                                    .padding(vertical = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Box(modifier = Modifier.graphicsLayer {
                                    scaleX = pressScale
                                    scaleY = pressScale
                                }) {
                                TabIcon(
                                    tab,
                                    chatRunning,
                                    size = 24,
                                    decorative = true,
                                    tint = if (selected) primary
                                    else MaterialTheme.colorScheme.onSurface
                                )
                                }
                                Text(
                                    stringResource(tab.labelRes),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (selected) FontWeight.SemiBold
                                    else FontWeight.Normal,
                                    color = if (selected) primary
                                    else MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }
        }
        NavBarStyle.MIUI -> {
            // MIUI 风格：贴边白底、选中图标落在浅色胶囊里、标签加粗。
            Column(modifier = Modifier.background(MaterialTheme.colorScheme.surface)) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(vertical = 6.dp)
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    MainTab.entries.forEach { tab ->
                        val selected = tab == current
                        val interaction = remember(tab) { MutableInteractionSource() }
                        val pressed by interaction.collectIsPressedAsState()
                        val pressScale by animateFloatAsState(
                            targetValue = if (pressed) 0.9f else 1f,
                            label = "miui-tab-press"
                        )
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(14.dp))
                                // Tab 语义 + 选中态；涟漪裁成圆角不再盖成黑灰方块，
                                // 按压叠缩放反馈。
                                .selectable(
                                    selected = selected,
                                    interactionSource = interaction,
                                    indication = ripple(bounded = true),
                                    role = Role.Tab
                                ) { onSelect(tab) }
                                .semantics(mergeDescendants = true) {}
                                .padding(vertical = 2.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .graphicsLayer {
                                        scaleX = pressScale
                                        scaleY = pressScale
                                    }
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                                        else Color.Transparent
                                    )
                                    .padding(horizontal = 16.dp, vertical = 3.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                TabIcon(tab, chatRunning, size = 24, decorative = true)
                            }
                            Text(
                                stringResource(tab.labelRes),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                color = if (selected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * API 31+ 真模糊（RenderEffect）：只作用于高光/光晕等装饰层本身，
 * 低版本原样返回、靠渐变柔边。底栏下方没有页面内容可采样，
 * 这里不做也做不了真背景模糊。
 */
private fun Modifier.liquidBlur(radius: Dp): Modifier =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        blur(radius, BlurredEdgeTreatment.Unbounded)
    } else {
        this
    }

/**
 * 液态玻璃分层绘制（画在背景之上、内容之下，调用前须已 clip 成胶囊形）：
 * 色散边缘、径向透镜增亮、斜向光泽、顶部内高光、底部内阴影、边缘高光。
 * [sheenShift] 0..1，随水滴位置移动光泽带，模拟折射光斑滑动；
 * [intensity] 整体强度，胶囊本体弱于水滴。
 */
private fun Modifier.liquidGlassLayers(
    primary: Color,
    fringeAlpha: Float,
    sheenShift: Float,
    intensity: Float
): Modifier = drawBehind {
    val radius = size.height / 2f
    val corner = CornerRadius(radius, radius)
    // 色散边缘：青/品红描边左右错位，模拟玻璃边缘的色散折射。
    val fringeStroke = 2.2f
    drawRoundRect(
        color = Color(0xFF7FD4FF).copy(alpha = fringeAlpha),
        topLeft = Offset(-2f, 0f),
        size = size,
        cornerRadius = corner,
        style = Stroke(fringeStroke)
    )
    drawRoundRect(
        color = Color(0xFFFF9AD5).copy(alpha = fringeAlpha * 0.8f),
        topLeft = Offset(2f, 0f),
        size = size,
        cornerRadius = corner,
        style = Stroke(fringeStroke)
    )
    // 径向透镜增亮：中心亮、边缘收暗，模拟凸透镜聚光。
    drawRoundRect(
        brush = Brush.radialGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.20f * intensity),
                Color.White.copy(alpha = 0f)
            ),
            center = Offset(size.width / 2f, size.height * 0.38f),
            radius = size.width * 0.72f
        ),
        cornerRadius = corner
    )
    // 斜向光泽带：位置随水滴移动，滑到哪亮到哪。
    val sheenCenterX = size.width * (0.2f + 0.6f * sheenShift.coerceIn(0f, 1f))
    drawRoundRect(
        brush = Brush.linearGradient(
            colors = listOf(
                Color.White.copy(alpha = 0f),
                Color.White.copy(alpha = 0.16f * intensity),
                Color.White.copy(alpha = 0f)
            ),
            start = Offset(sheenCenterX - size.width * 0.35f, 0f),
            end = Offset(sheenCenterX + size.width * 0.35f, size.height)
        ),
        cornerRadius = corner
    )
    // 内阴影/内高光：粗描边渐变被外层 clip 裁掉一半，只剩内侧柔边。
    val innerStroke = size.height * 0.30f
    val innerInset = innerStroke / 2f
    val innerCorner = CornerRadius(
        (radius - innerInset).coerceAtLeast(0f),
        (radius - innerInset).coerceAtLeast(0f)
    )
    val innerSize = Size(size.width - innerStroke, size.height - innerStroke)
    // 底部内阴影：玻璃下缘的暗部。
    drawRoundRect(
        brush = Brush.verticalGradient(
            colors = listOf(
                Color.Black.copy(alpha = 0f),
                Color.Black.copy(alpha = 0f),
                Color.Black.copy(alpha = 0.14f * intensity)
            )
        ),
        topLeft = Offset(innerInset, innerInset),
        size = innerSize,
        cornerRadius = innerCorner,
        style = Stroke(innerStroke)
    )
    // 顶部内高光：玻璃上缘受光。
    drawRoundRect(
        brush = Brush.verticalGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.38f * intensity),
                Color.White.copy(alpha = 0f),
                Color.White.copy(alpha = 0f)
            )
        ),
        topLeft = Offset(innerInset, innerInset),
        size = innerSize,
        cornerRadius = innerCorner,
        style = Stroke(innerStroke)
    )
    // 边缘高光：上缘最亮、下缘一线反光，中间收暗。
    drawRoundRect(
        brush = Brush.verticalGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.95f * intensity),
                Color.White.copy(alpha = 0.12f * intensity),
                primary.copy(alpha = 0.20f * intensity),
                Color.White.copy(alpha = 0.45f * intensity)
            )
        ),
        topLeft = Offset(0.75f, 0.75f),
        size = Size(size.width - 1.5f, size.height - 1.5f),
        cornerRadius = CornerRadius(radius - 0.75f, radius - 0.75f),
        style = Stroke(1.5f)
    )
}

@Composable
private fun TabIcon(
    tab: MainTab,
    chatRunning: Boolean,
    size: Int = 22,
    tint: Color = Color.Unspecified,
    decorative: Boolean = false
) {
    Box {
        Icon(
            tab.icon,
            // Tab 已有文字标签时图标作装饰，避免读屏把名称念两遍。
            contentDescription = if (decorative) null else stringResource(tab.labelRes),
            tint = tint,
            modifier = Modifier.size(size.dp)
        )
        if (tab == MainTab.CHAT && chatRunning) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.error)
            )
        }
    }
}

/** 首页：公益站账号/额度、新会话、最近会话快捷入口。 */
@Composable
internal fun HomeScreen(
    settingsViewModel: SettingsViewModel,
    workspaceGroups: List<WorkspaceSessionGroup>,
    onNewSession: () -> Unit,
    onOpenSession: (RecentSession) -> Unit,
    reselectSignal: Int = 0,
    onOpenAccount: (() -> Unit)? = null
) {
    val providers by settingsViewModel.providers.collectAsStateWithLifecycle()
    val recent = remember(workspaceGroups) { selectRecentSessions(workspaceGroups) }
    val listState = rememberLazyListState()
    // 底部栏重选「首页」滚回顶部；记住初值避免恢复状态时误滚。
    var lastReselectSignal by remember { mutableStateOf(reselectSignal) }
    LaunchedEffect(reselectSignal) {
        if (reselectSignal != lastReselectSignal) {
            lastReselectSignal = reselectSignal
            listState.animateScrollToItem(0)
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(settingsPageBackground())
            .statusBarsPadding(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .widthIn(max = ContentWidth.readable)
                .fillMaxSize(),
            contentPadding = PaddingValues(Spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            item {
                SettingsAccountEntry(
                    providers = providers,
                    onSaveProvider = settingsViewModel::saveProvider,
                    onOpenAccount = onOpenAccount
                )
            }
            item {
                Button(onClick = onNewSession, modifier = Modifier.fillMaxWidth()) {
                    Icon(FeatherIcons.Plus, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(Spacing.xs))
                    Text(stringResource(R.string.home_new_session))
                }
            }
            item {
                Text(
                    stringResource(R.string.home_recent_sessions),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = Spacing.sm)
                )
            }
            if (recent.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.home_no_sessions),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            items(recent, key = { it.session.id }) { item ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .clickable { onOpenSession(item) }
                        .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            item.session.title.ifBlank { stringResource(R.string.home_untitled_session) },
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            item.group.name,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/** 文件页：复用侧栏文件树（浏览/打开/新建/重命名/删除/复制粘贴/上传），快捷管理当前工作区文件。 */
@Composable
internal fun FilesScreen(
    agentViewModel: AIAgentViewModel,
    workspaceViewModel: WorkspaceViewModel,
    scope: CoroutineScope,
    imageViewerState: ImageViewerState,
    openFile: (String, Int) -> Unit,
    fileTreePluginEntries: List<PluginUiEntry>,
    pluginLanguageTag: String,
    runPluginEntry: (PluginUiEntry, PluginEntryContext) -> Unit
) {
    val context = LocalContext.current
    val currentWorkspace by workspaceViewModel.current.collectAsStateWithLifecycle()
    val sidebarPreferences by workspaceViewModel.sidebarPreferences.collectAsStateWithLifecycle()
    val browseState by agentViewModel.fileBrowse.browseState.collectAsStateWithLifecycle()
    val expandedPaths by agentViewModel.fileBrowse.expandedPaths.collectAsStateWithLifecycle()
    val expandingPath by agentViewModel.fileBrowse.expandingPath.collectAsStateWithLifecycle()
    val fileOpPaths by agentViewModel.fileBrowse.fileOpPaths.collectAsStateWithLifecycle()
    val clipboard by agentViewModel.fileBrowse.browseClipboard.collectAsStateWithLifecycle()
    val pasteConflict by agentViewModel.fileBrowse.pasteConflict.collectAsStateWithLifecycle()

    // 进入文件页与切换工作区后都刷新文件树，避免停留在上一个工作区的内容。
    LaunchedEffect(currentWorkspace?.ref) { agentViewModel.refreshBrowse() }

    val openTreeEntry: (String) -> Unit = { path ->
        val name = path.trimEnd('/').substringAfterLast('/')
        val ext = name.substringAfterLast('.', "").lowercase()
        when {
            ext in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp") -> imageViewerState.show(
                ImageViewerRequest(listOf(ImageSource.ContainerPath(path)), name)
            )
            ext in setOf("apk", "apks", "xapk") -> scope.launch {
                openSentAttachment(
                    context,
                    AgentAttachment(
                        fileName = name,
                        containerPath = path,
                        localPath = "",
                        mimeType = ApkInstaller.APK_MIME_TYPE,
                        sizeBytes = 0L,
                        isImage = false
                    ),
                    agentViewModel.fileAccess
                )
            }
            else -> openFile(path, 0)
        }
    }
    fun toastFailed(res: Int) {
        android.widget.Toast.makeText(context, context.getString(res), android.widget.Toast.LENGTH_SHORT).show()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(settingsPageBackground())
            .statusBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(R.string.main_tab_files),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.weight(1f))
            // 点当前工作区打开面板：切换工作区 / 新建内部工作区 / 添加外部工作区。
            WorkspaceChip(
                viewModel = workspaceViewModel,
                hasRunningSessions = { agentViewModel.requiresWorkspaceSwitchStop() },
                isWorkspaceBusy = { ws -> agentViewModel.isWorkspaceBusy(ws.ref, ws.path) },
                onSwitchConfirmed = { agentViewModel.stopForWorkspaceSwitchIfNeeded() }
            )
        }
        Box(modifier = Modifier.weight(1f)) {
            FileTreeTab(
                FileTreeTabState(
                    workspaceName = currentWorkspace?.let {
                        sidebarPreferences.alias(it.ref) ?: it.name
                    }.orEmpty(),
                    browseState = browseState,
                    listState = rememberLazyListState(),
                    hScroll = rememberScrollState(),
                    expandedPaths = expandedPaths,
                    expandingPath = expandingPath,
                    fileOpPaths = fileOpPaths,
                    clipboard = clipboard,
                    onToggleExpand = { agentViewModel.fileBrowse.toggleExpand(it) },
                    onOpenFile = openTreeEntry,
                    onRefresh = { agentViewModel.refreshBrowse() },
                    onCreateFile = { parent, name ->
                        agentViewModel.fileBrowse.createBrowseFile(parent, name) { ok ->
                            if (!ok) toastFailed(R.string.file_browser_create_failed)
                        }
                    },
                    onCreateFolder = { parent, name ->
                        agentViewModel.fileBrowse.createBrowseFolder(parent, name) { ok ->
                            if (!ok) toastFailed(R.string.file_browser_create_failed)
                        }
                    },
                    onRenameEntry = { path, newName ->
                        agentViewModel.fileBrowse.renameBrowseEntry(path, newName) { ok ->
                            if (!ok) toastFailed(R.string.file_browser_rename_failed)
                        }
                    },
                    onDeleteEntry = { path ->
                        agentViewModel.fileBrowse.deleteBrowseEntry(path) { ok ->
                            if (!ok) toastFailed(R.string.file_browser_delete_failed)
                        }
                    },
                    onCopyEntry = { path, name -> agentViewModel.fileBrowse.copyBrowseEntry(path, name) },
                    onCutEntry = { path, name -> agentViewModel.fileBrowse.cutBrowseEntry(path, name) },
                    onPasteEntry = { targetDir, onResult ->
                        agentViewModel.fileBrowse.pasteBrowseEntry(targetDir, onResult)
                    },
                    onClearClipboard = { agentViewModel.fileBrowse.clearBrowseClipboard() },
                    onAddLocalFolder = { uri ->
                        agentViewModel.fileBrowse.addLocalFolder(uri) { ok ->
                            if (!ok) toastFailed(R.string.file_browser_add_folder_failed)
                        }
                    },
                    onRemoveLocalFolder = { hostPath -> agentViewModel.fileBrowse.removeLocalFolder(hostPath) },
                    onUploadFiles = { dir, uris ->
                        agentViewModel.fileBrowse.uploadBrowseFiles(dir, uris) { ok ->
                            if (!ok) toastFailed(R.string.file_browser_upload_failed)
                        }
                    },
                    onUploadFolder = { dir, uri ->
                        agentViewModel.fileBrowse.uploadBrowseFolder(dir, uri) { ok ->
                            if (!ok) toastFailed(R.string.file_browser_upload_failed)
                        }
                    },
                    filePluginEntries = fileTreePluginEntries,
                    pluginLanguageTag = pluginLanguageTag,
                    onFilePluginEntry = { node, entry ->
                        runPluginEntry(
                            entry,
                            PluginEntryContext(path = node.path, isDirectory = node.entry.isDirectory)
                        )
                    }
                )
            )
        }
    }

    pasteConflict?.let { (_, targetPath) ->
        AlertDialog(
            onDismissRequest = { agentViewModel.fileBrowse.clearPasteConflict() },
            title = { Text(stringResource(R.string.file_browser_paste_conflict_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.file_browser_paste_conflict_message,
                        targetPath.substringAfterLast('/')
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = { agentViewModel.fileBrowse.pasteBrowseEntryOverwrite() }) {
                    Text(stringResource(R.string.common_overwrite))
                }
            },
            dismissButton = {
                TextButton(onClick = { agentViewModel.fileBrowse.clearPasteConflict() }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}
