package com.hulicode.feature.settings.presentation.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.theme.semanticColors
import com.hulicode.core.ui.FloatingTabBar
import com.hulicode.core.ui.FloatingTabItem
import com.hulicode.core.util.LogLevel
import com.hulicode.feature.settings.presentation.LogLevelFilter
import com.hulicode.feature.settings.presentation.LogSearchMode
import com.hulicode.feature.settings.presentation.LogSourceTab
import com.hulicode.feature.settings.presentation.LogViewerUiState
import compose.icons.FeatherIcons
import compose.icons.feathericons.Activity
import compose.icons.feathericons.AlertCircle
import compose.icons.feathericons.Download
import compose.icons.feathericons.Cpu
import compose.icons.feathericons.FileText
import compose.icons.feathericons.X
import com.hulicode.core.ui.ModelSearchField
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.hulicode.core.ui.settingsPageBackground
import androidx.compose.foundation.layout.imePadding

/**
 * 诊断工作台式日志页：
 * - 顶部紧凑工具栏：文件选择 + 记录等级药丸、搜索栏（过滤/定位切换）、筛选胶囊行 + 右侧固定复制按钮；
 * - 中部圆角卡片视口：主日志与堆栈归并为同一条目共用底色、堆栈默认可折叠隐藏、分段加载更早、折行/横滑切换；
 * - 底部复用 Git 同款 [FloatingTabBar] 悬浮切换三类日志源（应用日志 / AI 请求 / 崩溃追踪）。
 */
