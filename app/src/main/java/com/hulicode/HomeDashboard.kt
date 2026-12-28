package com.hulicode

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.core.theme.Spacing
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.presentation.AIAgentViewModel
import com.hulicode.feature.agent.presentation.component.RemoteSystemStatsViewModel
import com.hulicode.feature.execution.domain.ConnectionState
import com.hulicode.feature.execution.domain.ExecutionBackendRegistry
import com.hulicode.feature.execution.domain.ExecutionMode
import com.hulicode.feature.execution.domain.RemoteSystemStats
import com.hulicode.feature.execution.domain.RemoteSystemStatsParser
import com.hulicode.feature.settings.data.repository.HuliAccountProfileStore
import com.hulicode.feature.settings.domain.service.DEFAULT_HULI_GATEWAY_URL
import com.hulicode.feature.settings.domain.service.HuliGatewayClient
import com.hulicode.feature.settings.domain.service.HuliGatewayQuota
import com.hulicode.feature.settings.domain.service.findHuliGatewayProvider
import com.hulicode.feature.settings.presentation.SettingsViewModel
import com.hulicode.feature.settings.presentation.component.HULI_PUBLIC_BASE_URL
import java.io.File
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** 首页今日免费模型配额卡：公益站次数 + Token 额度，未登录时提示登录后查看。 */
@Composable
internal fun HomeQuotaCard(settingsViewModel: SettingsViewModel) {
    val context = LocalContext.current
    val providers by settingsViewModel.providers.collectAsStateWithLifecycle()
    val gatewayProvider = remember(providers) {
        findHuliGatewayProvider(providers, DEFAULT_HULI_GATEWAY_URL, HULI_PUBLIC_BASE_URL)
    }
    val token = gatewayProvider?.apiKey?.takeIf { it.isNotBlank() }
    val store = remember(context) { HuliAccountProfileStore(context) }
    val client = remember { HuliGatewayClient() }
    var quota by remember { mutableStateOf<HuliGatewayQuota?>(null) }
    var quotaLoadFailed by remember { mutableStateOf(false) }
    var resumeTick by remember { mutableStateOf(0) }
    LifecycleResumeEffect(Unit) { resumeTick++; onPauseOrDispose { } }
    LaunchedEffect(token, resumeTick) {
        if (token == null) {
            quota = null
            quotaLoadFailed = false
            return@LaunchedEffect
        }
        // 先展示本机缓存，再刷新；me() 有 60 秒缓存，与账号入口共用不会重复打网关。
        quota = store.load(token)?.quota
        quotaLoadFailed = false
        if (!client.isConfigured) {
            // 无缓存又无法刷新时不能永久停在「正在读取」。
            quotaLoadFailed = quota == null
            return@LaunchedEffect
        }
        try {
            val me = client.me(token)
            store.save(me.account, me.quota, token)
            quota = me.quota
            quotaLoadFailed = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 网络波动保留缓存额度展示，不把已登录误报成未登录；
            // 无缓存时明确显示读取失败（回首页 resume 会重试），不停在 loading。
            quotaLoadFailed = quota == null
        }
    }
    DashboardCard(title = stringResource(R.string.home_quota_title)) {
        val current = quota
        when {
            token == null -> DashboardLine(stringResource(R.string.home_quota_login_hint))
            current == null -> DashboardLine(
                stringResource(
                    if (quotaLoadFailed) R.string.home_quota_unavailable
                    else R.string.home_quota_loading
                )
            )
            else -> {
                if (current.dailyLimit > 0) {
                    QuotaRow(
                        label = stringResource(R.string.home_quota_calls),
                        used = current.usedToday.toLong(),
                        limit = current.dailyLimit.toLong(),
                        remaining = current.remaining.toLong()
                    )
                }
                if (current.dailyTokenLimit > 0) {
                    QuotaRow(
                        label = stringResource(R.string.home_quota_tokens),
                        used = current.tokensUsedToday,
                        limit = current.dailyTokenLimit,
                        remaining = current.tokensRemaining
                    )
                }
                if (current.resetAt.isNotBlank()) {
                    DashboardLine(
                        stringResource(
                            R.string.huli_gateway_quota_reset,
                            current.localizedResetAt()
                        )
                    )
                }
            }
        }
    }
}

