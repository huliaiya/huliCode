package com.hulicode.feature.agent.presentation.component

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import kotlinx.serialization.json.Json
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/** 应用内超级岛的固定高度（dp），定位计算与渲染共用。 */
internal const val SUPER_ISLAND_HEIGHT_DP = 32f

/**
 * 应用内超级岛的顶部偏移（dp）：贴合状态栏/挖孔区垂直居中，
 * 横竖屏都按当前 insets 算；无状态栏 inset（如横屏沉浸）时贴顶留 4dp。
 */
internal fun superIslandTopOffsetDp(
    statusBarTopDp: Float,
    displayCutoutTopDp: Float,
    islandHeightDp: Float = SUPER_ISLAND_HEIGHT_DP
): Float {
    val inset = maxOf(statusBarTopDp, displayCutoutTopDp)
    if (inset <= 0f) return 4f
    return maxOf(2f, (inset - islandHeightDp) / 2f)
}

/**
 * 顶部超级岛（应用内兜底）：系统岛不可用时在状态栏/挖孔区居中显示的
 * 黑色悬浮状态岛，实时显示 AI 在做什么（思考 / 调用工具 / 写文件 / MCP /
 * 命令 / 压缩 / 等审批）。纯展示；开关在设置 → 通用，默认开启。
 */