@Composable
internal fun LogViewerSection(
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
    var showFileSheet by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var searchMode by remember { mutableStateOf(LogSearchMode.FILTER) }
    var aiErrorsOnly by remember { mutableStateOf(false) }
    var wrapLines by remember { mutableStateOf(true) }

    val textListState = rememberLazyListState()
    val aiListState = rememberLazyListState()
    val tabsScrolling by remember {
        derivedStateOf {
            when (state.source) {
                LogSourceTab.AI -> aiListState.isScrollInProgress
                LogSourceTab.APP, LogSourceTab.CRASH, LogSourceTab.JANK -> textListState.isScrollInProgress
            }
        }
    }

    // 搜索防抖：此前每个按键都在主线程对全部条目做 contains 过滤 +
    // 重建复制载荷，日志越多打字越卡。输入框显示原始 query，
    // 过滤/高亮/复制统一用防抖后的 debouncedQuery。
    var debouncedQuery by remember { mutableStateOf("") }
    LaunchedEffect(query) {
        if (query.isEmpty()) {
            debouncedQuery = ""
        } else {
            delay(250)
            debouncedQuery = query
        }
    }

    // 解析与过滤移出主线程：此前 remember 在组合（主线程）里解析整段
    // 日志（崩溃文本可达 2MB、跟随刷新每几秒重来一遍），是日志页
    // 打开/刷新卡顿的主因。解析期间保留上一份结果不闪空。
    var groupedEntries by remember { mutableStateOf<List<GroupedLogEntry>>(emptyList()) }
    LaunchedEffect(state.content, state.source) {
        groupedEntries = if (state.source == LogSourceTab.AI) {
            emptyList()
        } else {
            withContext(Dispatchers.Default) { parseGroupedLogEntries(state.content) }
        }
    }

    var filteredEntries by remember { mutableStateOf<List<GroupedLogEntry>>(emptyList()) }
    LaunchedEffect(groupedEntries, debouncedQuery, searchMode, state.source) {
        filteredEntries = when {
            state.source == LogSourceTab.AI -> emptyList()
            debouncedQuery.isBlank() || searchMode == LogSearchMode.FIND -> groupedEntries
            else -> withContext(Dispatchers.Default) {
                groupedEntries.filter { it.raw.contains(debouncedQuery, ignoreCase = true) }
            }
        }
    }

    val filteredAiBlocks = remember(state.aiBlocks, debouncedQuery, aiErrorsOnly, state.source) {
        if (state.source != LogSourceTab.AI) emptyList()
        else state.aiBlocks.filter { block ->
            val passErr = !aiErrorsOnly || block.isError
            val passQuery = debouncedQuery.isBlank() ||
                block.providerModel.contains(debouncedQuery, ignoreCase = true) ||
                block.methodUrl.contains(debouncedQuery, ignoreCase = true) ||
                "#${block.seq}".contains(debouncedQuery, ignoreCase = true)
            passErr && passQuery
        }
    }

    // 复制载荷封顶构建：此前每次重组把全部条目（AI 详情单条可达
    // 4MB）join 成一整串驻留内存，复制超大文本还会卡剪贴板。
    // 超过上限只带前段并注明，完整内容走一键导出。
    val copyTruncatedNotice = stringResource(R.string.log_copy_truncated)
    val copyPayload = remember(
        state.source, filteredEntries, filteredAiBlocks, state.aiBlockDetails, debouncedQuery, copyTruncatedNotice
    ) {
        val capChars = 200_000
        val sb = StringBuilder()
        fun appendCapped(text: String, separator: String): Boolean {
            if (sb.isNotEmpty()) sb.append(separator)
            val room = capChars - sb.length
            if (room <= 0) return false
            if (text.length <= room) {
                sb.append(text)
                return true
            }
            sb.append(text, 0, room)
            return false
        }
        var complete = true
        when (state.source) {
            LogSourceTab.AI -> {
                for (block in filteredAiBlocks) {
                    val text = state.aiBlockDetails[block.id]?.rawText
                        ?: "#${block.seq} [${block.providerModel}] ${block.requestTime} ${block.methodUrl}"
                    if (!appendCapped(text, "\n\n")) { complete = false; break }
                }
            }
            LogSourceTab.APP, LogSourceTab.CRASH, LogSourceTab.JANK -> {
                for (entry in filteredEntries) {
                    if (debouncedQuery.isNotBlank() && searchMode == LogSearchMode.FIND &&
                        !entry.raw.contains(debouncedQuery, ignoreCase = true)
                    ) continue
                    if (!appendCapped(entry.raw, "\n")) { complete = false; break }
                }
            }
        }
        if (!complete) sb.append("\n").append(copyTruncatedNotice)
        sb.toString()
    }

    val selectedFileItem = remember(state.files, state.selectedFileName) {
        state.files.firstOrNull { it.fileName == state.selectedFileName }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                // 底距取子栏留距（大字体版）与主栏留距较大者：固定 84dp 在大字体/
                // 系统导航条下会被子胶囊吃穿，日志视口底部被挡。
                .padding(
                    start = Spacing.lg, end = Spacing.lg, top = Spacing.xs,
                    bottom = maxOf(
                        com.hulicode.core.ui.floatingTabBarClearance(
                            androidx.compose.ui.platform.LocalDensity.current.fontScale
                        ),
                        com.hulicode.core.ui.LocalBottomBarClearance.current
                    )
                ),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            // ── 1. 文件选择 + 记录等级药丸 ──
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LogFilePickerPill(
                    selected = selectedFileItem,
                    hasFiles = state.files.isNotEmpty(),
                    onClick = { showFileSheet = true },
                    modifier = Modifier.weight(1f)
                )
                LogLevelPill(
                    level = current,
                    onClick = onOpenLevelSheet
                )
            }

            // ── 2. 搜索框 + 过滤/定位切换胶囊 ──
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                ModelSearchField(
                    query = query,
                    onQueryChange = { query = it },
                    placeholder = stringResource(R.string.log_search_hint),
                    modifier = Modifier.weight(1f),
                    trailing = if (query.isNotEmpty()) {
                        {
                            IconButton(
                                onClick = { query = "" },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    FeatherIcons.X,
                                    contentDescription = stringResource(R.string.common_clear),
                                    tint = MaterialTheme.semanticColors.subtleText,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        }
                    } else null
                )
                if (state.source != LogSourceTab.AI) {
                    SearchModeTogglePill(
                        mode = searchMode,
                        onToggle = {
                            searchMode = if (searchMode == LogSearchMode.FILTER) {
                                LogSearchMode.FIND
                            } else {
                                LogSearchMode.FILTER
                            }
                        }
                    )
                }
            }

            // ── 3. 筛选胶囊条 + 同行右侧固定复制按钮 ──
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                when (state.source) {
                    LogSourceTab.APP -> AppFilterChipsRow(
                        levelFilter = state.levelFilter,
                        onSelectLevelFilter = onSelectLevelFilter,
                        mcpServerName = state.filterServerName,
                        onClearMcpFilter = onClearMcpFilter,
                        tagFilter = state.filterTag,
                        onClearTagFilter = { onSelectTagFilter(null) },
                        modifier = Modifier.weight(1f)
                    )

                    LogSourceTab.AI -> {
                        val errCount = remember(state.aiBlocks) { state.aiBlocks.count { it.isError } }
                        AiFilterChipsRow(
                            errorsOnly = aiErrorsOnly,
                            errorCount = errCount,
                            onSelectErrorsOnly = { aiErrorsOnly = it },
                            modifier = Modifier.weight(1f)
                        )
                    }

                    LogSourceTab.CRASH, LogSourceTab.JANK -> Spacer(Modifier.weight(1f))
                }

                CompactCopyButton(
                    text = copyPayload,
                    enabled = copyPayload.isNotEmpty()
                )
                // 一键导出全部诊断日志（应用/AI 请求/崩溃/卡顿打包 zip 分享），不用进顶栏菜单。
                Surface(
                    onClick = onExportAll,
                    enabled = !state.exporting,
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = if (state.exporting) 0.06f else 0.12f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (state.exporting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                        } else {
                            Icon(
                                FeatherIcons.Download,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                        Text(
                            text = stringResource(
                                if (state.exporting) R.string.log_exporting else R.string.log_export_all
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            // ── 4. 圆角卡片日志视口 ──
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                shape = RoundedCornerShape(com.hulicode.core.theme.LocalCardCornerRadiusDp.current.dp),
                color = MaterialTheme.semanticColors.cardSurface,
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
            ) {
                when {
                    state.loading -> Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.dp)
                    }

                    state.error != null -> Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(Spacing.lg),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = state.error,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    // 后台解析未完成时转圈，避免闪一下「暂无日志」。
                    state.source != LogSourceTab.AI && state.content.isNotBlank() &&
                        groupedEntries.isEmpty() -> Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.dp)
                    }

                    state.source == LogSourceTab.AI -> AiLogsViewport(
                        currentLevel = current,
                        onOpenLevelSheet = onOpenLevelSheet,
                        state = state,
                        blocks = filteredAiBlocks,
                        listState = aiListState,
                        query = debouncedQuery,
                        filterActive = debouncedQuery.isNotBlank() || aiErrorsOnly,
                        onLoadEarlier = onLoadEarlier,
                        onLoadDetail = onLoadAiDetail
                    )

                    else -> TextLogsViewport(
                        state = state,
                        entries = filteredEntries,
                        listState = textListState,
                        query = debouncedQuery,
                        searchMode = searchMode,
                        wrapLines = wrapLines,
                        onToggleWrap = { wrapLines = !wrapLines },
                        onTagClick = onSelectTagFilter,
                        onLoadEarlier = onLoadEarlier,
                        onRefresh = onRefresh
                    )
                }
            }
        }

        // ── 5. 底部悬浮液态玻璃 Tab 栏（对齐 GitScreen） ──
        FloatingTabBar(
            selected = state.source.ordinal,
            onSelect = { index -> onSelectSource(LogSourceTab.entries[index]) },
            items = listOf(
                FloatingTabItem(FeatherIcons.FileText, stringResource(R.string.log_source_app)),
                FloatingTabItem(FeatherIcons.Cpu, stringResource(R.string.log_source_ai)),
                FloatingTabItem(FeatherIcons.AlertCircle, stringResource(R.string.log_source_crash)),
                FloatingTabItem(FeatherIcons.Activity, stringResource(R.string.log_source_jank))
            ),
            maskColor = settingsPageBackground(),
            isScrolling = tabsScrolling,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }

    if (showFileSheet) {
        LogFileSheet(
            files = state.files,
            selectedFileName = state.selectedFileName,
            onSelect = {
                onSelectFile(it)
                showFileSheet = false
            },
            onDelete = onDeleteFile,
            onDismiss = { showFileSheet = false }
        )
    }
}
