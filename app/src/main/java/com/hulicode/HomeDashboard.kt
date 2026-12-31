package com.hulicode

import android.app.ActivityManager
import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.globalCardCornerDp
import com.hulicode.core.ui.globalCardSurface
import com.hulicode.feature.agent.data.provider.FreeModelDailyQuota
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.presentation.AIAgentViewModel
import com.hulicode.feature.agent.presentation.component.RemoteSystemStatsViewModel
import com.hulicode.feature.execution.domain.ConnectionState
import com.hulicode.feature.execution.domain.ContainerProcessStats
import com.hulicode.feature.execution.domain.ExecutionBackendRegistry
import com.hulicode.feature.execution.domain.ExecutionMode
import com.hulicode.feature.execution.domain.RemoteSystemStats
import com.hulicode.feature.settings.presentation.SettingsViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** 首页免费模型次数卡的计数来源：订阅每日本地计数的已发送次数流，调用后实时刷新。 */
@HiltViewModel
internal class HomeFreeModelViewModel @Inject constructor(
    private val quota: FreeModelDailyQuota
) : ViewModel() {
    val usedToday: StateFlow<Int> = quota.usedTodayFlow

    /** 首页恢复可见时重读计数，跨上海时间 0 点后自动归零。 */
    fun refresh() = quota.refreshUsedToday()
}

/**
 * 首页免费模型卡（替代原登录账号卡）：免费模型开箱预置、不用添加不用填 Key，
 * 这里显示今日已发送/剩余次数（每天最多 1000 次以服务端限流为准，本地计数仅作参考，上海时间凌晨 0 点重置）。
 */
@Composable
internal fun HomeFreeModelCard() {
    val viewModel = hiltViewModel<HomeFreeModelViewModel>()
    val used by viewModel.usedToday.collectAsStateWithLifecycle()
    LifecycleResumeEffect(Unit) {
        viewModel.refresh()
        onPauseOrDispose { }
    }
    // 首页常驻跨上海 0 点时没有 resume 事件：定时重读，跨日自动归零，
    // 不 stale 在昨天的已用/剩余上。刷新与计数同锁，不会写回旧值。
    LaunchedEffect(Unit) {
        while (isActive) {
            delay(30_000L)
            viewModel.refresh()
        }
    }
    val limit = FreeModelDailyQuota.DAILY_LIMIT
    val remaining = (limit - used).coerceAtLeast(0)
    DashboardCard(title = stringResource(R.string.home_free_model_title)) {
        StatusLine(
            label = stringResource(R.string.home_free_model_remaining, remaining, limit),
            value = stringResource(R.string.home_free_model_used, used),
            ok = remaining > 0
        )
        DashboardLine(stringResource(R.string.home_free_model_desc))
    }
}

