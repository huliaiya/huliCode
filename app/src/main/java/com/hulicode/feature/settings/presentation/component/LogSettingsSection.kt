package com.hulicode.feature.settings.presentation.component

import androidx.compose.runtime.Composable
import com.hulicode.core.util.LogLevel
import com.hulicode.feature.settings.presentation.LogLevelFilter
import com.hulicode.feature.settings.presentation.LogSourceTab
import com.hulicode.feature.settings.presentation.LogViewerUiState

@Composable
internal fun LogSection(
    current: LogLevel,
    onOpenLevelSheet: () -> Unit,
    state: LogViewerUiState,
    onSelectSource: (LogSourceTab) -> Unit,
    onSelectFile: (String) -> Unit,
    onDeleteFile: (String) -> Unit,
    onSelectLevelFilter: (LogLevelFilter) -> Unit,
    onSelectTagFilter: (String?) -> Unit,
    onClearMcpFilter: () -> Unit,
    onLoadEarlier: () -> Unit,
    onLoadAiDetail: (Int) -> Unit,
    onRefresh: () -> Unit,
    onExportAll: () -> Unit = {}
) {
    LogViewerSection(
        current = current,
        onOpenLevelSheet = onOpenLevelSheet,
        state = state,
        onSelectSource = onSelectSource,
        onSelectFile = onSelectFile,
        onDeleteFile = onDeleteFile,
        onSelectLevelFilter = onSelectLevelFilter,
        onSelectTagFilter = onSelectTagFilter,
        onClearMcpFilter = onClearMcpFilter,
        onLoadEarlier = onLoadEarlier,
        onLoadAiDetail = onLoadAiDetail,
        onRefresh = onRefresh,
        onExportAll = onExportAll
    )
}
