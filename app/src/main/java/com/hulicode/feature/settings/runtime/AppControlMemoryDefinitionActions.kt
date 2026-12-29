package com.hulicode.feature.settings.runtime

import com.hulicode.core.workspace.FileAccessProvider
import com.hulicode.feature.agent.domain.memory.Memory
import com.hulicode.feature.agent.domain.memory.MemoryIssue
import com.hulicode.feature.agent.domain.memory.MemoryParser
import com.hulicode.feature.agent.domain.memory.MemoryRepository
import com.hulicode.feature.agent.domain.memory.MemorySaveOptions
import com.hulicode.feature.agent.domain.memory.MemoryScope
import com.hulicode.feature.agent.domain.memory.MemorySource
import com.hulicode.feature.agent.domain.memory.MemoryWriteResult
import com.hulicode.feature.agent.domain.model.AgentMode
import com.hulicode.feature.agent.domain.model.ReasoningEffort
import com.hulicode.feature.agent.domain.permission.SensitiveToolArguments
import com.hulicode.feature.agent.domain.repository.AIProviderRepository
import com.hulicode.feature.agent.domain.skill.SkillEntry
import com.hulicode.feature.agent.domain.skill.SkillForm
import com.hulicode.feature.agent.domain.skill.SkillParser
import com.hulicode.feature.agent.domain.skill.SkillRepository
import com.hulicode.feature.agent.domain.skill.SkillSaveError
import com.hulicode.feature.agent.domain.skill.SkillScope
import com.hulicode.feature.agent.domain.subagent.AgentDefinition
import com.hulicode.feature.agent.domain.subagent.AgentDefinitionEntry
import com.hulicode.feature.agent.domain.subagent.AgentDefinitionForm
import com.hulicode.feature.agent.domain.subagent.AgentDefinitionParser
import com.hulicode.feature.agent.domain.subagent.AgentDefinitionRepository
import com.hulicode.feature.agent.domain.subagent.AgentDefinitionScope
import com.hulicode.feature.agent.domain.subagent.AgentSaveError
import com.hulicode.feature.agent.domain.subagent.InjectPart
import com.hulicode.feature.agent.domain.tool.ToolResult
import com.hulicode.feature.execution.domain.ActiveWorkspacePathSource
import com.hulicode.feature.execution.domain.ContainerInstaller
import dagger.Lazy
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * appControl 的记忆与技能/子代理定义动作：把此前只能靠文件工具改定义文件、
 * 靠 memory 工具改记忆的入口收成正式 action，全部走既有仓储落盘。
 *
 * 口径要点（与仓储实现一致，不另立规则）：
 * - 记忆同名项目级优先于全局；技能同名全局优先于项目级（防仓库预埋同名
 *   技能劫持用户全局技能，见 SkillRepository.mergeAll / loadInstructions）；
 *   子代理同名项目级优先于全局。插件条目永远不覆盖自建条目。
 * - list_memories 默认只给摘要（名称/作用域/描述截断），不给正文，与
 *   memory 工具 list 一致：记忆可能含隐私，整表灌正文既爆上下文又扩大
 *   暴露面；带 memory_name 精确指定一条时才回正文（对应 memory 工具
 *   read），且截断并标注。query 只按名称/描述过滤，不搜正文。
 * - save_* 为 upsert + 部分更新：传 identity 参数（memory_name /
 *   skill_name / subagent_name）改现有条目，config.name 与现名不同即
 *   改名；只传 config.name 时同名存在即修改、不存在即新建。config 省略
 *   的字段沿用现有值，新建时正文类字段必填。未知 config 字段拒绝。
 * - 插件技能/子代理拒绝保存与删除（经 set_plugin_enabled 管理对应
 *   插件）；内置技能（ContainerInstaller.BUILTIN_SKILLS，启动时递归
 *   覆盖释放）拒绝保存与删除，停用走 set_skill_enabled；内置种子子
 *   代理 Explore（assets/agents/explore.md，仅不存在时释放、用户修改
 *   保留）拒绝删除但允许修改。
 * - 被同名条目遮蔽（shadowed）的自建定义，仓储 save/delete 按合并清单
 *   定位会找不到它（合并后只剩生效层），故遮蔽层条目改走直写其原
 *   文件/目录：路径先做根目录内校验，序列化复用仓储同一 Parser。
 *   子代理遮蔽层直写不递增 definitionsVersion——它本就不在可派发
 *   清单里，生效层被删/改名时仓储路径会递增版本，届时自然可见。
 * - 全部写操作都应走强确认：[sensitiveDetail] 对写 action 返回非空
 *   详情（正文只给脱敏摘要 + 字符数），只读 action 返回 null。
 *
 * 依赖全部 Lazy：技能/子代理/记忆仓储与文件访问都可能触发目录扫描或
 * 执行环境初始化，只在对应 action 被调用时才实例化。
 */