/** 首页执行环境卡：本地容器显示容器内部 CPU/内存占用，SSH 显示连接状态与远端占用。 */
@Composable
internal fun HomeEnvironmentCard(settingsViewModel: SettingsViewModel) {
    val executionMode by settingsViewModel.executionMode.collectAsStateWithLifecycle()
    val activeBackend by settingsViewModel.activeBackend.collectAsStateWithLifecycle()
    val connectionState by settingsViewModel.connectionState.collectAsStateWithLifecycle()
    val sshConnectError by settingsViewModel.sshConnectError.collectAsStateWithLifecycle()
    val profiles by settingsViewModel.profiles.collectAsStateWithLifecycle()
    val activeProfileId by settingsViewModel.activeProfileId.collectAsStateWithLifecycle()
    val isSsh = activeBackend.id == ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID ||
        executionMode == ExecutionMode.REMOTE_SSH
    val remoteStats by hiltViewModel<RemoteSystemStatsViewModel>().stats.collectAsStateWithLifecycle()
    val isBuiltinLocal = activeBackend.id ==
        ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID
    // 本地容器真实安装状态：此前绿点无条件亮、文案恒「本地容器」，未安装/已重置也显示就绪。
    var containerInstalled by remember(activeProfileId, activeBackend.id) {
        mutableStateOf<Boolean?>(null)
    }
    // 当前容器 rootfs 路径：容器内部占用按此识别该容器的进程树。
    var containerRootfsPath by remember(activeProfileId, activeBackend.id) {
        mutableStateOf<String?>(null)
    }
    var containerResumeTick by remember { mutableStateOf(0) }
    LifecycleResumeEffect(Unit) { containerResumeTick++; onPauseOrDispose { } }
    LaunchedEffect(isSsh, activeProfileId, activeBackend.id, containerResumeTick) {
        if (isSsh) {
            containerInstalled = null
            containerRootfsPath = null
            return@LaunchedEffect
        }
        val (installed, rootfsPath) = withContext(Dispatchers.IO) {
            settingsViewModel.isActiveContainerInstalled() to
                settingsViewModel.activeContainerRootfsPath()
        }
        containerInstalled = installed
        containerRootfsPath = rootfsPath
    }
    // 只在内置本地容器已安装时采样容器内部占用；未安装/插件后端不显示
    // 占用行，更不拿宿主整机占用冒充容器占用。
    val containerStats = rememberContainerStats(
        enabled = !isSsh && isBuiltinLocal && containerInstalled == true,
        rootfsPath = containerRootfsPath
    )
    // CPU/内存曲线历史：SSH 与本地容器共用同一组滚动采样点（最多 60 个）。
    // 历史存进程级 UsageHistoryStore（按后端+配置分开），不随首页切页/重组
    // 销毁：此前只存 remember，切走再回来或连接状态短暂抖动就清零，
    // 曲线只剩一两个点，要等几分钟才重新长满。断连也不再清空，
    // 重连后在原历史后继续追加；换后端/配置自动切到各自的历史。
    val usageHistoryKey = "${activeBackend.id}|$activeProfileId"
    val usageHistory by remember(usageHistoryKey) {
        UsageHistoryStore.flow(usageHistoryKey)
    }.collectAsStateWithLifecycle()
    val cpuHistory = usageHistory.cpu
    val memoryHistory = usageHistory.memory
    val latestRemoteStats by rememberUpdatedState(remoteStats)
    val latestContainerStats by rememberUpdatedState(containerStats)
    val sshConnected = isSsh && connectionState == ConnectionState.CONNECTED
    LaunchedEffect(sshConnected, usageHistoryKey) {
        if (!sshConnected) return@LaunchedEffect
        while (isActive) {
            latestRemoteStats?.let { stats ->
                UsageHistoryStore.append(
                    key = usageHistoryKey,
                    cpu = stats.cpuUsedPercent.toFloat(),
                    memory = stats.memoryUsedPercent.toFloat(),
                    sampledAtMs = stats.sampledAtMs
                )
            }
            // 远端统计每 10 秒采样一轮；曲线循环每 5 秒检查一次，但只在
            // 采样时间戳推进时才追加新点。统计停更（轮询失败/暂停）时
            // 不再把旧值重复点成假采样，曲线停在最后真实点。
            delay(5_000L)
        }
    }
    val containerCurveEnabled = !isSsh && isBuiltinLocal && containerInstalled == true
    LaunchedEffect(containerCurveEnabled, usageHistoryKey) {
        if (!containerCurveEnabled) return@LaunchedEffect
        while (isActive) {
            latestContainerStats?.takeUnless { it.isEmpty }?.let { stats ->
                UsageHistoryStore.append(
                    key = usageHistoryKey,
                    cpu = stats.cpuUsedPercent?.toFloat(),
                    memory = stats.memoryPercent?.toFloat(),
                    sampledAtMs = stats.sampledAtMs
                )
            }
            // 本地容器每 5 秒采样一轮，曲线同频追加。
            delay(5_000L)
        }
    }

    DashboardCard(
        title = stringResource(
            if (isSsh) R.string.home_ssh_title else R.string.home_container_title
        )
    ) {
        if (isSsh) {
            StatusLine(
                label = activeBackend.displayName,
                value = stringResource(
                    when (connectionState) {
                        ConnectionState.CONNECTED -> R.string.home_ssh_connected
                        ConnectionState.CONNECTING -> R.string.home_ssh_connecting
                        ConnectionState.FAILED -> R.string.home_ssh_failed
                        ConnectionState.DISCONNECTED -> R.string.home_ssh_disconnected
                    }
                ),
                ok = connectionState == ConnectionState.CONNECTED
            )
            if (connectionState == ConnectionState.FAILED ||
                connectionState == ConnectionState.DISCONNECTED
            ) {
                // 失败/未连接可手动点击重试，不必等自动重连或进对话页。
                sshConnectError?.takeIf { it.isNotBlank() }?.let { error ->
                    DashboardLine(stringResource(R.string.home_ssh_error, error))
                }
                Text(
                    stringResource(R.string.home_ssh_retry),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { settingsViewModel.reconnectSsh() }
                        .padding(vertical = Spacing.xs)
                )
            }
            val stats = remoteStats
            if (connectionState == ConnectionState.CONNECTED && stats != null) {
                StatsLines(stats)
                UsageCurveChart(
                    cpuHistory = cpuHistory,
                    memoryHistory = memoryHistory,
                    cpuPercent = stats.cpuUsedPercent,
                    memoryPercent = stats.memoryUsedPercent
                )
            } else if (connectionState == ConnectionState.CONNECTED) {
                DashboardLine(stringResource(R.string.home_stats_sampling))
            }
        } else {
            val profileName = profiles.firstOrNull { it.id == activeProfileId }?.name
                ?.takeIf { it.isNotBlank() } ?: activeBackend.displayName
            StatusLine(
                label = profileName,
                value = stringResource(
                    when {
                        !isBuiltinLocal -> R.string.home_container_unknown
                        containerInstalled == null -> R.string.home_container_checking
                        containerInstalled == true -> R.string.home_container_ready
                        else -> R.string.home_container_not_installed
                    }
                ),
                ok = when {
                    !isBuiltinLocal || containerInstalled == null -> null
                    else -> containerInstalled
                }
            )
            if (isBuiltinLocal && containerInstalled != false) {
                val stats = containerStats
                when {
                    stats == null ->
                        DashboardLine(stringResource(R.string.home_stats_sampling))
                    stats.isEmpty ->
                        DashboardLine(stringResource(R.string.home_stats_unavailable))
                    else -> {
                        ContainerStatsLine(stats)
                        UsageCurveChart(
                            cpuHistory = cpuHistory,
                            memoryHistory = memoryHistory,
                            cpuPercent = stats.cpuUsedPercent,
                            memoryPercent = stats.memoryPercent
                        )
                    }
                }
            }
        }
    }
}