@Composable
internal fun SuperIsland(text: SuperIslandText?, modifier: Modifier = Modifier) {
    val label = superIslandLabel(text)
    val terminal = text?.labelRes == R.string.super_island_completed ||
        text?.labelRes == R.string.super_island_failed
    var terminalVisible by remember(text) { mutableStateOf(true) }
    LaunchedEffect(text) {
        if (terminal) {
            delay(4_000)
            terminalVisible = false
        }
    }
    AnimatedVisibility(
        visible = !label.isNullOrBlank() && (!terminal || terminalVisible),
        enter = fadeIn() + slideInVertically { -it / 2 },
        exit = fadeOut() + slideOutVertically { -it / 2 },
        modifier = modifier
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = SUPER_ISLAND_HEIGHT_DP.dp)
                .widthIn(max = 320.dp)
                .clip(RoundedCornerShape(50))
                .background(Color.Black.copy(alpha = 0.92f))
                .padding(horizontal = Spacing.md, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(
                        when (text?.labelRes) {
                            R.string.super_island_failed -> Color(0xFFF87171)
                            R.string.super_island_awaiting_approval -> Color(0xFFFBBF24)
                            else -> Color(0xFF4ADE80)
                        }
                    )
            )
            Text(
                text = label.orEmpty(),
                color = Color.White,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** 超级岛文案的纯逻辑结果：基础文案资源 + 可选细节（文件名 / MCP 服务器·工具 / 工具名）。 */
internal data class SuperIslandText(val labelRes: Int, val detail: String? = null)

/**
 * 由运行态推导超级岛文案。优先级：等审批 > 压缩 > 正在执行的工具 >
 * 准备中的工具 > 插件自定义 > 思考。空闲返回 null（岛自动收起）。
 */
internal fun superIslandText(
    isBusy: Boolean,
    runningToolName: String?,
    runningToolArgs: String?,
    preparingTool: String?,
    pluginThinkingLabel: String?,
    isCompacting: Boolean,
    awaitingApproval: Boolean,
    isCancelling: Boolean,
    runningToolCount: Int = 1,
    isRetrying: Boolean = false,
    isQueued: Boolean = false,
    isCompleted: Boolean = false,
    isFailed: Boolean = false
): SuperIslandText? {
    if (awaitingApproval) return SuperIslandText(R.string.super_island_awaiting_approval)
    if (isCompacting) return SuperIslandText(R.string.super_island_compacting)
    if (isCancelling) return SuperIslandText(R.string.super_island_cancelling)
    val tool = runningToolName?.takeIf { it.isNotBlank() } ?: preparingTool?.takeIf { it.isNotBlank() }
    if (tool != null) {
        val detail = superIslandToolDetail(tool, runningToolArgs)
        val extra = runningToolCount - 1
        return SuperIslandText(
            labelRes = toolRunningLabelRes(tool, runningToolArgs),
            detail = if (extra > 0) listOfNotNull(detail, "+$extra").joinToString(" ") else detail
        )
    }
    if (isRetrying) return SuperIslandText(R.string.super_island_retrying)
    if (!pluginThinkingLabel.isNullOrBlank()) return SuperIslandText(0, pluginThinkingLabel)
    if (isBusy) return SuperIslandText(R.string.chat_status_thinking)
    if (isQueued) return SuperIslandText(R.string.super_island_queued)
    if (isFailed) return SuperIslandText(R.string.super_island_failed)
    if (isCompleted) return SuperIslandText(R.string.super_island_completed)
    return null
}

/** 工具细节：文件取文件名、搜索取关键词、网页取域名、MCP 与插件取「来源 · 工具」，其余取工具名。 */
internal fun superIslandToolDetail(toolName: String, toolArgs: String?): String? {
    val name = toolName.lowercase()
    if (name.startsWith("mcp__") || name.startsWith("plugin__")) {
        val parts = toolName.split("__").filter { it.isNotBlank() }
        return if (parts.size >= 3) "${parts[1]} · ${parts.drop(2).joinToString("__")}" else toolName
    }
    val detail = when (name) {
        "writefile", "editfile", "readfile", "sendfile", "viewimage", "list" ->
            fileNameOf(
                toolArgString(toolArgs, "path", "filePath", "file_path", "dir", "directory")
                    ?: toolArgFirstString(toolArgs, "paths")
            )
        "search", "websearch" ->
            toolArgString(toolArgs, "query", "pattern", "keyword", "regex")
        "webfetch", "browser" ->
            hostOf(toolArgString(toolArgs, "url"))
                ?: toolArgString(toolArgs, "action")
        "bash", "terminal", "shizuku", "root" ->
            toolArgString(toolArgs, "command")?.trim()
                ?.split(Regex("\\s+"))?.firstOrNull()?.substringAfterLast('/')
                ?: toolArgString(toolArgs, "action")
        "phonecontrol" -> toolArgString(toolArgs, "action", "globalAction")
        "task" -> toolArgString(toolArgs, "agent", "name", "title", "action")
        "loadskill" -> toolArgString(toolArgs, "skill_name", "name", "skill")
        "managemcp" -> toolArgString(toolArgs, "server_name", "name", "action")
        "memory" -> toolArgString(toolArgs, "key", "action")
        "generateimage" -> toolArgString(toolArgs, "output_path", "path")?.let { fileNameOf(it) }
        "appcontrol" -> toolArgString(toolArgs, "action", "key")
        else -> null
    }
    return detail?.let { compactDetail(it) } ?: toolName
}

private fun compactDetail(raw: String): String? {
    val oneLine = raw.replace(Regex("\\s+"), " ").trim()
    if (oneLine.isEmpty()) return null
    return if (oneLine.length <= 24) oneLine else oneLine.take(23) + "…"
}

private fun fileNameOf(path: String?): String? =
    path?.trim()?.trimEnd('/', '\\')?.substringAfterLast('/')?.substringAfterLast('\\')
        ?.takeIf { it.isNotBlank() }

private fun hostOf(url: String?): String? {
    val value = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val afterScheme = value.substringAfter("://", value)
    return afterScheme.substringBefore('/').substringBefore('?')
        .substringAfterLast('@').substringBefore(':').takeIf { it.isNotBlank() }
}

private fun toolArgString(toolArgs: String?, vararg keys: String): String? {
    if (toolArgs.isNullOrBlank()) return null
    val obj = runCatching { Json.parseToJsonElement(toolArgs).jsonObject }.getOrNull() ?: return null
    for (key in keys) {
        val value = (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()
        if (!value.isNullOrEmpty()) return value
    }
    return null
}

private fun toolArgFirstString(toolArgs: String?, key: String): String? {
    if (toolArgs.isNullOrBlank()) return null
    return runCatching {
        val array = Json.parseToJsonElement(toolArgs).jsonObject[key] as? JsonArray
        (array?.firstOrNull() as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
    }.getOrNull()
}

@Composable
internal fun superIslandLabel(text: SuperIslandText?): String? {
    if (text == null) return null
    if (text.labelRes == 0) return text.detail
    val base = stringResource(text.labelRes)
    return if (text.detail.isNullOrBlank()) base else "$base · ${text.detail}"
}
