package com.hulicode.feature.agent.presentation.component

import androidx.lifecycle.ViewModel
import com.hulicode.feature.execution.domain.RemoteSystemStats
import com.hulicode.feature.execution.domain.RemoteSystemStatsMonitor
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/** 主对话悬浮层的远端系统统计来源：转发执行内核的只读 StateFlow。 */
@HiltViewModel
class RemoteSystemStatsViewModel @Inject constructor(
    monitor: RemoteSystemStatsMonitor
) : ViewModel() {
    val stats: StateFlow<RemoteSystemStats?> = monitor.stats
}