/** 曲线滚动窗口：最多保留最近 60 个采样点。 */
private const val USAGE_HISTORY_MAX_POINTS = 60

private fun appendHistory(history: List<Float>, value: Float): List<Float> =
    (history + value.coerceIn(0f, 100f)).takeLast(USAGE_HISTORY_MAX_POINTS)

/**
 * 首页曲线历史的进程级存储：按「后端+配置」分开保存最近
 * [USAGE_HISTORY_MAX_POINTS] 个采样点。首页卡切页、重组、短暂断连都不
 * 销毁历史，回来即是完整曲线；只在进程重启后从空开始重新累积。
 * 追加带最小间隔去重：切页回来时采样循环立即重跑，不会把同一时刻
 * 的值重复塞成多个点。最多保留最近几个键的历史，防配置反复切换泄漏。
 */
private object UsageHistoryStore {

    data class Snapshot(
        val cpu: List<Float> = emptyList(),
        val memory: List<Float> = emptyList(),
        val lastAppendAtMs: Long = 0L,
        /** 已追加的最近采样时刻；同一时刻/更旧的采样不再重复追加。 */
        val lastSampledAtMs: Long = 0L
    )

    private const val MAX_KEYS = 8
    private const val MIN_APPEND_INTERVAL_MS = 4_000L