@Singleton
class AppControlMemoryDefinitionActions @Inject constructor(
    private val skillRepository: Lazy<SkillRepository>,
    private val agentDefinitionRepository: Lazy<AgentDefinitionRepository>,
    private val memoryRepository: Lazy<MemoryRepository>,
    private val fileAccess: Lazy<FileAccessProvider>,
    private val workspacePathSource: Lazy<ActiveWorkspacePathSource>,
    private val providerRepository: Lazy<AIProviderRepository>
) {

    // ------------------------------------------------------------------
    // 记忆
    // ------------------------------------------------------------------

    /** 只读：列记忆摘要（可 query 过滤、分页），或带 memory_name 读一条正文。 */
    suspend fun listMemories(args: Map<String, JsonElement>): ToolResult =
        runAction { listMemoriesImpl(args) }

    /** 写（强确认）：新建/修改/改名一条记忆，skill_scope 省略按 global。 */
    suspend fun saveMemory(args: Map<String, JsonElement>): ToolResult =
        runAction { saveMemoryImpl(args) }

    /** 写（强确认）：删除一条记忆（含同名重复文件），不可恢复。 */
    suspend fun deleteMemory(args: Map<String, JsonElement>): ToolResult =
        runAction { deleteMemoryImpl(args) }

    // ------------------------------------------------------------------
    // 技能定义
    // ------------------------------------------------------------------

    /** 写（强确认）：新建/修改/改名全局或项目技能定义。 */
    suspend fun saveSkillDefinition(args: Map<String, JsonElement>): ToolResult =
        runAction { saveSkillDefinitionImpl(args) }

    /** 写（强确认）：删除技能定义目录（含目录内脚本/附件），不可恢复。 */
    suspend fun deleteSkillDefinition(args: Map<String, JsonElement>): ToolResult =
        runAction { deleteSkillDefinitionImpl(args) }

    // ------------------------------------------------------------------
    // 子代理定义
    // ------------------------------------------------------------------

    /** 写（强确认）：新建/修改/改名全局或项目子代理定义。 */
    suspend fun saveSubagentDefinition(args: Map<String, JsonElement>): ToolResult =
        runAction { saveSubagentDefinitionImpl(args) }

    /** 写（强确认）：删除子代理定义文件，不可恢复。 */
    suspend fun deleteSubagentDefinition(args: Map<String, JsonElement>): ToolResult =
        runAction { deleteSubagentDefinitionImpl(args) }

    /**
     * 强确认详情：写 action 一律返回非空（参数不合法时也返回，并明示
     * 确认后仍会被拒绝、不会落盘，避免降级为普通确认盲批）；只读或
     * 未知 action 返回 null。正文只给脱敏摘要与字符数，不整段回显。
     */
    suspend fun sensitiveDetail(action: String, args: Map<String, JsonElement>): String? {
        val normalized = action.trim().lowercase()
        if (normalized !in WRITE_ACTIONS) return null
        return try {
            withContext(Dispatchers.IO) { sensitiveDetailImpl(normalized, args) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ArgException) {
            "⚠ ${actionLabel(normalized)}\n参数校验将失败：${e.message}\n" +
                "确认后执行仍会被拒绝，不会落盘；请修正参数后重试。"
        } catch (e: Exception) {
            "⚠ ${actionLabel(normalized)}\n敏感详情读取失败（${e.javaClass.simpleName}），" +
                "已按敏感变更处理：请在 App 内核对参数预览后再决定。"
        }
    }

    private suspend fun sensitiveDetailImpl(action: String, args: Map<String, JsonElement>): String =
        when (action) {
            "save_memory" -> {
                val draft = parseMemoryDraft(args)
                buildString {
                    append("⚠ ${if (draft.created) "新建" else "覆盖"}记忆「${draft.name}」")
                    append("（作用域 ${draft.scope.name.lowercase()}）")
                    if (draft.renamedFrom != null) append("\n改名：${draft.renamedFrom} → ${draft.name}")
                    append("\n描述：${excerpt(draft.description, 160)}")
                    draft.existing?.let {
                        append("\n当前描述：${excerpt(it.description, 160)}")
                        append("\n当前正文 ${it.content.length} 字符")
                    }
                    append("\n新正文 ${draft.content.length} 字符，摘要：${excerpt(draft.content, 160)}")
                    append(
                        if (draft.scope == MemoryScope.GLOBAL) {
                            "\n保存后该记忆摘要将注入后续所有会话的系统提示词（跨项目）。"
                        } else {
                            "\n保存后该记忆摘要将注入当前工作区后续会话的系统提示词，" +
                                "同名时遮蔽全局记忆。"
                        }
                    )
                }
            }
            "delete_memory" -> {
                val target = resolveMemoryTarget(args)
                buildString {
                    append("⚠ 删除记忆「${target.memory.name}」（作用域 ${target.scope.name.lowercase()}，不可恢复）")
                    append("\n描述：${excerpt(target.memory.description, 160)}")
                    target.full?.let { append("\n正文 ${it.content.length} 字符") }
                    target.memory.issue?.let { append("\n该文件存在问题：${memoryIssueLabel(it)}") }
                    if (target.memory.duplicateFileNames.isNotEmpty()) {
                        append("\n同名重复文件一并删除：${target.memory.duplicateFileNames.joinToString("、")}")
                    }
                    append(memoryFallbackNote(target.memory.name, target.scope, target.projectRoot))
                }
            }
            "save_skill_definition" -> {
                val draft = parseSkillDraft(args)
                buildString {
                    append("⚠ ${if (draft.created) "新建" else "覆盖"}技能定义「${draft.name}」")
                    append("（作用域 ${draft.scope.name.lowercase()}）")
                    if (draft.renamedFrom != null) append("\n改名：${draft.renamedFrom} → ${draft.name}（目录名不变）")
                    append("\n描述：${excerpt(draft.description, 160)}")
                    append("\nrequiredTools：${draft.requiredTools.joinToString(", ").ifBlank { "（无）" }}")
                    draft.existing?.let { append("\n当前指令正文 ${it.skill.instructions.length} 字符") }
                    append("\n新指令正文 ${draft.instructions.length} 字符，摘要：${excerpt(draft.instructions, 160)}")
                    if (draft.shadowed) {
                        append("\n注意：全局已有同名技能且优先于项目级，本条保存后仍被遮蔽、不生效。")
                    }
                    if (draft.name.lowercase() in skillRepository.get().disabledNames()) {
                        append("\n注意：该技能当前被禁用，保存后仍保持禁用，需 set_skill_enabled 开启。")
                    }
                    append("\n保存后技能说明将进入技能清单，指令正文可被 loadSkill 注入 AI 上下文。")
                }
            }
            "delete_skill_definition" -> {
                val target = resolveSkillTarget(args)
                buildString {
                    append("⚠ 删除技能定义「${target.entry.skill.name}」")
                    append("（作用域 ${target.entry.scope.name.lowercase()}，不可恢复）")
                    append("\n描述：${excerpt(target.entry.skill.description, 160)}")
                    append("\n指令正文 ${target.entry.skill.instructions.length} 字符")
                    target.entry.skill.dirPath?.let { append("\n将删除整个技能目录（含脚本/附件）：$it") }
                    append(skillFallbackNote(target.entry.skill.name, target.entry.scope))
                }
            }
            "save_subagent_definition" -> {
                val draft = parseSubagentDraft(args)
                buildString {
                    append("⚠ ${if (draft.created) "新建" else "覆盖"}子代理定义「${draft.name}」")
                    append("（作用域 ${draft.scope.name.lowercase()}）")
                    if (draft.renamedFrom != null) append("\n改名：${draft.renamedFrom} → ${draft.name}")
                    if (draft.builtinSeeded) append("\n该定义为内置种子 Explore，修改会被保留、不被启动释放覆盖。")
                    append("\n描述：${excerpt(draft.description, 160)}")
                    append("\n绑定模型：${draft.providerId ?: "（继承父会话）"} / ${draft.model ?: "（继承父会话）"}")
                    append("\n思考强度：${draft.reasoningEffort ?: "（继承父会话）"}；模式：${draft.mode?.name?.lowercase() ?: "（继承父会话）"}")
                    if (draft.mode == AgentMode.AUTO) {
                        append("\n注意：mode=auto 时子代理实际模式仍不超过父会话，父会话非 AUTO 时不会放大权限。")
                    }
                    append(
                        "\n工具白名单：" + if (draft.allowedTools.isEmpty()) {
                            "（空 = 继承全量工具）"
                        } else {
                            draft.allowedTools.joinToString(", ")
                        }
                    )
                    append("\n工具黑名单：${draft.disallowedTools.joinToString(", ").ifBlank { "（无）" }}")
                    append(
                        "\n注入片段：" + if (draft.inject.isEmpty()) {
                            "none（不注入）"
                        } else {
                            InjectPart.entries.filter { it in draft.inject }.joinToString(", ") { it.token }
                        }
                    )
                    draft.existing?.let { append("\n当前提示词正文 ${it.definition.prompt.length} 字符") }
                    append("\n新提示词正文 ${draft.prompt.length} 字符，摘要：${excerpt(draft.prompt, 160)}")
                    if (draft.shadowed) {
                        append("\n注意：项目级已有同名子代理且优先于全局，本条保存后仍被遮蔽、不可派发。")
                    }
                    if (draft.name.lowercase() in agentDefinitionRepository.get().disabledNames()) {
                        append("\n注意：该子代理当前被禁用，保存后仍保持禁用，需 set_subagent_enabled 开启。")
                    }
                    append("\n保存后该定义将进入主代理可派发清单（未被遮蔽/禁用时）。")
                }
            }
            "delete_subagent_definition" -> {
                val target = resolveSubagentTarget(args)
                buildString {
                    append("⚠ 删除子代理定义「${target.entry.definition.name}」")
                    append("（作用域 ${target.entry.scope.name.lowercase()}，不可恢复）")
                    append("\n描述：${excerpt(target.entry.definition.description, 160)}")
                    append("\n提示词正文 ${target.entry.definition.prompt.length} 字符")
                    append(
                        "\n绑定模型：${target.entry.definition.providerId ?: "（继承父会话）"} / " +
                            (target.entry.definition.model ?: "（继承父会话）")
                    )
                    target.entry.definition.filePath?.let { append("\n定义文件：$it") }
                    append(subagentFallbackNote(target.entry.definition.name, target.entry.scope))
                }
            }
            else -> "⚠ ${actionLabel(action)}"
        }

    private fun actionLabel(action: String): String = when (action) {
        "save_memory" -> "保存记忆"
        "delete_memory" -> "删除记忆"
        "save_skill_definition" -> "保存技能定义"
        "delete_skill_definition" -> "删除技能定义"
        "save_subagent_definition" -> "保存子代理定义"
        "delete_subagent_definition" -> "删除子代理定义"
        else -> "敏感变更"
    }

    // ------------------------------------------------------------------
    // 记忆实现
    // ------------------------------------------------------------------

    private data class MemoryDraft(
        val name: String,
        val description: String,
        val content: String,
        val scope: MemoryScope,
        val projectRoot: String,
        val existing: Memory?,
        val created: Boolean,
        val renamedFrom: String?
    )

    private data class MemoryTarget(
        val memory: Memory,
        val full: Memory?,
        val scope: MemoryScope,
        val projectRoot: String
    )

    private fun listMemoriesImpl(args: Map<String, JsonElement>): ToolResult {
        val repo = memoryRepository.get()
        val root = projectRoot()
        val scopeFilter = parseScopeArg(args, default = null)?.let { scopeName ->
            if (scopeName == "project" && root.isBlank()) {
                throw ArgException("当前未选择工作区，没有项目级记忆；可用 skill_scope=global 查看全局记忆")
            }
            MemoryScope.valueOf(scopeName.uppercase())
        }
        val exactName = args.stringArg("memory_name")?.trim()?.takeIf { it.isNotEmpty() }
        if (exactName != null) return readOneMemory(repo, exactName, scopeFilter, root)

        val query = args.stringArg("query")?.trim()?.takeIf { it.isNotEmpty() }
        if (query != null && query.length > MAX_QUERY_CHARS) {
            throw ArgException("query 过长（<=$MAX_QUERY_CHARS 字符）")
        }
        val offset = args.intArgStrict("offset") ?: 0
        val limit = args.intArgStrict("limit") ?: DEFAULT_LIST_LIMIT
        if (offset < 0) throw ArgException("offset 不能为负数")
        if (limit !in 1..MAX_LIST_LIMIT) throw ArgException("limit 需在 1..$MAX_LIST_LIMIT")

        val global = if (scopeFilter == null || scopeFilter == MemoryScope.GLOBAL) {
            repo.listMemories(MemoryScope.GLOBAL, root)
        } else {
            emptyList()
        }
        val project = if ((scopeFilter == null || scopeFilter == MemoryScope.PROJECT) && root.isNotBlank()) {
            repo.listMemories(MemoryScope.PROJECT, root)
        } else {
            emptyList()
        }
        // 生效口径与 MemoryRepository.listMemories(projectRoot) 一致：
        // 问题文件不进生效清单，同名项目级遮蔽全局。
        val effectiveProjectKeys = project.filter { it.issue == null }
            .mapTo(HashSet()) { MemorySource.sanitizeName(it.name).lowercase() }
        val filtered = (global + project)
            .filter { memory ->
                query == null ||
                    memory.name.contains(query, ignoreCase = true) ||
                    MemorySource.sanitizeName(memory.name).contains(query, ignoreCase = true) ||
                    memory.description.contains(query, ignoreCase = true)
            }
            .sortedWith(
                compareBy<Memory> { it.name.lowercase() }
                    .thenBy { if (it.scope == MemoryScope.PROJECT) 0 else 1 }
            )
        val page = filtered.drop(offset).take(limit)
        return ToolResult.Success(buildJsonObject {
            put("memories", buildJsonArray {
                page.forEach { memory ->
                    val effective = memory.issue == null && !(
                        memory.scope == MemoryScope.GLOBAL &&
                            MemorySource.sanitizeName(memory.name).lowercase() in effectiveProjectKeys
                        )
                    add(buildJsonObject {
                        put("name", memory.name)
                        put("scope", memory.scope.name.lowercase())
                        put("description", singleLine(memory.description, MAX_LIST_DESCRIPTION_CHARS))
                        put("descriptionChars", memory.description.length)
                        put("effective", effective)
                        put("shadowed", memory.issue == null && !effective)
                        memory.issue?.let { put("issue", it.name) }
                        if (memory.duplicateFileNames.isNotEmpty()) {
                            put(
                                "duplicateFileNames",
                                JsonArray(memory.duplicateFileNames.map { JsonPrimitive(it) })
                            )
                        }
                    })
                }
            })
            put("total", filtered.size)
            put("offset", offset)
            put("limit", limit)
            put("returned", page.size)
            put("hasMore", offset + page.size < filtered.size)
            put("hasWorkspace", root.isNotBlank())
            scopeFilter?.let { put("scope", it.name.lowercase()) }
            query?.let { put("query", it) }
            put(
                "note",
                "列表只给摘要不给正文（与 memory 工具 list 一致）；读一条正文传 memory_name" +
                    "（可加 skill_scope 指定作用域，省略按生效口径项目优先）；" +
                    "query 只匹配名称与描述，不搜正文。"
            )
        })
    }

    private fun readOneMemory(
        repo: MemoryRepository,
        name: String,
        scopeFilter: MemoryScope?,
        root: String
    ): ToolResult {
        val globalEntry = if (scopeFilter == null || scopeFilter == MemoryScope.GLOBAL) {
            repo.listMemories(MemoryScope.GLOBAL, root)
                .firstOrNull { MemorySource.matchesName(it.name, name) }
        } else {
            null
        }
        val projectEntry = if ((scopeFilter == null || scopeFilter == MemoryScope.PROJECT) && root.isNotBlank()) {
            repo.listMemories(MemoryScope.PROJECT, root)
                .firstOrNull { MemorySource.matchesName(it.name, name) }
        } else {
            null
        }
        // 生效口径：项目问题文件不算命中、回退全局（同 loadMemory 无 scope 分支）；
        // 两边都是问题文件时仍回报一条占位，让调用方知道要去记忆管理处理。
        val winner = when {
            scopeFilter == MemoryScope.GLOBAL -> globalEntry
            scopeFilter == MemoryScope.PROJECT -> projectEntry
            projectEntry != null && projectEntry.issue == null -> projectEntry
            globalEntry != null && globalEntry.issue == null -> globalEntry
            else -> projectEntry ?: globalEntry
        } ?: throw ArgException(
            "未找到记忆「$name」" + when {
                scopeFilter != null -> "（作用域 ${scopeFilter.name.lowercase()}）"
                root.isBlank() -> "（当前无工作区，只查了全局作用域）"
                else -> ""
            }
        )
        val full = repo.loadMemory(winner.name, root, winner.scope) ?: winner
        return ToolResult.Success(buildJsonObject {
            put("name", full.name)
            put("scope", full.scope.name.lowercase())
            put("description", singleLine(full.description, MAX_LIST_DESCRIPTION_CHARS))
            put("descriptionChars", full.description.length)
            val otherScope = if (full.scope == MemoryScope.GLOBAL) projectEntry else globalEntry
            if (scopeFilter == null && otherScope != null) {
                put("shadowedScope", otherScope.scope.name.lowercase())
                put(
                    "note",
                    "同名记忆在 ${otherScope.scope.name.lowercase()} 作用域也存在" +
                        "（当前返回生效层；读另一层传 skill_scope=${otherScope.scope.name.lowercase()}）"
                )
            }
            full.issue?.let { put("issue", it.name) }
            if (full.duplicateFileNames.isNotEmpty()) {
                put("duplicateFileNames", JsonArray(full.duplicateFileNames.map { JsonPrimitive(it) }))
            }
            if (full.isContentBlocked) {
                put("contentBlocked", true)
                put(
                    "note",
                    "该记忆${memoryIssueLabel(full.issue)}，正文不可读，" +
                        "请提示用户在「设置 → 记忆管理」中处理"
                )
            } else {
                put("content", full.content.take(MAX_MEMORY_CONTENT_RETURN_CHARS))
                put("contentChars", full.content.length)
                if (full.content.length > MAX_MEMORY_CONTENT_RETURN_CHARS) {
                    put("contentTruncated", true)
                    put(
                        "note",
                        "正文已截断到 $MAX_MEMORY_CONTENT_RETURN_CHARS 字符，不要把截断文本" +
                            "整段写回 save_memory 覆盖原文；局部修改请用 memory 工具 edit。"
                    )
                }
                if (full.issue == MemoryIssue.INVALID_FRONTMATTER) {
                    put(
                        "note",
                        "该记忆 frontmatter 已损坏，save_memory 会被拒绝，" +
                            "请提示用户在「设置 → 记忆管理」中修复"
                    )
                }
            }
        })
    }

    private fun parseMemoryDraft(args: Map<String, JsonElement>): MemoryDraft {
        val config = args.configObjectStrict()
        rejectUnknownKeys(config, MEMORY_CONFIG_KEYS, "save_memory")
        val scopeName = parseScopeArg(args, default = "global") ?: "global"
        val scope = MemoryScope.valueOf(scopeName.uppercase())
        val root = projectRoot()
        if (scope == MemoryScope.PROJECT && root.isBlank()) {
            throw ArgException("当前未选择工作区，无法保存项目级记忆；改用 skill_scope=global")
        }
        val identity = args.stringArg("memory_name")?.trim()?.takeIf { it.isNotEmpty() }
        val configName = config?.stringField("name")?.trim()?.takeIf { it.isNotEmpty() }
        val lookupName = identity ?: configName
            ?: throw ArgException("save_memory 需要 memory_name（改现有）或 config.name（新建/改同名）")
        val repo = memoryRepository.get()
        val existingSummary = repo.listMemories(scope, root)
            .firstOrNull { MemorySource.matchesName(it.name, lookupName) }
        if (identity != null && existingSummary == null && configName != null &&
            !MemorySource.matchesName(configName, identity)
        ) {
            throw ArgException(
                "记忆「$identity」不在 ${scope.name.lowercase()} 作用域，无法改名保存；" +
                    "新建请只传 config.name，先 list_memories 确认"
            )
        }
        val targetName = configName ?: existingSummary?.name ?: lookupName
        val existing = existingSummary?.let { summary ->
            repo.loadMemory(summary.name, root, scope)
                ?: throw ArgException("记忆「${summary.name}」回读失败，请 list_memories 核对后重试")
        }
        if (existing != null && existing.issue != null) {
            throw ArgException(
                "记忆「${existing.name}」${memoryIssueLabel(existing.issue)}，已拒绝覆盖；" +
                    "请提示用户在「设置 → 记忆管理」中处理"
            )
        }
        if (existing == null && !MemorySource.isUsableNewName(targetName)) {
            throw ArgException(
                "记忆名称需含字母或数字，且归一化后不超过 ${MemoryParser.MAX_NAME_CHARS} 个字符：$targetName"
            )
        }
        // config 优先，顶层 description/content 参数兜底（父代理若加了参数即可用）。
        val description = config?.stringField("description")
            ?: args.stringArg("description")
            ?: existing?.description
            ?: throw ArgException("save_memory 新建需要 config.description（一句话摘要）")
        if (description.isBlank()) throw ArgException("config.description 不能为空")
        if (description.length > MemoryParser.MAX_DESCRIPTION_CHARS) {
            throw ArgException("config.description 过长（上限 ${MemoryParser.MAX_DESCRIPTION_CHARS} 字符）")
        }
        val content = config?.stringField("content")
            ?: (args["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: existing?.content
            ?: throw ArgException("save_memory 新建需要 config.content（记忆正文）")
        if (content.isBlank()) throw ArgException("config.content 不能为空")
        if (content.length > MemoryParser.MAX_CONTENT_CHARS) {
            throw ArgException("config.content 过长（上限 ${MemoryParser.MAX_CONTENT_CHARS} 字符），请拆分或缩短")
        }
        val renamedFrom = existing?.name?.takeIf { !MemorySource.matchesName(targetName, it) }
        if (renamedFrom != null) {
            val conflict = repo.listMemories(scope, root).any {
                MemorySource.matchesName(it.name, targetName) &&
                    !MemorySource.matchesName(it.name, renamedFrom)
            }
            if (conflict) {
                throw ArgException("记忆「$targetName」在 ${scope.name.lowercase()} 作用域已存在（同名冲突）")
            }
            if (!MemorySource.isUsableNewName(targetName)) {
                throw ArgException(
                    "记忆新名称需含字母或数字，且归一化后不超过 ${MemoryParser.MAX_NAME_CHARS} 个字符：$targetName"
                )
            }
        }
        return MemoryDraft(
            name = targetName,
            description = description,
            content = content,
            scope = scope,
            projectRoot = root,
            existing = existing,
            created = existing == null,
            renamedFrom = renamedFrom
        )
    }

    private fun saveMemoryImpl(args: Map<String, JsonElement>): ToolResult {
        val draft = parseMemoryDraft(args)
        val repo = memoryRepository.get()
        val options = MemorySaveOptions(
            createOnly = draft.created,
            expectedRevision = draft.existing?.revision?.takeIf { it.isNotEmpty() }
        )
        val result = if (draft.renamedFrom != null) {
            repo.renameMemory(
                draft.renamedFrom, draft.name, draft.description, draft.content,
                draft.scope, draft.projectRoot, options = options
            )
        } else {
            repo.saveMemory(
                draft.name, draft.description, draft.content,
                draft.scope, draft.projectRoot, options = options
            )
        }
        when (result) {
            is MemoryWriteResult.Success -> Unit
            is MemoryWriteResult.NotFound ->
                return ToolResult.Error("未找到记忆「${result.name}」，请 list_memories 核对", "MEMORY_NOT_FOUND")
            is MemoryWriteResult.Error -> return ToolResult.Error(result.message, result.code)
        }
        val stored = repo.listMemories(draft.scope, draft.projectRoot)
            .firstOrNull { MemorySource.matchesName(it.name, draft.name) }
            ?: return ToolResult.Error("记忆保存后回读失败：${draft.name}（请 list_memories 核对）")
        val storedFull = repo.loadMemory(stored.name, draft.projectRoot, draft.scope)
        val otherScope = if (draft.scope == MemoryScope.GLOBAL) MemoryScope.PROJECT else MemoryScope.GLOBAL
        val otherExists = draft.projectRoot.isNotBlank() &&
            repo.listMemories(otherScope, draft.projectRoot)
                .any { it.issue == null && MemorySource.matchesName(it.name, stored.name) }
        val shadowed = draft.scope == MemoryScope.GLOBAL && otherExists
        return ToolResult.Success(buildJsonObject {
            put("saved", true)
            put("created", draft.created)
            draft.renamedFrom?.let { put("renamedFrom", it) }
            put("name", stored.name)
            put("scope", draft.scope.name.lowercase())
            put("description", singleLine(stored.description, MAX_LIST_DESCRIPTION_CHARS))
            put("contentChars", storedFull?.content?.length ?: draft.content.length)
            put("shadowed", shadowed)
            when {
                shadowed -> put("note", "项目级已有同名记忆且优先，本条全局记忆当前被遮蔽、不生效")
                draft.scope == MemoryScope.PROJECT && otherExists ->
                    put("note", "已遮蔽全局同名记忆，当前工作区以本条为准")
            }
        })
    }

    private fun resolveMemoryTarget(args: Map<String, JsonElement>): MemoryTarget {
        val config = args.configObjectStrict()
        rejectUnknownKeys(config, setOf("name"), "delete_memory")
        val scopeName = parseScopeArg(args, default = "global") ?: "global"
        val scope = MemoryScope.valueOf(scopeName.uppercase())
        val root = projectRoot()
        if (scope == MemoryScope.PROJECT && root.isBlank()) {
            throw ArgException("当前未选择工作区，无法删除项目级记忆；改用 skill_scope=global")
        }
        val name = args.stringArg("memory_name")?.trim()?.takeIf { it.isNotEmpty() }
            ?: config?.stringField("name")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ArgException("delete_memory 缺少 memory_name")
        val repo = memoryRepository.get()
        val entry = repo.listMemories(scope, root)
            .firstOrNull { MemorySource.matchesName(it.name, name) }
            ?: run {
                val otherScope = if (scope == MemoryScope.GLOBAL) MemoryScope.PROJECT else MemoryScope.GLOBAL
                val elsewhere = root.isNotBlank() && repo.listMemories(otherScope, root)
                    .any { MemorySource.matchesName(it.name, name) }
                throw ArgException(
                    if (elsewhere) {
                        "记忆「$name」不在 ${scope.name.lowercase()} 作用域，" +
                            "在 ${otherScope.name.lowercase()} 作用域；传对 skill_scope 再删"
                    } else {
                        "未找到记忆「$name」（作用域 ${scope.name.lowercase()}），先 list_memories 确认"
                    }
                )
            }
        return MemoryTarget(entry, repo.loadMemory(entry.name, root, scope), scope, root)
    }

    private fun deleteMemoryImpl(args: Map<String, JsonElement>): ToolResult {
        val target = resolveMemoryTarget(args)
        val repo = memoryRepository.get()
        val result = repo.deleteMemory(
            target.memory.name, target.scope, target.projectRoot,
            expectedRevision = target.full?.revision?.takeIf { it.isNotEmpty() }
        )
        when (result) {
            is MemoryWriteResult.Success -> Unit
            is MemoryWriteResult.NotFound ->
                return ToolResult.Error("未找到记忆「${result.name}」，请 list_memories 核对", "MEMORY_NOT_FOUND")
            is MemoryWriteResult.Error -> return ToolResult.Error(result.message, result.code)
        }
        val stillThere = repo.listMemories(target.scope, target.projectRoot)
            .any { MemorySource.matchesName(it.name, target.memory.name) }
        if (stillThere) {
            return ToolResult.Error("记忆删除后回读仍存在：${target.memory.name}（请 list_memories 核对）")
        }
        return ToolResult.Success(buildJsonObject {
            put("deleted", true)
            put("name", target.memory.name)
            put("scope", target.scope.name.lowercase())
            if (target.memory.duplicateFileNames.isNotEmpty()) {
                put("deletedDuplicateCount", target.memory.duplicateFileNames.size)
            }
            val note = memoryFallbackNote(target.memory.name, target.scope, target.projectRoot)
                .removePrefix("\n")
            if (note.isNotEmpty()) put("note", note)
        })
    }

    /** 删除某层后另一层同名记忆的生效变化说明（无变化时空串，前缀换行供详情拼接）。 */
    private fun memoryFallbackNote(name: String, scope: MemoryScope, root: String): String {
        if (root.isBlank()) return ""
        val otherScope = if (scope == MemoryScope.GLOBAL) MemoryScope.PROJECT else MemoryScope.GLOBAL
        val otherExists = memoryRepository.get().listMemories(otherScope, root)
            .any { it.issue == null && MemorySource.matchesName(it.name, name) }
        if (!otherExists) return ""
        return if (scope == MemoryScope.PROJECT) {
            "\n删除后全局同名记忆将恢复生效。"
        } else {
            "\n项目级同名记忆仍在且优先，删除本条不影响当前生效内容。"
        }
    }

    private fun memoryIssueLabel(issue: MemoryIssue?): String = when (issue) {
        MemoryIssue.SYMLINK -> "文件是符号链接"
        MemoryIssue.OVERSIZED -> "文件过大"
        MemoryIssue.INVALID_FRONTMATTER -> "frontmatter 已损坏"
        MemoryIssue.INVALID_ENCODING -> "不是合法 UTF-8"
        MemoryIssue.UNREADABLE, null -> "不可读"
    }

    // ------------------------------------------------------------------
    // 技能定义实现
    // ------------------------------------------------------------------

    private data class SkillDraft(
        val name: String,
        val description: String,
        val requiredTools: List<String>,
        val instructions: String,
        val scope: SkillScope,
        val existing: SkillEntry?,
        val created: Boolean,
        val renamedFrom: String?,
        val shadowed: Boolean,
        val existingShadowed: Boolean
    )

    private data class SkillTarget(val entry: SkillEntry)

    /** 自建技能生效层：全局优先于项目级（插件不覆盖自建）。无自建条目时 null。 */
    private fun skillWinnerScope(entries: List<SkillEntry>): SkillScope? = when {
        entries.any { it.scope == SkillScope.GLOBAL } -> SkillScope.GLOBAL
        entries.any { it.scope == SkillScope.PROJECT } -> SkillScope.PROJECT
        else -> null
    }

    private fun parseSkillDraft(args: Map<String, JsonElement>): SkillDraft {
        val config = args.configObjectStrict()
        rejectUnknownKeys(config, SKILL_CONFIG_KEYS, "save_skill_definition")
        val scope = when (parseScopeArg(args, default = "global")) {
            "project" -> SkillScope.PROJECT
            else -> SkillScope.GLOBAL
        }
        if (scope == SkillScope.PROJECT && projectRoot().isBlank()) {
            throw ArgException("当前未选择工作区，无法保存项目级技能；改用 skill_scope=global")
        }
        val identity = args.stringArg("skill_name")?.trim()?.takeIf { it.isNotEmpty() }
        val configName = config?.stringField("name")?.trim()?.takeIf { it.isNotEmpty() }
        val lookupName = identity ?: configName
            ?: throw ArgException("save_skill_definition 需要 skill_name（改现有）或 config.name（新建/改同名）")
        val repo = skillRepository.get()
        val sameName = repo.listAllSkillsByScope()
            .filter { it.skill.name.equals(lookupName, ignoreCase = true) }
        val existing = sameName.firstOrNull { it.scope == scope }
        if (identity != null && existing == null) {
            when {
                sameName.isNotEmpty() && sameName.all { it.scope == SkillScope.PLUGIN } ->
                    throw ArgException("技能「$identity」由插件提供，不能直接修改；经 set_plugin_enabled 启停对应插件")
                sameName.isNotEmpty() && configName != null &&
                    !configName.equals(identity, ignoreCase = true) ->
                    throw ArgException(
                        "技能「$identity」不在 ${scope.name.lowercase()} 作用域（现有作用域：" +
                            sameName.joinToString(", ") { it.scope.name.lowercase() } +
                            "），无法在此改名保存；传对 skill_scope 或只传 config.name 新建"
                    )
                sameName.isNotEmpty() ->
                    throw ArgException(
                        "技能「$identity」不在 ${scope.name.lowercase()} 作用域（现有作用域：" +
                            sameName.joinToString(", ") { it.scope.name.lowercase() } + "）"
                    )
                configName != null && !configName.equals(identity, ignoreCase = true) ->
                    throw ArgException(
                        "技能「$identity」不存在，无法改名保存；新建请只传 config.name，先 list_skills 确认"
                    )
                else -> Unit
            }
        }
        val targetName = configName ?: existing?.skill?.name ?: lookupName
        if (scope == SkillScope.GLOBAL &&
            (targetName.lowercase() in ContainerInstaller.BUILTIN_SKILLS ||
                existing?.skill?.name?.lowercase()?.let { it in ContainerInstaller.BUILTIN_SKILLS } == true)
        ) {
            throw ArgException(
                "技能「${existing?.skill?.name ?: targetName}」是内置技能，启动时会被 App 版本覆盖释放，" +
                    "不能保存修改；停用用 set_skill_enabled，另建同名项目技能也不会遮蔽全局内置技能"
            )
        }
        if (!isValidDefinitionName(targetName, MAX_SKILL_NAME_CHARS)) {
            throw ArgException(
                "技能名不合法：$targetName（1..$MAX_SKILL_NAME_CHARS 字符，不能含 / \\ : * ? \" < > | 或控制字符）" +
                    if (existing != null) "；现有名称不合法时请用 config.name 改名" else ""
            )
        }
        if (existing == null || !targetName.equals(existing.skill.name, ignoreCase = true)) {
            val conflict = repo.listAllSkillsByScope().any {
                it.scope == scope && it.skill.name.equals(targetName, ignoreCase = true)
            }
            if (conflict) {
                throw ArgException("技能「$targetName」在 ${scope.name.lowercase()} 作用域已存在（同名冲突）")
            }
        }
        val description = config?.stringField("description") ?: existing?.skill?.description ?: ""
        if (description.length > MAX_DEFINITION_DESCRIPTION_CHARS) {
            throw ArgException(
                "config.description 过长（上限 $MAX_DEFINITION_DESCRIPTION_CHARS 字符，超出部分解析时会被截断）"
            )
        }
        val instructions = config?.stringField("instructions") ?: existing?.skill?.instructions
            ?: throw ArgException("save_skill_definition 新建需要 config.instructions（技能指令正文）")
        if (instructions.isBlank()) throw ArgException("config.instructions 不能为空")
        if (config?.containsKey("instructions") == true && instructions.length > MAX_DEFINITION_BODY_CHARS) {
            throw ArgException("config.instructions 过长（上限 $MAX_DEFINITION_BODY_CHARS 字符）")
        }
        val requiredTools = config?.stringListField("requiredTools", "required_tools")
            ?: existing?.skill?.requiredTools
            ?: emptyList()
        // 只校验本次传入的值：存量手写 required_tools 不该拦住无关字段的编辑。
        if (config?.containsKey("requiredTools") == true ||
            config?.containsKey("required_tools") == true
        ) {
            validateToolTokens(requiredTools, "requiredTools")
        }
        val winner = skillWinnerScope(
            repo.listAllSkillsByScope().filter { it.skill.name.equals(targetName, ignoreCase = true) }
        )
        val existingWinner = existing?.let {
            skillWinnerScope(
                repo.listAllSkillsByScope()
                    .filter { entry -> entry.skill.name.equals(it.skill.name, ignoreCase = true) }
            )
        }
        return SkillDraft(
            name = targetName,
            description = description,
            requiredTools = requiredTools,
            instructions = instructions,
            scope = scope,
            existing = existing,
            created = existing == null,
            renamedFrom = existing?.skill?.name?.takeIf { !targetName.equals(it, ignoreCase = true) },
            shadowed = winner != null && winner != scope,
            existingShadowed = existing != null && existingWinner != null && existingWinner != scope
        )
    }

    private fun saveSkillDefinitionImpl(args: Map<String, JsonElement>): ToolResult {
        val draft = parseSkillDraft(args)
        val repo = skillRepository.get()
        val existing = draft.existing
        // 遮蔽层条目（项目级且全局同名）仓储 save 按合并清单定位不到原目录，
        // 会另建一份重复技能；改直写原目录的指令文件（序列化同仓储，
        // 改名也只改 frontmatter 的 name、目录名不变，与仓储语义一致）。
        if (existing != null && draft.existingShadowed) {
            val dir = existing.skill.dirPath
                ?: return ToolResult.Error("技能「${existing.skill.name}」无目录路径，无法保存")
            if (!isUnderRoot(dir, repo.skillsRoot(draft.scope))) {
                return ToolResult.Error("技能目录不在 ${draft.scope.name.lowercase()} 技能根目录内，已拒绝写入：$dir")
            }
            val provider = fileAccess.get()
            val target = SkillRepository.instructionFile(provider, dir)
                ?: "${dir.trimEnd('/')}/SKILL.md"
            provider.writeFile(
                target,
                SkillParser.serialize(draft.name, draft.description, draft.requiredTools, draft.instructions),
                overwrite = true
            )
        } else {
            val error = repo.save(
                SkillForm(draft.name, draft.description, draft.instructions, draft.requiredTools),
                draft.scope,
                originalName = existing?.skill?.name
            )
            if (error != null) return ToolResult.Error(skillSaveErrorText(error, draft))
        }
        repo.refreshDirectoryCache()
        val stored = repo.listAllSkillsByScope().firstOrNull {
            it.scope == draft.scope && it.skill.name.equals(draft.name, ignoreCase = true)
        } ?: return ToolResult.Error("技能保存后回读失败：${draft.name}（请 list_skills 核对）")
        if (stored.skill.instructions != draft.instructions.trim() ||
            stored.skill.description != draft.description
        ) {
            return ToolResult.Error("技能保存后回读内容不一致：${draft.name}（请 list_skills 核对）")
        }
        val sameName = repo.listAllSkillsByScope()
            .filter { it.skill.name.equals(draft.name, ignoreCase = true) }
        val winner = skillWinnerScope(sameName)
        val disabled = repo.disabledNames()
        return ToolResult.Success(buildJsonObject {
            put("saved", true)
            put("created", draft.created)
            draft.renamedFrom?.let { put("renamedFrom", it) }
            put("name", stored.skill.name)
            put("scope", draft.scope.name.lowercase())
            put("description", stored.skill.description)
            put("requiredTools", JsonArray(stored.skill.requiredTools.map { JsonPrimitive(it) }))
            put("instructionsChars", stored.skill.instructions.length)
            stored.skill.dirPath?.let { put("dirPath", it) }
            put("enabled", draft.name.lowercase() !in disabled)
            put("disabledInScope", draft.name.lowercase() in repo.disabledNames(draft.scope))
            put("shadowed", winner != null && winner != draft.scope)
            winner?.let { put("effectiveScope", it.name.lowercase()) }
            when {
                winner != null && winner != draft.scope ->
                    put("note", "全局已有同名技能且优先，本条项目技能当前被遮蔽、不生效")
                draft.scope == SkillScope.GLOBAL &&
                    sameName.any { it.scope == SkillScope.PROJECT } ->
                    put("note", "项目级同名技能已被本条全局技能遮蔽")
                draft.name.lowercase() in disabled ->
                    put("note", "技能当前被禁用，保存后仍保持禁用，需 set_skill_enabled 开启才生效")
            }
        })
    }

    private fun skillSaveErrorText(error: SkillSaveError, draft: SkillDraft): String = when (error) {
        SkillSaveError.INVALID_NAME -> "技能名不合法：${draft.name}"
        SkillSaveError.EMPTY_INSTRUCTIONS -> "技能指令正文不能为空"
        SkillSaveError.NAME_CONFLICT ->
            "技能「${draft.name}」在 ${draft.scope.name.lowercase()} 作用域已存在（同名冲突）"
        SkillSaveError.IO_FAILED -> "技能保存失败（写盘错误），请 list_skills 核对"
    }

    private fun resolveSkillTarget(args: Map<String, JsonElement>): SkillTarget {
        val config = args.configObjectStrict()
        rejectUnknownKeys(config, setOf("name"), "delete_skill_definition")
        val scope = when (parseScopeArg(args, default = "global")) {
            "project" -> SkillScope.PROJECT
            else -> SkillScope.GLOBAL
        }
        if (scope == SkillScope.PROJECT && projectRoot().isBlank()) {
            throw ArgException("当前未选择工作区，无法删除项目级技能；改用 skill_scope=global")
        }
        val name = args.stringArg("skill_name")?.trim()?.takeIf { it.isNotEmpty() }
            ?: config?.stringField("name")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ArgException("delete_skill_definition 缺少 skill_name")
        val sameName = skillRepository.get().listAllSkillsByScope()
            .filter { it.skill.name.equals(name, ignoreCase = true) }
        val entry = sameName.firstOrNull { it.scope == scope }
            ?: throw ArgException(
                when {
                    sameName.isNotEmpty() && sameName.all { it.scope == SkillScope.PLUGIN } ->
                        "技能「$name」由插件提供，不能直接删除；经 set_plugin_enabled 停用或卸载对应插件"
                    sameName.isNotEmpty() ->
                        "技能「$name」不在 ${scope.name.lowercase()} 作用域（现有作用域：" +
                            sameName.joinToString(", ") { it.scope.name.lowercase() } + "），传对 skill_scope 再删"
                    else -> "未找到技能「$name」，先 list_skills 确认"
                }
            )
        if (scope == SkillScope.GLOBAL && entry.skill.name.lowercase() in ContainerInstaller.BUILTIN_SKILLS) {
            throw ArgException(
                "技能「${entry.skill.name}」是内置技能，启动时会被重新释放，不能删除；停用用 set_skill_enabled"
            )
        }
        return SkillTarget(entry)
    }

    private fun deleteSkillDefinitionImpl(args: Map<String, JsonElement>): ToolResult {
        val target = resolveSkillTarget(args)
        val repo = skillRepository.get()
        val entry = target.entry
        val dir = entry.skill.dirPath
            ?: return ToolResult.Error("技能「${entry.skill.name}」无目录路径，无法删除")
        if (!isUnderRoot(dir, repo.skillsRoot(entry.scope))) {
            return ToolResult.Error("技能目录不在 ${entry.scope.name.lowercase()} 技能根目录内，已拒绝删除：$dir")
        }
        val sameName = repo.listAllSkillsByScope()
            .filter { it.skill.name.equals(entry.skill.name, ignoreCase = true) }
        val winner = skillWinnerScope(sameName)
        // 遮蔽层条目仓储 delete 按合并清单定位不到，改按仓储同一安全口径直删：
        // 目录内须含 SKILL.md / CLAUDE.md 才递归删除，避免误删非技能目录。
        val deleted = if (winner != null && winner != entry.scope) {
            SkillRepository.safeDeleteSkillDir(fileAccess.get(), dir)
        } else {
            repo.deleteSkill(entry.skill.name, entry.scope)
        }
        if (!deleted) return ToolResult.Error("技能删除失败：${entry.skill.name}（请 list_skills 核对）")
        repo.refreshDirectoryCache()
        val stillThere = repo.listAllSkillsByScope().any {
            it.scope == entry.scope && it.skill.name.equals(entry.skill.name, ignoreCase = true)
        }
        if (stillThere) {
            return ToolResult.Error("技能删除后回读仍存在：${entry.skill.name}（请 list_skills 核对）")
        }
        val remaining = repo.listAllSkillsByScope()
            .filter { it.skill.name.equals(entry.skill.name, ignoreCase = true) }
        val fallback = skillWinnerScope(remaining)
        return ToolResult.Success(buildJsonObject {
            put("deleted", true)
            put("name", entry.skill.name)
            put("scope", entry.scope.name.lowercase())
            fallback?.let { put("effectiveScope", it.name.lowercase()) }
            val notes = mutableListOf<String>()
            when {
                entry.scope == SkillScope.GLOBAL && fallback == SkillScope.PROJECT ->
                    notes += "项目级同名技能已恢复生效"
                entry.scope == SkillScope.PROJECT && fallback == SkillScope.GLOBAL ->
                    notes += "全局同名技能仍在生效，删除本条不影响当前生效内容"
                remaining.any { it.scope == SkillScope.PLUGIN } ->
                    notes += "插件仍提供同名技能"
            }
            if (entry.skill.name.lowercase() in repo.disabledNames(entry.scope)) {
                notes += "禁用名单中仍保留该名称，同名重建后默认仍被禁用"
            }
            if (notes.isNotEmpty()) put("note", notes.joinToString("；"))
        })
    }

    private fun skillFallbackNote(name: String, scope: SkillScope): String {
        val sameName = skillRepository.get().listAllSkillsByScope()
            .filter { it.skill.name.equals(name, ignoreCase = true) }
        return when {
            scope == SkillScope.GLOBAL && sameName.any { it.scope == SkillScope.PROJECT } ->
                "\n删除后项目级同名技能将恢复生效。"
            scope == SkillScope.PROJECT && sameName.any { it.scope == SkillScope.GLOBAL } ->
                "\n全局同名技能仍在生效，删除本条不影响当前生效内容。"
            sameName.any { it.scope == SkillScope.PLUGIN } ->
                "\n插件仍提供同名技能，删除自建条目后插件条目将生效。"
            else -> ""
        }
    }

    // ------------------------------------------------------------------
    // 子代理定义实现
    // ------------------------------------------------------------------

    private data class SubagentDraft(
        val name: String,
        val description: String,
        val providerId: String?,
        val model: String?,
        val reasoningEffort: String?,
        val mode: AgentMode?,
        val allowedTools: List<String>,
        val disallowedTools: List<String>,
        val inject: Set<InjectPart>,
        val prompt: String,
        val scope: AgentDefinitionScope,
        val existing: AgentDefinitionEntry?,
        val created: Boolean,
        val renamedFrom: String?,
        val shadowed: Boolean,
        val existingShadowed: Boolean,
        val builtinSeeded: Boolean
    )

    private data class SubagentTarget(val entry: AgentDefinitionEntry)

    /** 自建子代理生效层：项目级优先于全局（插件不覆盖自建）。无自建条目时 null。 */
    private fun subagentWinnerScope(entries: List<AgentDefinitionEntry>): AgentDefinitionScope? = when {
        entries.any { it.scope == AgentDefinitionScope.PROJECT } -> AgentDefinitionScope.PROJECT
        entries.any { it.scope == AgentDefinitionScope.GLOBAL } -> AgentDefinitionScope.GLOBAL
        else -> null
    }

    private suspend fun parseSubagentDraft(args: Map<String, JsonElement>): SubagentDraft {
        val config = args.configObjectStrict()
        rejectUnknownKeys(config, SUBAGENT_CONFIG_KEYS, "save_subagent_definition")
        val scope = when (parseScopeArg(args, default = "global")) {
            "project" -> AgentDefinitionScope.PROJECT
            else -> AgentDefinitionScope.GLOBAL
        }
        if (scope == AgentDefinitionScope.PROJECT && projectRoot().isBlank()) {
            throw ArgException("当前未选择工作区，无法保存项目级子代理；改用 skill_scope=global")
        }
        val identity = args.stringArg("subagent_name")?.trim()?.takeIf { it.isNotEmpty() }
        val configName = config?.stringField("name")?.trim()?.takeIf { it.isNotEmpty() }
        val lookupName = identity ?: configName
            ?: throw ArgException(
                "save_subagent_definition 需要 subagent_name（改现有）或 config.name（新建/改同名）"
            )
        val repo = agentDefinitionRepository.get()
        val sameName = repo.listAllByScope()
            .filter { it.definition.name.equals(lookupName, ignoreCase = true) }
        val existing = sameName.firstOrNull { it.scope == scope }
        if (identity != null && existing == null) {
            when {
                sameName.isNotEmpty() && sameName.all { it.scope == AgentDefinitionScope.PLUGIN } ->
                    throw ArgException(
                        "子代理「$identity」由插件提供，不能直接修改；经 set_plugin_enabled 启停对应插件"
                    )
                sameName.isNotEmpty() && configName != null &&
                    !configName.equals(identity, ignoreCase = true) ->
                    throw ArgException(
                        "子代理「$identity」不在 ${scope.name.lowercase()} 作用域（现有作用域：" +
                            sameName.joinToString(", ") { it.scope.name.lowercase() } +
                            "），无法在此改名保存；传对 skill_scope 或只传 config.name 新建"
                    )
                sameName.isNotEmpty() ->
                    throw ArgException(
                        "子代理「$identity」不在 ${scope.name.lowercase()} 作用域（现有作用域：" +
                            sameName.joinToString(", ") { it.scope.name.lowercase() } + "）"
                    )
                configName != null && !configName.equals(identity, ignoreCase = true) ->
                    throw ArgException(
                        "子代理「$identity」不存在，无法改名保存；新建请只传 config.name，先 list_subagents 确认"
                    )
                else -> Unit
            }
        }
        val targetName = configName ?: existing?.definition?.name ?: lookupName
        if (!isValidDefinitionName(targetName, MAX_SUBAGENT_NAME_CHARS)) {
            throw ArgException(
                "子代理名不合法：$targetName（1..$MAX_SUBAGENT_NAME_CHARS 字符，" +
                    "不能含 / \\ : * ? \" < > | 或控制字符）" +
                    if (existing != null) "；现有名称不合法时请用 config.name 改名" else ""
            )
        }
        if (existing == null || !targetName.equals(existing.definition.name, ignoreCase = true)) {
            val conflict = repo.listAllByScope().any {
                it.scope == scope && it.definition.name.equals(targetName, ignoreCase = true)
            }
            if (conflict) {
                throw ArgException("子代理「$targetName」在 ${scope.name.lowercase()} 作用域已存在（同名冲突）")
            }
        }
        val description = config?.stringField("description") ?: existing?.definition?.description ?: ""
        if (description.length > MAX_DEFINITION_DESCRIPTION_CHARS) {
            throw ArgException(
                "config.description 过长（上限 $MAX_DEFINITION_DESCRIPTION_CHARS 字符，超出部分解析时会被截断）"
            )
        }
        val prompt = config?.stringField("prompt") ?: existing?.definition?.prompt
            ?: throw ArgException("save_subagent_definition 新建需要 config.prompt（子代理系统提示词正文）")
        if (prompt.isBlank()) throw ArgException("config.prompt 不能为空")
        if (config?.containsKey("prompt") == true && prompt.length > MAX_DEFINITION_BODY_CHARS) {
            throw ArgException("config.prompt 过长（上限 $MAX_DEFINITION_BODY_CHARS 字符）")
        }
        val providerId = when {
            config?.containsKey("providerId") == true ->
                config!!.stringField("providerId")?.trim()?.takeIf { it.isNotEmpty() }
            config?.containsKey("provider") == true ->
                config!!.stringField("provider")?.trim()?.takeIf { it.isNotEmpty() }
            else -> existing?.definition?.providerId
        }
        if (providerId != null && providerRepository.get().getProviderById(providerId) == null) {
            throw ArgException("提供商不存在：$providerId（先 list_providers 确认；清空写空串继承父会话）")
        }
        val model = if (config?.containsKey("model") == true) {
            config!!.stringField("model")?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            existing?.definition?.model
        }
        if (model != null && model.length > MAX_MODEL_CHARS) {
            throw ArgException("config.model 过长（<=$MAX_MODEL_CHARS 字符）")
        }
        val reasoningEffort = if (config?.containsKey("reasoningEffort") == true) {
            val raw = config!!.stringField("reasoningEffort")?.trim()?.lowercase()
                ?.takeIf { it.isNotEmpty() }
            if (raw != null && ReasoningEffort.entries.none { it.apiValue == raw }) {
                throw ArgException(
                    "config.reasoningEffort 不合法：$raw（可选：" +
                        ReasoningEffort.entries.joinToString("/") { it.apiValue } +
                        "；空串清除、继承父会话）"
                )
            }
            raw
        } else {
            existing?.definition?.reasoningEffort
        }
        val mode = if (config?.containsKey("mode") == true) {
            val raw = config!!.stringField("mode")?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
            if (raw != null && AgentMode.entries.none { it.name == raw }) {
                throw ArgException(
                    "config.mode 不合法：$raw（可选：build/plan/auto；空串清除、继承父会话）"
                )
            }
            raw?.let { AgentMode.valueOf(it) }
        } else {
            existing?.definition?.mode
        }
        val allowedTools = config?.stringListField("allowedTools", "tools")
            ?: existing?.definition?.allowedTools
            ?: emptyList()
        // 只校验本次传入的值：存量手写工具名单不该拦住无关字段的编辑。
        if (config?.containsKey("allowedTools") == true || config?.containsKey("tools") == true) {
            validateToolTokens(allowedTools, "allowedTools")
        }
        val disallowedTools = config?.stringListField("disallowedTools")
            ?: existing?.definition?.disallowedTools
            ?: emptyList()
        if (config?.containsKey("disallowedTools") == true) {
            validateToolTokens(disallowedTools, "disallowedTools")
        }
        val inject = if (config?.containsKey("inject") == true) {
            parseInjectField(config)
        } else {
            existing?.definition?.inject ?: AgentDefinition.DEFAULT_INJECT
        }
        val targetWinner = subagentWinnerScope(
            repo.listAllByScope().filter { it.definition.name.equals(targetName, ignoreCase = true) }
        )
        val existingWinner = existing?.let {
            subagentWinnerScope(
                repo.listAllByScope()
                    .filter { entry -> entry.definition.name.equals(it.definition.name, ignoreCase = true) }
            )
        }
        return SubagentDraft(
            name = targetName,
            description = description,
            providerId = providerId,
            model = model,
            reasoningEffort = reasoningEffort,
            mode = mode,
            allowedTools = allowedTools,
            disallowedTools = disallowedTools,
            inject = inject,
            prompt = prompt,
            scope = scope,
            existing = existing,
            created = existing == null,
            renamedFrom = existing?.definition?.name
                ?.takeIf { !targetName.equals(it, ignoreCase = true) },
            shadowed = targetWinner != null && targetWinner != scope,
            existingShadowed = existing != null && existingWinner != null && existingWinner != scope,
            builtinSeeded = scope == AgentDefinitionScope.GLOBAL &&
                (existing?.definition?.name ?: targetName).lowercase() in BUILTIN_SUBAGENT_NAMES
        )
    }

    private fun parseInjectField(config: JsonObject): Set<InjectPart> {
        val tokens = config.stringListField("inject") ?: return emptySet()
        if (tokens.isEmpty()) return emptySet()
        if (tokens.any { it.equals("none", ignoreCase = true) }) {
            if (tokens.size == 1) return emptySet()
            throw ArgException("config.inject 的 none 不能与其它注入片段混写")
        }
        val parsed = tokens.map { token ->
            InjectPart.fromToken(token) ?: throw ArgException(
                "config.inject 不合法：$token（可选：" +
                    InjectPart.entries.joinToString("/") { it.token } + "/none）"
            )
        }
        return parsed.toSet()
    }

    private suspend fun saveSubagentDefinitionImpl(args: Map<String, JsonElement>): ToolResult {
        val draft = parseSubagentDraft(args)
        val repo = agentDefinitionRepository.get()
        val existing = draft.existing
        val text = AgentDefinitionParser.serialize(
            name = draft.name,
            description = draft.description,
            providerId = draft.providerId,
            model = draft.model,
            reasoningEffort = draft.reasoningEffort,
            mode = draft.mode,
            allowedTools = draft.allowedTools,
            disallowedTools = draft.disallowedTools,
            inject = draft.inject,
            prompt = draft.prompt
        )
        // 遮蔽层条目（全局且项目同名）仓储 save 按合并清单定位不到原文件，
        // 会另写一份重复定义；改直写原文件，改名则写新文件后删旧文件。
        if (existing != null && draft.existingShadowed) {
            val provider = fileAccess.get()
            val root = repo.agentsRoot(draft.scope)
            val oldFile = existing.definition.filePath
                ?: return ToolResult.Error("子代理「${existing.definition.name}」无定义文件路径，无法保存")
            if (!isUnderRoot(oldFile, root)) {
                return ToolResult.Error("子代理定义文件不在 ${draft.scope.name.lowercase()} 定义目录内，已拒绝写入：$oldFile")
            }
            if (draft.renamedFrom == null) {
                provider.writeFile(oldFile, text, overwrite = true)
            } else {
                val newFile = "${root.trimEnd('/')}/${draft.name}.md"
                if (!isUnderRoot(newFile, root)) {
                    return ToolResult.Error("子代理目标文件路径不合法，已拒绝写入：$newFile")
                }
                if (provider.isFile(newFile)) {
                    return ToolResult.Error("目标定义文件已存在：$newFile（同名冲突）")
                }
                provider.writeFile(newFile, text, overwrite = true)
                runCatching { provider.delete(oldFile) }.onFailure {
                    return ToolResult.Error(
                        "子代理已改名写入 $newFile，但旧定义文件删除失败：$oldFile（请 list_subagents 核对）"
                    )
                }
            }
        } else {
            val error = repo.save(
                AgentDefinitionForm(
                    name = draft.name,
                    description = draft.description,
                    providerId = draft.providerId,
                    model = draft.model,
                    reasoningEffort = draft.reasoningEffort,
                    mode = draft.mode,
                    allowedTools = draft.allowedTools,
                    disallowedTools = draft.disallowedTools,
                    inject = draft.inject,
                    prompt = draft.prompt
                ),
                draft.scope,
                originalName = existing?.definition?.name
            )
            if (error != null) return ToolResult.Error(subagentSaveErrorText(error, draft))
        }
        repo.refreshDirectoryCache()
        val stored = repo.listAllByScope().firstOrNull {
            it.scope == draft.scope && it.definition.name.equals(draft.name, ignoreCase = true)
        } ?: return ToolResult.Error("子代理保存后回读失败：${draft.name}（请 list_subagents 核对）")
        val def = stored.definition
        if (def.prompt != draft.prompt.trim() || def.description != draft.description ||
            def.providerId != draft.providerId || def.model != draft.model ||
            def.reasoningEffort != draft.reasoningEffort || def.mode != draft.mode ||
            def.allowedTools != draft.allowedTools ||
            def.disallowedTools != draft.disallowedTools || def.inject != draft.inject
        ) {
            return ToolResult.Error("子代理保存后回读内容不一致：${draft.name}（请 list_subagents 核对）")
        }
        val sameName = repo.listAllByScope()
            .filter { it.definition.name.equals(draft.name, ignoreCase = true) }
        val winner = subagentWinnerScope(sameName)
        val disabled = repo.disabledNames()
        return ToolResult.Success(buildJsonObject {
            put("saved", true)
            put("created", draft.created)
            draft.renamedFrom?.let { put("renamedFrom", it) }
            put("name", def.name)
            put("scope", draft.scope.name.lowercase())
            put("description", def.description)
            put("providerId", def.providerId)
            put("model", def.model)
            put("reasoningEffort", def.reasoningEffort)
            put("mode", def.mode?.name?.lowercase())
            put("allowedTools", JsonArray(def.allowedTools.map { JsonPrimitive(it) }))
            put("disallowedTools", JsonArray(def.disallowedTools.map { JsonPrimitive(it) }))
            put(
                "inject",
                JsonArray(
                    InjectPart.entries.filter { it in def.inject }.map { JsonPrimitive(it.token) }
                )
            )
            put("promptChars", def.prompt.length)
            def.filePath?.let { put("filePath", it) }
            put("enabled", draft.name.lowercase() !in disabled)
            put("disabledInScope", draft.name.lowercase() in repo.disabledNames(draft.scope))
            put("shadowed", winner != null && winner != draft.scope)
            winner?.let { put("effectiveScope", it.name.lowercase()) }
            val notes = mutableListOf<String>()
            when {
                winner != null && winner != draft.scope ->
                    notes += "项目级已有同名子代理且优先，本条全局定义当前被遮蔽、不可派发"
                draft.scope == AgentDefinitionScope.PROJECT &&
                    sameName.any { it.scope == AgentDefinitionScope.GLOBAL } ->
                    notes += "全局同名子代理已被本条项目定义遮蔽"
            }
            if (draft.name.lowercase() in disabled) {
                notes += "子代理当前被禁用，保存后仍保持禁用，需 set_subagent_enabled 开启才可派发"
            }
            if (def.mode == AgentMode.AUTO) {
                notes += "mode=auto 的实际生效模式不超过父会话"
            }
            if (notes.isNotEmpty()) put("note", notes.joinToString("；"))
        })
    }

    private fun subagentSaveErrorText(error: AgentSaveError, draft: SubagentDraft): String = when (error) {
        AgentSaveError.INVALID_NAME -> "子代理名不合法：${draft.name}"
        AgentSaveError.EMPTY_PROMPT -> "子代理提示词正文不能为空"
        AgentSaveError.NAME_CONFLICT ->
            "子代理「${draft.name}」在 ${draft.scope.name.lowercase()} 作用域已存在（同名冲突）"
        AgentSaveError.IO_FAILED -> "子代理保存失败（写盘错误），请 list_subagents 核对"
    }

    private fun resolveSubagentTarget(args: Map<String, JsonElement>): SubagentTarget {
        val config = args.configObjectStrict()
        rejectUnknownKeys(config, setOf("name"), "delete_subagent_definition")
        val scope = when (parseScopeArg(args, default = "global")) {
            "project" -> AgentDefinitionScope.PROJECT
            else -> AgentDefinitionScope.GLOBAL
        }
        if (scope == AgentDefinitionScope.PROJECT && projectRoot().isBlank()) {
            throw ArgException("当前未选择工作区，无法删除项目级子代理；改用 skill_scope=global")
        }
        val name = args.stringArg("subagent_name")?.trim()?.takeIf { it.isNotEmpty() }
            ?: config?.stringField("name")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ArgException("delete_subagent_definition 缺少 subagent_name")
        val sameName = agentDefinitionRepository.get().listAllByScope()
            .filter { it.definition.name.equals(name, ignoreCase = true) }
        val entry = sameName.firstOrNull { it.scope == scope }
            ?: throw ArgException(
                when {
                    sameName.isNotEmpty() && sameName.all { it.scope == AgentDefinitionScope.PLUGIN } ->
                        "子代理「$name」由插件提供，不能直接删除；经 set_plugin_enabled 停用或卸载对应插件"
                    sameName.isNotEmpty() ->
                        "子代理「$name」不在 ${scope.name.lowercase()} 作用域（现有作用域：" +
                            sameName.joinToString(", ") { it.scope.name.lowercase() } + "），传对 skill_scope 再删"
                    else -> "未找到子代理「$name」，先 list_subagents 确认"
                }
            )
        if (scope == AgentDefinitionScope.GLOBAL &&
            entry.definition.name.lowercase() in BUILTIN_SUBAGENT_NAMES
        ) {
            throw ArgException(
                "子代理「${entry.definition.name}」是内置子代理，不能删除；" +
                    "停用用 set_subagent_enabled，修改用 save_subagent_definition"
            )
        }
        return SubagentTarget(entry)
    }

    private fun deleteSubagentDefinitionImpl(args: Map<String, JsonElement>): ToolResult {
        val target = resolveSubagentTarget(args)
        val repo = agentDefinitionRepository.get()
        val entry = target.entry
        val file = entry.definition.filePath
            ?: return ToolResult.Error("子代理「${entry.definition.name}」无定义文件路径，无法删除")
        if (!isUnderRoot(file, repo.agentsRoot(entry.scope))) {
            return ToolResult.Error("子代理定义文件不在 ${entry.scope.name.lowercase()} 定义目录内，已拒绝删除：$file")
        }
        val sameName = repo.listAllByScope()
            .filter { it.definition.name.equals(entry.definition.name, ignoreCase = true) }
        val winner = subagentWinnerScope(sameName)
        // 遮蔽层条目（全局且项目同名）仓储 delete 按合并清单定位不到，改直删原文件。
        val deleted = if (winner != null && winner != entry.scope) {
            val provider = fileAccess.get()
            provider.isFile(file) && runCatching { provider.delete(file); true }.getOrDefault(false)
        } else {
            repo.delete(entry.definition.name, entry.scope)
        }
        if (!deleted) return ToolResult.Error("子代理删除失败：${entry.definition.name}（请 list_subagents 核对）")
        repo.refreshDirectoryCache()
        val stillThere = repo.listAllByScope().any {
            it.scope == entry.scope && it.definition.name.equals(entry.definition.name, ignoreCase = true)
        }
        if (stillThere) {
            return ToolResult.Error("子代理删除后回读仍存在：${entry.definition.name}（请 list_subagents 核对）")
        }
        val remaining = repo.listAllByScope()
            .filter { it.definition.name.equals(entry.definition.name, ignoreCase = true) }
        val fallback = subagentWinnerScope(remaining)
        return ToolResult.Success(buildJsonObject {
            put("deleted", true)
            put("name", entry.definition.name)
            put("scope", entry.scope.name.lowercase())
            fallback?.let { put("effectiveScope", it.name.lowercase()) }
            val notes = mutableListOf<String>()
            when {
                entry.scope == AgentDefinitionScope.PROJECT && fallback == AgentDefinitionScope.GLOBAL ->
                    notes += "全局同名子代理已恢复可派发"
                entry.scope == AgentDefinitionScope.GLOBAL && fallback == AgentDefinitionScope.PROJECT ->
                    notes += "项目级同名子代理仍在生效，删除本条不影响当前派发"
                remaining.any { it.scope == AgentDefinitionScope.PLUGIN } ->
                    notes += "插件仍提供同名子代理"
            }
            if (entry.definition.name.lowercase() in repo.disabledNames(entry.scope)) {
                notes += "禁用名单中仍保留该名称，同名重建后默认仍被禁用"
            }
            if (notes.isNotEmpty()) put("note", notes.joinToString("；"))
        })
    }

    private fun subagentFallbackNote(name: String, scope: AgentDefinitionScope): String {
        val sameName = agentDefinitionRepository.get().listAllByScope()
            .filter { it.definition.name.equals(name, ignoreCase = true) }
        return when {
            scope == AgentDefinitionScope.PROJECT &&
                sameName.any { it.scope == AgentDefinitionScope.GLOBAL } ->
                "\n删除后全局同名子代理将恢复可派发。"
            scope == AgentDefinitionScope.GLOBAL &&
                sameName.any { it.scope == AgentDefinitionScope.PROJECT } ->
                "\n项目级同名子代理仍在生效，删除本条不影响当前派发。"
            sameName.any { it.scope == AgentDefinitionScope.PLUGIN } ->
                "\n插件仍提供同名子代理，删除自建条目后插件条目将生效。"
            else -> ""
        }
    }

    // ------------------------------------------------------------------
    // 共享校验与参数解析
    // ------------------------------------------------------------------

    /** 参数级拒绝：由 [runAction] 转成 ToolResult.Error，不向上抛。 */
    private class ArgException(message: String) : Exception(message)

    private suspend fun runAction(block: suspend () -> ToolResult): ToolResult =
        try {
            withContext(Dispatchers.IO) { block() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ArgException) {
            ToolResult.Error(e.message ?: "参数不合法")
        }

    private fun projectRoot(): String =
        runCatching { workspacePathSource.get().currentPath() }.getOrDefault("")

    /**
     * skill_scope 严格解析（与 AppControlTool.parseScopeArg 同口径）：
     * 省略用 [default]（null 表示不指定、由调用方按双作用域处理），
     * 拼写错误明确报错，不静默按 global 写错作用域。
     */
    private fun parseScopeArg(args: Map<String, JsonElement>, default: String?): String? =
        when (val raw = args.stringArg("skill_scope")?.trim()?.lowercase()) {
            null -> default
            "global" -> "global"
            "project" -> "project"
            "plugin" -> throw ArgException(
                "skill_scope=plugin 不可直接操作：插件提供的技能/子代理请经 set_plugin_enabled 启停对应插件"
            )
            else -> throw ArgException("skill_scope 不合法：$raw（只能 global 或 project）")
        }

    /**
     * 名称校验与仓储 isValidName 同口径（技能上限 64、子代理上限 40）：
     * 名称同时用作目录名/文件名，禁路径分隔符与保留字符，防穿越。
     */
    private fun isValidDefinitionName(name: String, maxChars: Int): Boolean {
        if (name.isBlank() || name.length > maxChars) return false
        if (name == "." || name == "..") return false
        return name.none { it in ILLEGAL_NAME_CHARS || it.isISOControl() }
    }

    /**
     * 容器路径的根目录内校验：路径为容器口径（~/...），不能用宿主
     * canonical 路径判定，故做词法规范化校验——必须严格位于根目录
     * 之下，且相对段不含空段、. 或 ..，不含反斜杠。
     */
    private fun isUnderRoot(path: String, root: String): Boolean {
        val normalizedRoot = root.trimEnd('/')
        val normalizedPath = path.trimEnd('/')
        if (normalizedRoot.isBlank() || normalizedPath == normalizedRoot) return false
        if (normalizedPath.contains('\\')) return false
        if (!normalizedPath.startsWith("$normalizedRoot/")) return false
        val relative = normalizedPath.removePrefix("$normalizedRoot/")
        return relative.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }

    private fun validateToolTokens(tokens: List<String>, field: String) {
        if (tokens.size > MAX_TOOL_TOKENS) {
            throw ArgException("config.$field 条目过多（上限 $MAX_TOOL_TOKENS）")
        }
        val invalid = tokens.firstOrNull {
            it.length > MAX_TOOL_TOKEN_CHARS || !TOOL_TOKEN_REGEX.matches(it)
        }
        if (invalid != null) {
            throw ArgException(
                "config.$field 含不合法工具名：$invalid" +
                    "（只允许字母/数字/_/-/./:/尾随 * 通配，上限 $MAX_TOOL_TOKEN_CHARS 字符）"
            )
        }
    }

    private fun rejectUnknownKeys(config: JsonObject?, allowed: Set<String>, action: String) {
        if (config == null) return
        val unknown = config.keys - allowed
        if (unknown.isNotEmpty()) {
            throw ArgException(
                "$action config 不支持字段：${unknown.joinToString(", ")}" +
                    "（可选：${allowed.joinToString(", ")}）"
            )
        }
    }

    /** 审批摘要：脱敏后单行截断，正文不整段进确认详情。 */
    private fun excerpt(text: String, maxChars: Int): String {
        val redacted = SensitiveToolArguments.redactInlineSecrets(text)
        val line = singleLine(redacted, maxChars)
        return line.ifBlank { "（空）" }
    }

    private fun singleLine(text: String, maxChars: Int): String {
        val collapsed = text.map { if (it.isISOControl()) ' ' else it }
            .joinToString("")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (collapsed.length > maxChars) collapsed.take(maxChars) + "…" else collapsed
    }

    private fun Map<String, JsonElement>.stringArg(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?.takeIf { it.isNotBlank() }

    /** 传了但不是整数时报错，不静默当缺失（分页参数写错不能猜）。 */
    private fun Map<String, JsonElement>.intArgStrict(key: String): Int? {
        val raw = this[key] ?: return null
        return (raw as? JsonPrimitive)?.contentOrNull?.trim()?.toIntOrNull()
            ?: throw ArgException("$key 必须是整数")
    }

    /**
     * config 既接受 JSON 字符串，也接受模型直接传的 JSON 对象；
     * 传了但解析不出对象时明确报错，不当作未传而走默认值。
     */
    private fun Map<String, JsonElement>.configObjectStrict(): JsonObject? =
        when (val raw = this["config"]) {
            null -> null
            is JsonObject -> raw
            is JsonPrimitive -> {
                val text = raw.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: throw ArgException("config 必须是 JSON 对象或 JSON 字符串")
                runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
                    ?: throw ArgException("config 不是合法的 JSON 对象字符串")
            }
            else -> throw ArgException("config 必须是 JSON 对象或 JSON 字符串")
        }

    /** 字符串字段：缺失返回 null，JSON null 返回空串（显式清除），非字符串报错。 */
    private fun JsonObject.stringField(key: String): String? {
        val raw = this[key] ?: return null
        if (raw is JsonNull) return ""
        return (raw as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: throw ArgException("config.$key 必须是字符串")
    }

    /**
     * 字符串数组字段：接受 JSON 数组或逗号分隔字符串（与定义文件
     * frontmatter 的宽松写法一致）；[alias] 为 frontmatter 原名字段。
     * 字段缺失返回 null（沿用现有值），空数组返回空表（显式清空）。
     */
    private fun JsonObject.stringListField(key: String, alias: String? = null): List<String>? {
        val raw = this[key] ?: alias?.let { this[it] } ?: return null
        val items = when (raw) {
            is JsonNull -> emptyList()
            is JsonArray -> raw.map { element ->
                (element as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                    ?: throw ArgException("config.$key 数组元素必须都是字符串")
            }
            is JsonPrimitive -> {
                val text = raw.takeIf { it.isString }?.contentOrNull
                    ?: throw ArgException("config.$key 必须是字符串数组")
                text.split(',')
            }
            else -> throw ArgException("config.$key 必须是字符串数组")
        }
        return items.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    private companion object {
        val WRITE_ACTIONS = setOf(
            "save_memory", "delete_memory",
            "save_skill_definition", "delete_skill_definition",
            "save_subagent_definition", "delete_subagent_definition"
        )

        val MEMORY_CONFIG_KEYS = setOf("name", "description", "content")
        val SKILL_CONFIG_KEYS = setOf(
            "name", "description", "instructions", "requiredTools", "required_tools"
        )
        val SUBAGENT_CONFIG_KEYS = setOf(
            "name", "description", "prompt",
            "providerId", "provider", "model", "reasoningEffort", "mode",
            "allowedTools", "tools", "disallowedTools", "inject"
        )

        /**
         * 内置种子子代理名（小写）：assets/agents 下仅 explore.md，
         * ContainerInstaller.extractAgents 仅在文件不存在时释放。
         * 无现成常量名单，故在此登记；新增内置种子时同步补。
         */
        val BUILTIN_SUBAGENT_NAMES = setOf("explore")

        const val MAX_QUERY_CHARS = 200
        const val DEFAULT_LIST_LIMIT = 50
        const val MAX_LIST_LIMIT = 200
        const val MAX_LIST_DESCRIPTION_CHARS = 200
        const val MAX_MEMORY_CONTENT_RETURN_CHARS = 32_000

        // 与仓储/解析器上限对齐：技能名 64、子代理名 40（各自 isValidName），
        // 描述解析时截断 500（SkillParser / AgentDefinitionParser MAX_DESC_CHARS）。
        const val MAX_SKILL_NAME_CHARS = 64
        const val MAX_SUBAGENT_NAME_CHARS = 40
        const val MAX_DEFINITION_DESCRIPTION_CHARS = 500
        const val MAX_DEFINITION_BODY_CHARS = 100_000
        const val MAX_MODEL_CHARS = 512
        const val MAX_TOOL_TOKENS = 64
        const val MAX_TOOL_TOKEN_CHARS = 128

        const val ILLEGAL_NAME_CHARS = "/\\:*?\"<>|"
        val TOOL_TOKEN_REGEX = Regex("[A-Za-z0-9_:.\\-]+\\*?")
    }
}
