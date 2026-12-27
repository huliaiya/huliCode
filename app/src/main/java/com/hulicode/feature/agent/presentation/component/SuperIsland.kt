package com.hulicode.feature.agent.presentation.component

import com.hulicode.R
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * 超级岛状态文案推导（纯逻辑）：只供系统超级岛/实时通知使用，
 * 应用内不再自绘悬浮岛。状态文案与细节（文件名/MCP 服务器·工具等）
 * 由 RunNotifier 组装进系统通知，再按品牌上岛。
 */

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
    // 重试必须排在工具之前：退避等待时上一工具可能还挂在运行表里，
    // 排在工具后「正在重试」永远显示不出来（文案与实现不符）。
    if (isRetrying) return SuperIslandText(R.string.super_island_retrying)
    val tool = runningToolName?.takeIf { it.isNotBlank() } ?: preparingTool?.takeIf { it.isNotBlank() }
    if (tool != null) {
        val detail = superIslandToolDetail(tool, runningToolArgs)
        val extra = runningToolCount - 1
        return SuperIslandText(
            labelRes = toolRunningLabelRes(tool, runningToolArgs),
            detail = if (extra > 0) listOfNotNull(detail, "+$extra").joinToString(" ") else detail
        )
    }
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
