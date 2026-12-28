package com.hulicode

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.core.theme.Spacing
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
    var resumeTick by remember { mutableStateOf(0) }
    LifecycleResumeEffect(Unit) { resumeTick++; onPauseOrDispose { } }
    LaunchedEffect(token, resumeTick) {
        if (token == null) {
            quota = null
            return@LaunchedEffect
        }
        // 先展示本机缓存，再刷新；me() 有 60 秒缓存，与账号入口共用不会重复打网关。
        quota = store.load(token)?.quota
        if (!client.isConfigured) return@LaunchedEffect
        try {
            val me = client.me(token)
            store.save(me.account, me.quota, token)
            quota = me.quota
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 网络波动保留缓存额度展示，不把已登录误报成未登录。
        }
    }
    DashboardCard(title = stringResource(R.string.home_quota_title)) {
        val current = quota
        when {
            token == null -> DashboardLine(stringResource(R.string.home_quota_login_hint))
            current == null -> DashboardLine(stringResource(R.string.home_quota_loading))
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
            StatusLine(
                label = profileName,
                value = stringResource(R.string.home_container_ready),
                ok = true
            )
            val stats = localStats
            if (stats != null) {
                StatsLines(stats)
            } else {
                DashboardLine(stringResource(R.string.home_stats_sampling))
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

/** 本地容器与宿主同机：直接读 /proc 采样 CPU/内存/负载，首页可见期间每 2 秒刷新。 */
@Composable
private fun rememberLocalSystemStats(enabled: Boolean): RemoteSystemStats? {
    var stats by remember { mutableStateOf<RemoteSystemStats?>(null) }
    LaunchedEffect(enabled) {
        if (!enabled) {
            stats = null
            return@LaunchedEffect
        }
        var prevCpu: RemoteSystemStatsParser.CpuTimes? = null
        while (isActive) {
            val snapshot = withContext(Dispatchers.IO) { readLocalProcSnapshot() }
            if (snapshot != null) {
                val cpu = RemoteSystemStatsParser.parseCpuTimes(snapshot)
                val load1 = RemoteSystemStatsParser.parseLoad1(snapshot)
                val memory = RemoteSystemStatsParser.parseMemoryUsedPercent(snapshot)
                val base = prevCpu
                if (cpu != null) prevCpu = cpu
                val cpuPercent = if (cpu != null && base != null) {
                    RemoteSystemStatsParser.cpuUsedPercent(base, cpu)
                } else {
                    null
                }
                if (load1 != null && memory != null && cpuPercent != null) {
                    stats = RemoteSystemStats(load1, memory, cpuPercent)
                }
            }
            delay(2_000L)
        }
    }
    return stats
}

private fun readLocalProcSnapshot(): String? = runCatching {
    // loadavg 必须在最前（解析器取首行）；任一文件读不到就整轮跳过，不拼半截数据。
    val loadavg = File("/proc/loadavg").readText()
    val meminfo = File("/proc/meminfo").readText()
    val stat = File("/proc/stat").readText()
    loadavg + meminfo + stat
}.getOrNull()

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
private fun StatusLine(label: String, value: String, ok: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(
                    if (ok) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.error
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