    // LinkedHashMap 按访问顺序淘汰最久未用的键。
    private val flows = LinkedHashMap<String, MutableStateFlow<Snapshot>>(16, 0.75f, true)

    @Synchronized
    fun flow(key: String): StateFlow<Snapshot> {
        val existing = flows[key]
        if (existing != null) return existing
        val created = MutableStateFlow(Snapshot())
        flows[key] = created
        while (flows.size > MAX_KEYS) {
            val eldest = flows.keys.firstOrNull { it != key } ?: break
            flows.remove(eldest)
        }
        return created
    }

    @Synchronized
    fun append(key: String, cpu: Float?, memory: Float?, sampledAtMs: Long = 0L) {
        if (cpu == null && memory == null) return
        val flow = flows[key] as? MutableStateFlow<Snapshot> ?: return
        val now = System.currentTimeMillis()
        val current = flow.value
        // 统计停更不造假点：采样时间戳未推进（同一轮采样被循环重复读到）
        // 直接跳过；无时间戳时值与上一点完全相同也跳过。
        if (sampledAtMs > 0L && sampledAtMs <= current.lastSampledAtMs) return
        if (sampledAtMs <= 0L &&
            cpu != null && memory != null &&
            current.cpu.lastOrNull() == cpu.coerceIn(0f, 100f) &&
            current.memory.lastOrNull() == memory.coerceIn(0f, 100f)
        ) {
            return
        }
        if (now - current.lastAppendAtMs < MIN_APPEND_INTERVAL_MS) return
        flow.value = Snapshot(
            cpu = cpu?.let { appendHistory(current.cpu, it) } ?: current.cpu,
            memory = memory?.let { appendHistory(current.memory, it) } ?: current.memory,
            lastAppendAtMs = now,
            lastSampledAtMs = maxOf(current.lastSampledAtMs, sampledAtMs)
        )
    }
}

/**
 * 首页 CPU/运行内存占用曲线：SSH 远端与本地容器共用，纵轴固定 0–100%，
 * 蓝线 CPU、橙线内存，线下同色淡填充；只有一个采样点时画圆点，
 * 随采样累积成曲线。图例带当前百分比，与上方占用行同源。
 */
@Composable
private fun UsageCurveChart(
    cpuHistory: List<Float>,
    memoryHistory: List<Float>,
    cpuPercent: Int?,
    memoryPercent: Int?
) {
    if (cpuHistory.isEmpty() && memoryHistory.isEmpty()) return
    val cpuColor = MaterialTheme.colorScheme.primary
    val memoryColor = MaterialTheme.colorScheme.tertiary
    val gridColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.18f)
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            if (cpuPercent != null) {
                CurveLegend(cpuColor, stringResource(R.string.home_stats_cpu, cpuPercent))
            }
            if (memoryPercent != null) {
                CurveLegend(
                    memoryColor,
                    stringResource(R.string.home_stats_memory_percent, memoryPercent)
                )
            }
        }
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(72.dp)
        ) {
            // 0% / 50% / 100% 三条横向网格线。
            listOf(0f, 0.5f, 1f).forEach { fraction ->
                val y = size.height * (1f - fraction)
                drawLine(
                    color = gridColor,
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = 1f
                )
            }
            drawUsageSeries(memoryHistory, memoryColor)
            drawUsageSeries(cpuHistory, cpuColor)
        }
    }
}

