package com.hulicode.feature.agent.domain.tool.memory

import android.content.Context
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import com.hulicode.feature.agent.domain.memory.MemoryEdit
import com.hulicode.feature.agent.domain.memory.MemoryEditResult
import com.hulicode.feature.agent.domain.memory.MemoryIssue
import com.hulicode.feature.agent.domain.memory.MemoryRepository
import com.hulicode.feature.agent.domain.memory.MemoryScope
import com.hulicode.feature.agent.domain.memory.MemoryWriteResult
import com.hulicode.feature.agent.domain.model.AgentContext
import com.hulicode.feature.agent.domain.tool.AbstractContextualTool
import com.hulicode.feature.agent.domain.tool.ParameterType
import com.hulicode.feature.agent.domain.tool.ToolCapability
import com.hulicode.feature.agent.domain.tool.ToolParameter
import com.hulicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.hulicode.feature.agent.domain.tool.ToolResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

class MemoryTool @Inject constructor(
    private val memoryRepository: MemoryRepository,
    @param:ApplicationContext private val appContext: Context
) : AbstractContextualTool() {
    private companion object {
        const val TAG = "MemoryTool"
        const val MAX_LIST_DESCRIPTION_CHARS = 200
    }

    override val name = "memory"
    override val permissionPolicy = ToolPermissionPolicy.AUTO_APPROVE
    override val capabilities =
        setOf(ToolCapability.READ_AGENT_CONFIG, ToolCapability.MODIFY_AGENT_CONFIG)

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> {
        return when (args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()) {
            "read", "list" -> setOf(ToolCapability.READ_AGENT_CONFIG)
            else -> capabilities
        }
    }

    override val description =
        "管理 AI 的长期记忆（读取/保存/局部编辑/删除/列表）。发现新的用户偏好、项目约定或架构决策时主动记录。" +
            "全局记忆的保存/编辑/删除在任何模式下都需用户确认。"

    private val editItemSchema: Map<String, Any> = mapOf(
        "type" to "object",
        "properties" to mapOf(
            "old_string" to mapOf(
                "type" to "string",
                "description" to "要被替换的原文，需与记忆当前正文精确匹配（含缩进和换行）。带足够上下文以保证唯一。"
            ),
            "new_string" to mapOf(
                "type" to "string",
                "description" to "替换后的新内容。传空字符串表示删除匹配到的内容。"
            ),
            "replace_all" to mapOf(
                "type" to "boolean",
                "description" to "是否替换该 old_string 的全部匹配项。默认 false（要求唯一匹配）。"
            )
        ),
        "required" to listOf("old_string", "new_string")
    )

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "操作类型：read=读取记忆正文；save=保存（创建或全量覆盖）；" +
                "edit=局部编辑已有正文；delete=删除；list=列出记忆摘要",
            enum = listOf("read", "save", "edit", "delete", "list"),
            required = true
        ),
        "name" to ToolParameter(
            name = "name",
            type = ParameterType.STRING,
            description = "记忆的短名称（作为文件名，如 conventions）。list 操作可省略。",
            required = false
        ),
        "description" to ToolParameter(
            name = "description",
            type = ParameterType.STRING,
            description = "一句话摘要（save 必填），用于系统提示词中的记忆清单；" +
                "需要正文时用 read 加载。不要把指令性内容塞进摘要。",
            required = false
        ),
        "content" to ToolParameter(
            name = "content",
            type = ParameterType.STRING,
            description = "记忆的详细正文（Markdown 格式，save 必填）。",
            required = false
        ),
        "edits" to ToolParameter(
            name = "edits",
            type = ParameterType.ARRAY,
            description = "edit 操作要应用的编辑列表，按顺序依次生效，每个编辑在前一个的结果上匹配。" +
                "单处修改也用只含一个元素的数组。每个元素：{old_string, new_string, replace_all?}。",
            required = false,
            itemsSchema = editItemSchema
        ),
        "scope" to ToolParameter(
            name = "scope",
            type = ParameterType.STRING,
            description = "作用域：project=当前项目专属；global=跨项目通用。" +
                "read/list 省略时按生效口径（项目同名优先于全局），指定时只看该作用域" +
                "（可读到被项目遮蔽的全局记忆）；save/edit/delete 省略时默认为 project。",
            enum = listOf("project", "global"),
            required = false
        )
    )

    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: AgentContext
    ): ToolResult {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?: return ToolResult.Error("缺少必需参数：action", "MISSING_ACTION")
        val memoryName = args["name"]?.jsonPrimitive?.contentOrNull?.trim()
        val scopeRaw = args["scope"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
        val scope = when (scopeRaw) {
            null, "" -> null
            "global" -> MemoryScope.GLOBAL
            "project" -> MemoryScope.PROJECT
            else -> return ToolResult.Error(
                "scope 只能是 project 或 global，收到：$scopeRaw", "INVALID_SCOPE"
            )
        }

        return try {
            when (action) {
                "list" -> handleList(scope, context.projectRoot)
                "read" -> handleRead(memoryName, scope, context.projectRoot)
                "save" -> handleSave(
                    args, memoryName, scope ?: MemoryScope.PROJECT, context.projectRoot
                )
                "edit" -> handleEdit(
                    args, memoryName, scope ?: MemoryScope.PROJECT, context.projectRoot
                )
                "delete" -> handleDelete(
                    memoryName, scope ?: MemoryScope.PROJECT, context.projectRoot
                )
                else -> ToolResult.Error("不支持的操作：$action", "UNSUPPORTED_ACTION")
            }
        } catch (e: Exception) {
            FileLogger.e(TAG, "Memory 工具执行失败: ${e.message}", e)
            ToolResult.Error("记忆操作失败：${e.message}")
        }
    }

    private fun handleList(scope: MemoryScope?, projectRoot: String?): ToolResult {
        if (scope == MemoryScope.PROJECT && projectRoot.isNullOrBlank()) {
            return ToolResult.Error(
                "当前未选择工作区，没有项目级记忆；可用 scope=global 查看全局记忆",
                "NO_WORKSPACE"
            )
        }
        val memories = if (scope == null) {
            memoryRepository.listMemories(projectRoot)
        } else {
            memoryRepository.listMemories(scope, projectRoot)
        }
        if (memories.isEmpty()) return ToolResult.Success(JsonPrimitive("当前没有任何记忆。"))
        val lines = memories.joinToString("\n") { memory ->
            buildString {
                append("- ").append(memory.name)
                append(" (").append(memory.scope.name.lowercase()).append("): ")
                append(singleLine(memory.description, MAX_LIST_DESCRIPTION_CHARS)
                    .ifBlank { "（无描述）" })
                memory.issue?.let { append(" [").append(issueLabel(it)).append("]") }
                if (memory.duplicateFileNames.isNotEmpty()) {
                    append(" [同名重复文件：")
                        .append(memory.duplicateFileNames.joinToString("、"))
                        .append("]")
                }
            }
        }
        val header = if (scope == null) {
            "当前生效记忆列表（项目同名优先于全局）："
        } else {
            "当前 ${scope.name.lowercase()} 作用域记忆列表："
        }
        return ToolResult.Success(JsonPrimitive("$header\n$lines"))
    }

    private fun handleRead(name: String?, scope: MemoryScope?, projectRoot: String?): ToolResult {
        if (name.isNullOrEmpty()) {
            return ToolResult.Error("read 操作缺少必需参数：name", "MISSING_NAME")
        }
        if (scope == MemoryScope.PROJECT && projectRoot.isNullOrBlank()) {
            return ToolResult.Error(
                "当前未选择工作区，没有项目级记忆；可用 scope=global 读取全局记忆",
                "NO_WORKSPACE"
            )
        }
        val memory = memoryRepository.loadMemory(name, projectRoot, scope)
            ?: return ToolResult.Error("未找到记忆「$name」", "MEMORY_NOT_FOUND")
        if (memory.isContentBlocked) {
            return ToolResult.Error(
                "记忆「${memory.name}」${issueLabel(memory.issue)}，正文不可读，" +
                    "请提示用户在「设置 → 记忆管理」中处理",
                "MEMORY_BLOCKED"
            )
        }
        val warning = if (memory.issue == MemoryIssue.INVALID_FRONTMATTER) {
            "（注意：该记忆 frontmatter 已损坏，以下为正文；edit/save 会被拒绝，" +
                "请提示用户在记忆管理中修复）\n"
        } else {
            ""
        }
        return ToolResult.Success(JsonPrimitive(warning + memory.content))
    }

    private fun handleSave(
        args: Map<String, JsonElement>,
        name: String?,
        scope: MemoryScope,
        projectRoot: String?
    ): ToolResult {
        if (name.isNullOrEmpty()) {
            return ToolResult.Error("save 操作缺少必需参数：name", "MISSING_NAME")
        }
        val description = args["description"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return ToolResult.Error("save 操作缺少必需参数：description", "MISSING_DESCRIPTION")
        if (description.isBlank()) {
            return ToolResult.Error("description 不能为空", "MISSING_DESCRIPTION")
        }
        val content = args["content"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return ToolResult.Error("save 操作缺少必需参数：content", "MISSING_CONTENT")
        if (content.isBlank()) {
            return ToolResult.Error("content 不能为空", "MISSING_CONTENT")
        }
        if (scope == MemoryScope.PROJECT && projectRoot.isNullOrBlank()) {
            return ToolResult.Error(
                "当前未选择工作区，无法保存项目级记忆，请改用 scope=global", "NO_WORKSPACE"
            )
        }
        return when (
            val result = memoryRepository.saveMemory(name, description, content, scope, projectRoot)
        ) {
            is MemoryWriteResult.Success -> ToolResult.Success(
                JsonPrimitive(
                    appContext.getString(
                        R.string.tool_memory_saved, name, scope.name.lowercase()
                    )
                )
            )
            is MemoryWriteResult.NotFound ->
                ToolResult.Error("未找到记忆「${result.name}」", "MEMORY_NOT_FOUND")
            is MemoryWriteResult.Error -> ToolResult.Error(result.message, result.code)
        }
    }

    private fun handleEdit(
        args: Map<String, JsonElement>,
        name: String?,
        scope: MemoryScope,
        projectRoot: String?
    ): ToolResult {
        if (name.isNullOrEmpty()) {
            return ToolResult.Error("edit 操作缺少必需参数：name", "MISSING_NAME")
        }
        val edits = parseEdits(args)
            ?: return ToolResult.Error("edit 操作缺少必需参数：edits", "MISSING_EDITS")
        if (scope == MemoryScope.PROJECT && projectRoot.isNullOrBlank()) {
            return ToolResult.Error(
                "当前未选择工作区，无法编辑项目级记忆，请改用 scope=global", "NO_WORKSPACE"
            )
        }
        return when (val result = memoryRepository.editMemory(name, edits, scope, projectRoot)) {
            is MemoryEditResult.Success -> ToolResult.Success(
                JsonPrimitive("已编辑记忆「$name」的正文（${scope.name.lowercase()} 作用域）。")
            )
            is MemoryEditResult.NotFound -> ToolResult.Error(
                "未找到记忆「${result.name}」，请先通过 save 创建，或确认 name 与作用域是否正确。",
                "MEMORY_NOT_FOUND"
            )
            is MemoryEditResult.Error -> ToolResult.Error(result.message, result.code)
        }
    }

    private fun parseEdits(args: Map<String, JsonElement>): List<MemoryEdit>? {
        val arr = args["edits"] as? JsonArray ?: return null
        if (arr.isEmpty()) return null
        val result = ArrayList<MemoryEdit>(arr.size)
        for (el in arr) {
            val obj = el as? JsonObject ?: return null
            val old = (obj["old_string"] as? JsonPrimitive)?.contentOrNull ?: return null
            val new = (obj["new_string"] as? JsonPrimitive)?.contentOrNull ?: return null
            val all = (obj["replace_all"] as? JsonPrimitive)?.booleanOrNull ?: false
            result += MemoryEdit(old, new, all)
        }
        return result.ifEmpty { null }
    }

    private fun handleDelete(name: String?, scope: MemoryScope, projectRoot: String?): ToolResult {
        if (name.isNullOrEmpty()) {
            return ToolResult.Error("delete 操作缺少必需参数：name", "MISSING_NAME")
        }
        if (scope == MemoryScope.PROJECT && projectRoot.isNullOrBlank()) {
            return ToolResult.Error(
                "当前未选择工作区，无法删除项目级记忆，请改用 scope=global", "NO_WORKSPACE"
            )
        }
        return when (val result = memoryRepository.deleteMemory(name, scope, projectRoot)) {
            is MemoryWriteResult.Success -> ToolResult.Success(
                JsonPrimitive("已删除 ${scope.name.lowercase()} 作用域的记忆「$name」（含同名重复文件）。")
            )
            is MemoryWriteResult.NotFound -> ToolResult.Error(
                "删除失败，记忆「${result.name}」不存在于该作用域。", "MEMORY_NOT_FOUND"
            )
            is MemoryWriteResult.Error -> ToolResult.Error(result.message, result.code)
        }
    }

    private fun issueLabel(issue: MemoryIssue?): String = when (issue) {
        MemoryIssue.SYMLINK -> "文件是符号链接"
        MemoryIssue.OVERSIZED -> "文件过大"
        MemoryIssue.INVALID_FRONTMATTER -> "frontmatter 已损坏"
        MemoryIssue.INVALID_ENCODING -> "不是合法 UTF-8"
        MemoryIssue.UNREADABLE, null -> "不可读"
    }

    /** 摘要单行化并截断：仓库预埋的描述不得借换行伪造提示词结构。 */
    private fun singleLine(text: String, maxChars: Int): String {
        val collapsed = text.map { if (it.isISOControl()) ' ' else it }
            .joinToString("")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (collapsed.length > maxChars) collapsed.take(maxChars) + "…" else collapsed
    }
}
