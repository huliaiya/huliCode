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
internal fun SuperIsland(label: String?, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = !label.isNullOrBlank(),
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
                    .background(Color(0xFF4ADE80))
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
    isCancelling: Boolean
): SuperIslandText? {
    if (awaitingApproval) return SuperIslandText(R.string.super_island_awaiting_approval)
    if (isCompacting) return SuperIslandText(R.string.super_island_compacting)
    if (isCancelling) return SuperIslandText(R.string.super_island_cancelling)
    val tool = runningToolName?.takeIf { it.isNotBlank() } ?: preparingTool?.takeIf { it.isNotBlank() }
    if (tool != null) {
        return SuperIslandText(
            labelRes = toolRunningLabelRes(tool, runningToolArgs),
            detail = superIslandToolDetail(tool, runningToolArgs)
        )
    }
    if (!pluginThinkingLabel.isNullOrBlank()) return SuperIslandText(0, pluginThinkingLabel)
    if (isBusy) return SuperIslandText(R.string.chat_status_thinking)
    return null
}

/** 工具细节：文件类取文件名，MCP 取「服务器 · 工具」，其余取工具名本身。 */
internal fun superIslandToolDetail(toolName: String, toolArgs: String?): String? {
    val name = toolName.lowercase()
    if (name.startsWith("mcp__")) {
        val parts = toolName.split("__").filter { it.isNotBlank() }
        // mcp__<server>__<tool>
        return if (parts.size >= 3) "${parts[1]} · ${parts.drop(2).joinToString("__")}" else toolName
    }
    if (name in setOf("writefile", "editfile", "readfile", "sendfile", "viewimage")) {
        val path = toolArgString(toolArgs, "path")
            ?: toolArgString(toolArgs, "filePath")
            ?: toolArgString(toolArgs, "file_path")
        val fileName = path?.substringAfterLast('/')?.substringAfterLast('\\')?.takeIf { it.isNotBlank() }
        if (fileName != null) return fileName
    }
    if (name == "bash" || name == "terminal") {
        val command = toolArgString(toolArgs, "command")?.trim()
        val first = command?.split(Regex("\\s+"))?.firstOrNull()?.substringAfterLast('/')
        if (!first.isNullOrBlank()) return first
    }
    return toolName
}

private fun toolArgString(toolArgs: String?, key: String): String? {
    if (toolArgs.isNullOrBlank()) return null
    return runCatching {
        (Json.parseToJsonElement(toolArgs).jsonObject[key] as? JsonPrimitive)
            ?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()
}

@Composable
internal fun superIslandLabel(text: SuperIslandText?): String? {
    if (text == null) return null
    if (text.labelRes == 0) return text.detail
    val base = stringResource(text.labelRes)
    return if (text.detail.isNullOrBlank()) base else "$base · ${text.detail}"
}