@Composable
private fun QuotaRow(label: String, used: Long, limit: Long, remaining: Long) {
    val format = remember { NumberFormat.getIntegerInstance() }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Row(modifier = Modifier.fillMaxWidth()) {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            Text(
                stringResource(
                    R.string.home_quota_used_remaining,
                    format.format(used),
                    format.format(limit),
                    format.format(remaining)
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        LinearProgressIndicator(
            progress = { if (limit > 0) (used.toFloat() / limit).coerceIn(0f, 1f) else 0f },
            modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))
        )
    }
}

/** 首页执行环境卡：本地容器显示容器与本机 CPU/内存/负载，SSH 显示连接状态与远端占用。 */
@Composable
internal fun HomeEnvironmentCard(settingsViewModel: SettingsViewModel) {
    val executionMode by settingsViewModel.executionMode.collectAsStateWithLifecycle()
    val activeBackend by settingsViewModel.activeBackend.collectAsStateWithLifecycle()
    val connectionState by settingsViewModel.connectionState.collectAsStateWithLifecycle()
    val profiles by settingsViewModel.profiles.collectAsStateWithLifecycle()
    val activeProfileId by settingsViewModel.activeProfileId.collectAsStateWithLifecycle()
    val isSsh = activeBackend.id == ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID ||
        executionMode == ExecutionMode.REMOTE_SSH
    val remoteStats by hiltViewModel<RemoteSystemStatsViewModel>().stats.collectAsStateWithLifecycle()
    val localStats = rememberLocalSystemStats(enabled = !isSsh)
    // 本地容器真实安装状态：此前绿点无条件亮、文案恒「本地容器」，未安装/已重置也显示就绪。
    var containerInstalled by remember(activeProfileId, activeBackend.id) {
        mutableStateOf<Boolean?>(null)
    }
    var containerResumeTick by remember { mutableStateOf(0) }
    LifecycleResumeEffect(Unit) { containerResumeTick++; onPauseOrDispose { } }
    LaunchedEffect(isSsh, activeProfileId, activeBackend.id, containerResumeTick) {
        if (isSsh) {
            containerInstalled = null
            return@LaunchedEffect
        }
        containerInstalled = withContext(Dispatchers.IO) {
            settingsViewModel.isActiveContainerInstalled()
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
            val stats = remoteStats
            if (connectionState == ConnectionState.CONNECTED && stats != null) {
                StatsLines(stats)
            } else if (connectionState == ConnectionState.CONNECTED) {
                DashboardLine(stringResource(R.string.home_stats_sampling))
            }
        } else {
            val profileName = profiles.firstOrNull { it.id == activeProfileId }?.name
                ?.takeIf { it.isNotBlank() } ?: activeBackend.displayName
            val isBuiltinLocal = activeBackend.id ==
                ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID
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
            val stats = localStats
            when {
                stats == null -> DashboardLine(stringResource(R.string.home_stats_sampling))
                stats.isEmpty -> DashboardLine(stringResource(R.string.home_stats_unavailable))
                else -> LocalStatsLine(stats)
            }
        }
    }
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

/** 本地占用采样结果：任一项读不到只缺该项，不整卡卡在采样中。 */
private data class LocalSystemStats(
    val load1: Float? = null,
    val memoryUsedPercent: Int? = null,
    val cpuUsedPercent: Int? = null
) {
    val isEmpty: Boolean get() = load1 == null && memoryUsedPercent == null && cpuUsedPercent == null
}

@Composable
private fun LocalStatsLine(stats: LocalSystemStats) {
    val parts = listOfNotNull(
        stats.load1?.let { stringResource(R.string.home_stats_load, it) },
        stats.memoryUsedPercent?.let { stringResource(R.string.home_stats_memory, it) },
        stats.cpuUsedPercent?.let { stringResource(R.string.home_stats_cpu, it) }
    )
    DashboardLine(parts.joinToString(" · "))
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
 * 本地容器与宿主同机：逐项采样 CPU/内存/负载，首页可见且前台期间每 5 秒刷新。
 *
 * 部分机型限制普通应用读 /proc/stat、/proc/loadavg，旧实现任一文件读不到
 * 就整轮丢弃且三项齐全才显示，于是永久停在「正在采样」。现在逐文件独立读，
 * 内存退回 ActivityManager，CPU 退回本 UID 进程（含容器子进程）累计时间差，
 * 负载读不到就只缺负载一项。
 */
@Composable
private fun rememberLocalSystemStats(enabled: Boolean): LocalSystemStats? {
    val context = LocalContext.current
    var stats by remember { mutableStateOf<LocalSystemStats?>(null) }
    // 首页不可见（切 tab/退后台）时暂停采样省电：此前 LaunchedEffect 在组合中
    // 每 2 秒全量扫 /proc，页面不在前台也持续耗电。
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    LaunchedEffect(enabled, resumed) {
        if (!resumed) return@LaunchedEffect
        if (!enabled) {
            stats = null
            return@LaunchedEffect
        }
        var prevSystemCpu: RemoteSystemStatsParser.CpuTimes? = null
        var prevProcessCpu: ProcessCpuSample? = null
        var first = true
        while (isActive) {
            val snapshot = withContext(Dispatchers.IO) { readLocalSnapshot(context) }
            val systemCpu = snapshot.stat?.let { RemoteSystemStatsParser.parseCpuTimes(it) }
            val systemPercent = if (systemCpu != null && prevSystemCpu != null) {
                RemoteSystemStatsParser.cpuUsedPercent(prevSystemCpu!!, systemCpu)
            } else {
                null
            }
            if (systemCpu != null) prevSystemCpu = systemCpu
            val processPercent = if (snapshot.processCpuTicks != null && prevProcessCpu != null) {
                processCpuPercent(prevProcessCpu!!, snapshot)
            } else {
                null
            }
            if (snapshot.processCpuTicks != null) {
                prevProcessCpu = ProcessCpuSample(snapshot.processCpuTicks, snapshot.elapsedMs)
            }
            val memory = snapshot.meminfo?.let {
                RemoteSystemStatsParser.parseMemoryUsedPercent(it)
            } ?: snapshot.memoryUsedPercent
            val load1 = snapshot.loadavg?.let { RemoteSystemStatsParser.parseLoad1(it) }
            val cpuPercent = systemPercent ?: processPercent
            // 首轮 CPU 还没有差值：先把内存/负载显示出来，短等一轮补 CPU，
            // 不让整卡停在采样提示。
            stats = LocalSystemStats(load1, memory, cpuPercent)
            // 5 秒一轮足够看趋势；2 秒全量采样对电量不友好。
            delay(if (first && cpuPercent == null) 500L else 5_000L)
            first = false
        }
    }
    return stats
}

private data class ProcessCpuSample(val ticks: Long, val elapsedMs: Long)

private data class LocalSnapshot(
    val loadavg: String?,
    val meminfo: String?,
    val stat: String?,
    val memoryUsedPercent: Int?,
    val processCpuTicks: Long?,
    val elapsedMs: Long
)

private fun readLocalSnapshot(context: Context): LocalSnapshot {
    // 只读需要的行并有界：/proc/stat、meminfo 整文件读入每轮都浪费 IO。
    fun readLines(path: String, maxLines: Int): String? = runCatching {
        File(path).bufferedReader().use { reader ->
            buildString {
                repeat(maxLines) {
                    val line = reader.readLine() ?: return@buildString
                    appendLine(line)
                }
            }
        }
    }.getOrNull()
    val stat = readLines("/proc/stat", 1)
    return LocalSnapshot(
        loadavg = readLines("/proc/loadavg", 1),
        // MemTotal/MemAvailable/MemFree/Buffers/Cached 都在前几行。
        meminfo = readLines("/proc/meminfo", 8),
        stat = stat,
        memoryUsedPercent = activityManagerMemoryPercent(context),
        // 系统 CPU 可读时不扫全部 /proc/<pid>（最耗电的一步），仅作兜底。
        processCpuTicks = if (stat?.startsWith("cpu ") == true) null else ownUidCpuTicks(),
        elapsedMs = SystemClock.elapsedRealtime()
    )
}

private fun activityManagerMemoryPercent(context: Context): Int? = runCatching {
    val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        ?: return null
    val info = ActivityManager.MemoryInfo()
    manager.getMemoryInfo(info)
    if (info.totalMem <= 0) return null
    val used = (info.totalMem - info.availMem).coerceIn(0L, info.totalMem)
    ((used * 100 + info.totalMem / 2) / info.totalMem).toInt()
}.getOrNull()

/**
 * 本 UID 全部进程的 utime+stime（ticks）：容器命令是同 UID 子进程，一并计入。
 * /proc 进程目录读不到时退回主进程累计 CPU 时间，至少有数可显。
 */
private fun ownUidCpuTicks(): Long? {
    val uid = Process.myUid()
    var total = 0L
    var found = false
    runCatching {
        File("/proc").listFiles()?.forEach { dir ->
            if (!dir.name.all { it.isDigit() }) return@forEach
            val status = runCatching { File(dir, "status").readText() }.getOrNull()
                ?: return@forEach
            val processUid = status.lineSequence()
                .firstOrNull { it.startsWith("Uid:") }
                ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull()
            if (processUid != uid) return@forEach
            val stat = runCatching { File(dir, "stat").readText() }.getOrNull()
                ?: return@forEach
            parseProcessCpuTicks(stat)?.let {
                total += it
                found = true
            }
        }
    }
    if (found) return total
    val ticksPerSecond = clockTicksPerSecond()
    return runCatching { Process.getElapsedCpuTime() * ticksPerSecond / 1_000L }.getOrNull()
}

/** /proc/<pid>/stat 的 utime+stime：comm 可能含空格/括号，从最后一个右括号后数。 */
internal fun parseProcessCpuTicks(stat: String): Long? {
    val rest = stat.substringAfterLast(") ", missingDelimiterValue = "")
    if (rest.isEmpty()) return null
    val fields = rest.trim().split(Regex("\\s+"))
    // 右括号后首字段是 state（总第 3 字段），utime/stime 为总第 14/15 字段。
    val utime = fields.getOrNull(11)?.toLongOrNull() ?: return null
    val stime = fields.getOrNull(12)?.toLongOrNull() ?: return null
    return utime + stime
}

private fun processCpuPercent(prev: ProcessCpuSample, snapshot: LocalSnapshot): Int? {
    val ticks = snapshot.processCpuTicks ?: return null
    val elapsedMs = snapshot.elapsedMs - prev.elapsedMs
    val deltaTicks = ticks - prev.ticks
    if (elapsedMs <= 0 || deltaTicks < 0) return null
    val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    val capacityTicks = elapsedMs * clockTicksPerSecond() * cores / 1_000.0
    if (capacityTicks <= 0) return null
    return (deltaTicks * 100.0 / capacityTicks).toInt().coerceIn(0, 100)
}

private fun clockTicksPerSecond(): Long =
    runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrNull()
        ?.takeIf { it > 0 } ?: 100L

@Composable
private fun DashboardCard(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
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