@Composable
private fun CurveLegend(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color)
        )
        Spacer(Modifier.size(Spacing.xs))
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawUsageSeries(
    history: List<Float>,
    color: Color
) {
    if (history.isEmpty()) return
    val points = history.mapIndexed { index, value ->
        val x = if (history.size == 1) {
            size.width / 2f
        } else {
            size.width * index / (history.size - 1)
        }
        // 上下各留 2px，避免 0%/100% 的线贴边被裁。
        val usableHeight = (size.height - 4f).coerceAtLeast(1f)
        val y = 2f + usableHeight * (1f - value.coerceIn(0f, 100f) / 100f)
        Offset(x, y)
    }
    if (points.size == 1) {
        drawCircle(color = color, radius = 4f, center = points.first())
        return
    }
    val fillPath = Path().apply {
        moveTo(points.first().x, size.height)
        points.forEach { lineTo(it.x, it.y) }
        lineTo(points.last().x, size.height)
        close()
    }
    drawPath(fillPath, color.copy(alpha = 0.12f))
    val linePath = Path().apply {
        moveTo(points.first().x, points.first().y)
        points.drop(1).forEach { lineTo(it.x, it.y) }
    }
    drawPath(
        linePath,
        color,
        style = Stroke(width = 2.5f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    )
    drawCircle(color = color, radius = 3.5f, center = points.last())
}

@Composable
private fun StatsLines(stats: RemoteSystemStats) {
    DashboardLine(
        stringResource(
            R.string.remote_system_stats_line,
            stats.load1,
            stats.memoryUsedPercent,
            stats.cpuUsedPercent
        )
    )
}

/**
 * 容器内部占用采样结果：内存为容器进程树 RSS 合计（百分比占设备总内存，
 * 容器无限额只能以整机为参照），CPU 为容器进程树占整机全部核心的百分比。
 * 任一项读不到只缺该项，不整卡卡在采样中；容器未运行是 0，不是无数据。
 */
private data class ContainerStats(
    val memoryBytes: Long? = null,
    val memoryPercent: Int? = null,
    val cpuUsedPercent: Int? = null,
    /** 本轮采样时刻（墙钟）：曲线据此去重，采样停更不重复追加。 */
    val sampledAtMs: Long = 0L
) {
    val isEmpty: Boolean get() = memoryBytes == null && cpuUsedPercent == null
}

@Composable
private fun ContainerStatsLine(stats: ContainerStats) {
    val parts = listOfNotNull(
        stats.memoryBytes?.let { bytes ->
            val percent = stats.memoryPercent
            if (percent != null) {
                stringResource(
                    R.string.home_container_memory,
                    formatMemoryBytes(bytes),
                    percent
                )
            } else {
                stringResource(R.string.home_container_memory_no_percent, formatMemoryBytes(bytes))
            }
        },
        stats.cpuUsedPercent?.let { stringResource(R.string.home_stats_cpu, it) }
    )
    DashboardLine(parts.joinToString(" · "))
}

/** 容器内存绝对值：空闲容器只有几十 MB，只显示百分比会恒为 0% 看不出真假。 */
internal fun formatMemoryBytes(bytes: Long): String {
    val mb = bytes.coerceAtLeast(0L) / (1024.0 * 1024.0)
    return if (mb < 1024.0) {
        String.format(Locale.US, "%.0f MB", mb)
    } else {
        String.format(Locale.US, "%.1f GB", mb / 1024.0)
    }
}

/** 首页最近会话卡：当前工作区最近更新的 3 个根会话，点按打开。 */
@Composable
internal fun HomeRecentSessionsCard(
    agentViewModel: AIAgentViewModel,
    onOpenSession: (String) -> Unit
) {
    val sessions by agentViewModel.sessions.collectAsStateWithLifecycle()
    val recent = remember(sessions) { selectRecentSessions(sessions) }
    val dateFormat = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    DashboardCard(title = stringResource(R.string.home_recent_sessions_title)) {
        if (recent.isEmpty()) {
            DashboardLine(stringResource(R.string.home_recent_sessions_empty))
        } else {
            recent.forEach { session ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onOpenSession(session.id) }
                        .padding(vertical = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        session.title.ifBlank {
                            stringResource(R.string.home_recent_session_untitled)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.size(Spacing.sm))
                    Text(
                        dateFormat.format(Date(session.updatedAt)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/** 最近会话选择：根会话按更新时间降序取 3 个（置顶不插队）。 */
internal fun selectRecentSessions(sessions: List<ChatSession>): List<ChatSession> =
    sessions.filter { it.parentId == null }
        .sortedByDescending { it.updatedAt }
        .take(3)

/**
 * 采样当前容器内部占用：聚合该容器 proot/tawcroot 进程树（见
 * [ContainerProcessStats]），首页可见且前台期间每 5 秒刷新。
 *
 * 此前显示宿主整机 /proc/meminfo 与 /proc/stat 百分比，容器没运行也显示
 * 内存 68% / CPU 56%。现在内存是容器进程树 RSS 合计、CPU 是容器进程树
 * 累计时间差，容器未运行即 0；读不到 /proc 时显示无法采集，不回退宿主数。
 */
@Composable
private fun rememberContainerStats(enabled: Boolean, rootfsPath: String?): ContainerStats? {
    val context = LocalContext.current
    var stats by remember(rootfsPath) { mutableStateOf<ContainerStats?>(null) }
    // 首页不可见（切 tab/退后台）时暂停采样省电。
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    LaunchedEffect(enabled, rootfsPath, resumed) {
        if (!resumed) return@LaunchedEffect
        if (!enabled || rootfsPath.isNullOrBlank()) {
            stats = null
            return@LaunchedEffect
        }
        val totalMemBytes = withContext(Dispatchers.IO) { deviceTotalMemBytes(context) }
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val ticksPerSecond = ContainerProcessStats.clockTicksPerSecond()
        var prev: ContainerProcessStats.Snapshot? = null
        var first = true
        while (isActive) {
            val snapshot = withContext(Dispatchers.IO) {
                ContainerProcessStats.sample(rootfsPath)
            }
            if (snapshot == null) {
                // /proc 读不到：明确无法采集，不拿宿主整机占用冒充容器占用。
                stats = ContainerStats()
            } else {
                val cpuPercent = prev?.let {
                    ContainerProcessStats.cpuUsedPercent(it, snapshot, cores, ticksPerSecond)
                }
                prev = snapshot
                stats = ContainerStats(
                    memoryBytes = snapshot.rssBytes,
                    memoryPercent = totalMemBytes?.takeIf { it > 0 }?.let { total ->
                        (snapshot.rssBytes * 100.0 / total).toInt().coerceIn(0, 100)
                    },
                    cpuUsedPercent = cpuPercent,
                    sampledAtMs = System.currentTimeMillis()
                )
            }
            // 首轮 CPU 还没有差值：先把内存显示出来，短等一轮补 CPU，
            // 不让整卡停在采样提示。5 秒一轮足够看趋势。
            delay(if (first && stats?.cpuUsedPercent == null && snapshot != null) 500L else 5_000L)
            first = false
        }
    }
    return stats
}

/** 设备总内存（仅作容器内存百分比的分母，容器本身无限额）。 */
private fun deviceTotalMemBytes(context: Context): Long? = runCatching {
    val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        ?: return null
    val info = ActivityManager.MemoryInfo()
    manager.getMemoryInfo(info)
    info.totalMem.takeIf { it > 0 }
}.getOrNull()

@Composable
private fun DashboardCard(title: String, content: @Composable () -> Unit) {
    // 此前恒 background(surface)（玻璃下 alpha 0.92），从没采样折射，
    // 首页卡是白毛玻璃；现走全局卡面（液态玻璃折射 / MIUI 微染）。
    val shape = RoundedCornerShape(globalCardCornerDp(16f).dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .globalCardSurface(shape, MaterialTheme.colorScheme.surface)
            .padding(horizontal = Spacing.lg, vertical = Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
        content()
    }
}

@Composable
private fun DashboardLine(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun StatusLine(label: String, value: String, ok: Boolean?) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(
                    when (ok) {
                        true -> MaterialTheme.colorScheme.primary
                        false -> MaterialTheme.colorScheme.error
                        null -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
        )
        Spacer(Modifier.size(Spacing.sm))
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
