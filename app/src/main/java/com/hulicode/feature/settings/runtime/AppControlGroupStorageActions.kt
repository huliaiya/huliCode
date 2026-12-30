package com.hulicode.feature.settings.runtime

import com.hulicode.core.util.AILogger
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.JankLogger
import com.hulicode.core.util.LogRedactor
import com.hulicode.feature.agent.domain.repository.LlmCallRecordRepository
import com.hulicode.feature.agent.domain.tool.ToolResult
import com.hulicode.feature.groupchat.data.GroupChatRepository
import com.hulicode.feature.groupchat.domain.GroupChat
import com.hulicode.feature.settings.domain.model.CleanupKind
import com.hulicode.feature.settings.domain.model.StorageCategory
import com.hulicode.feature.settings.domain.model.StorageDetailKey
import com.hulicode.feature.settings.domain.model.StorageEntry
import com.hulicode.feature.settings.domain.service.StorageUsageScanner
import java.io.File
import java.io.RandomAccessFile
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * appControl 的群聊实体 / 存储 / Token 统计 / 日志动作，与枢纽文件分开
 * 放本文件（先例 AppControlModelActions）。群聊走 GroupChatRepository
 * （与智能体动作同一仓储）；存储走 domain 的 StorageUsageScanner（设置
 * 存储页同一扫描/清理实现）；Token 走 domain 的 LlmCallRecordRepository
 * 聚合接口；日志走 core 的 FileLogger / AILogger 文件清单与清空接口，
 * 尾部行经 LogRedactor 脱敏（与日志页分享/导出同一口径）。不引用任何
 * presentation 实现。
 *
 * 群本身没有群级默认模型字段：默认模型是全局群聊设置
 * （groupChat.defaultSelection），save_group_chat 不接受模型字段。
 * 存储清理只调用扫描器既有的可清理项，绝不删会话/容器/工作区/用户文件。
 * 四类日志（应用/AI 请求/崩溃/卡顿）AI 都可读尾部：有界（行数/字节/总量封顶）且逐行脱敏。
 */
@Singleton
class AppControlGroupStorageActions @Inject constructor(
    private val groupChatRepository: GroupChatRepository,
    // 扫描器连带 ContainerInstaller 等依赖、Token 仓储连带 Room，
    // 只在对应 action 被访问时才实例化。
    private val storageScanner: dagger.Lazy<StorageUsageScanner>,
    private val llmCallRecords: dagger.Lazy<LlmCallRecordRepository>
) {

    // ── 群聊实体 ────────────────────────────────────────────────────────

    suspend fun listGroupChats(args: Map<String, JsonElement>): ToolResult {
        configError(args, emptySet())?.let { return ToolResult.Error(it) }
        groupChatRepository.ensureLoaded()
        val snapshot = groupChatRepository.snapshot.value
        val entityId = args.stringArg("entity_id")
        val query = args.stringArg("query")?.trim()?.lowercase()
        val selected = when {
            entityId != null -> listOf(
                snapshot.groups.firstOrNull { it.id == entityId }
                    ?: return ToolResult.Error("群聊不存在：$entityId（先 list_group_chats 确认）")
            )
            query != null -> snapshot.groups.filter {
                it.name.lowercase().contains(query) || it.id.lowercase().contains(query)
            }
            else -> snapshot.groups
        }
        val capped = selected.take(MAX_GROUPS_RETURNED)
        return ToolResult.Success(buildJsonObject {
            put("groupCount", snapshot.groups.size)
            put("returned", capped.size)
            if (selected.size > capped.size) put("truncated", true)
            // 群级无默认模型：回显全局群聊默认模型，成员未单独绑模型时跟随它。
            put("groupChatDefaultProviderId", snapshot.settings.defaultProviderId)
            put("groupChatDefaultModel", snapshot.settings.defaultModel)
            put("groups", buildJsonArray {
                capped.forEach { group ->
                    add(groupJson(group, snapshot, fullText = entityId != null))
                }
            })
        })
    }

    suspend fun saveGroupChat(args: Map<String, JsonElement>): ToolResult {
        val config = args.configObject()
            ?: return ToolResult.Error("save_group_chat 缺少合法 config（JSON 字符串或对象）")
        configError(args, GROUP_CONFIG_KEYS + GROUP_MODEL_KEYS)?.let { return ToolResult.Error(it) }
        if (config.keys.any { it in GROUP_MODEL_KEYS }) {
            return ToolResult.Error(
                "群聊没有群级默认模型字段；全局群聊默认模型用 set_setting " +
                    "groupChat.defaultSelection（providerId|model），单个智能体模型用 save_group_agent"
            )
        }
        return try {
            saveGroupChatChecked(args, config)
        } catch (e: IllegalArgumentException) {
            ToolResult.Error(e.message ?: "save_group_chat config 不合法")
        }
    }

    private suspend fun saveGroupChatChecked(
        args: Map<String, JsonElement>,
        config: JsonObject
    ): ToolResult {
        groupChatRepository.ensureLoaded()
        val snapshot = groupChatRepository.snapshot.value
        val entityId = args.stringArg("entity_id")
        val configId = config.strField("id")?.takeIf { it.isNotBlank() }
        if (entityId != null && configId != null && entityId != configId) {
            return ToolResult.Error("entity_id 与 config.id 不一致：$entityId / $configId")
        }
        val id = entityId ?: configId
        val existing = id?.let { gid -> snapshot.groups.firstOrNull { it.id == gid } }
        if (id != null && existing == null) {
            return ToolResult.Error("群聊不存在：$id（新建请省略 entity_id/config.id）")
        }

        val name = config.strField("name")?.trim() ?: existing?.name
            ?: return ToolResult.Error("save_group_chat 新建需要 config.name")
        if (name.isBlank()) return ToolResult.Error("name 不能为空")
        if (name.length > MAX_GROUP_NAME_CHARS) {
            return ToolResult.Error("name 过长（<=$MAX_GROUP_NAME_CHARS 字，仓储上限）")
        }
        val avatar = config.strField("avatar")?.trim() ?: existing?.avatar.orEmpty()
        if (avatar.length > MAX_AVATAR_CHARS) {
            return ToolResult.Error("avatar 过长（<=$MAX_AVATAR_CHARS 字）")
        }
        val announcement = config.strField("announcement") ?: existing?.announcement.orEmpty()
        if (announcement.length > MAX_ANNOUNCEMENT_CHARS) {
            return ToolResult.Error("announcement 过长（<=$MAX_ANNOUNCEMENT_CHARS 字）")
        }
        val rules = config.strField("rules") ?: existing?.rules.orEmpty()
        if (rules.length > MAX_RULES_CHARS) {
            return ToolResult.Error("rules 过长（<=$MAX_RULES_CHARS 字）")
        }
        val colorArgb = config.intField("colorArgb") ?: existing?.colorArgb

        // 成员：memberIds 整表替换，其后 addMemberIds 增、removeMemberIds 删。
        var memberIds = config.stringListField("memberIds") ?: existing?.memberIds.orEmpty()
        config.stringListField("addMemberIds")?.let { add -> memberIds = memberIds + add }
        config.stringListField("removeMemberIds")?.let { remove ->
            memberIds = memberIds.filterNot { it in remove }
        }
        memberIds = memberIds.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (memberIds.isEmpty()) {
            return ToolResult.Error(
                "群聊至少需要一名成员（新建传 config.memberIds，智能体 ID 先 list_group_agents 确认）"
            )
        }
        val agentIds = snapshot.agents.mapTo(HashSet()) { it.id }
        val unknownMembers = memberIds.filterNot { it in agentIds }
        if (unknownMembers.isNotEmpty()) {
            return ToolResult.Error(
                "成员智能体不存在：${unknownMembers.joinToString(", ")}（先 list_group_agents 确认）"
            )
        }

        val explicitCommander = config.strField("commanderId")?.trim()
        val commanderId = when {
            explicitCommander != null -> {
                if (explicitCommander !in memberIds) {
                    return ToolResult.Error("指挥官必须是群成员：$explicitCommander 不在成员列表中")
                }
                explicitCommander
            }
            existing != null && existing.commanderId in memberIds -> existing.commanderId
            else -> memberIds.first()
        }

        val base = existing ?: GroupChat(id = "", name = name)
        val announcementChanged = "announcement" in config &&
            announcement.trim() != base.announcement
        val saved = groupChatRepository.saveGroup(
            base.copy(
                name = name,
                avatar = avatar,
                colorArgb = colorArgb ?: base.colorArgb,
                commanderId = commanderId,
                memberIds = memberIds,
                announcement = announcement,
                // 公告合并按 announcementUpdatedAt 取新：显式改公告必须刷新
                // 时间戳，否则仓储会保留旧公告。
                announcementUpdatedAt = if (announcementChanged) {
                    System.currentTimeMillis()
                } else {
                    base.announcementUpdatedAt
                },
                rules = rules
                // files/avatarImagePath/createdAt 沿用 existing，不经 config 改。
            )
        )
        val after = groupChatRepository.snapshot.value
        val persisted = after.groups.firstOrNull { it.id == saved.id }
            ?: return ToolResult.Error("群聊保存被拒绝（数量可能已达上限 256），请 list_group_chats 核对")
        if (persisted.name != name || persisted.memberIds != memberIds ||
            persisted.commanderId != commanderId
        ) {
            return ToolResult.Error("群聊保存后回读不一致，请 list_group_chats 核对：${persisted.id}")
        }
        return ToolResult.Success(buildJsonObject {
            put("saved", true)
            put("created", existing == null)
            put("group", groupJson(persisted, after, fullText = true))
        })
    }

    suspend fun deleteGroupChat(args: Map<String, JsonElement>): ToolResult {
        configError(args, setOf("id"))?.let { return ToolResult.Error(it) }
        val configId = try {
            args.configObject()?.strField("id")?.takeIf { it.isNotBlank() }
        } catch (e: IllegalArgumentException) {
            return ToolResult.Error(e.message ?: "config.id 不合法")
        }
        val entityId = args.stringArg("entity_id")
        if (entityId != null && configId != null && entityId != configId) {
            return ToolResult.Error("entity_id 与 config.id 不一致：$entityId / $configId")
        }
        val id = entityId ?: configId
            ?: return ToolResult.Error("delete_group_chat 缺少 entity_id（或 config.id）")
        groupChatRepository.ensureLoaded()
        val snapshot = groupChatRepository.snapshot.value
        val existing = snapshot.groups.firstOrNull { it.id == id }
            ?: return ToolResult.Error("群聊不存在：$id")
        val messageCount = snapshot.messages[id]?.size ?: 0
        groupChatRepository.deleteGroup(id)
        if (groupChatRepository.snapshot.value.groups.any { it.id == id }) {
            return ToolResult.Error("群聊删除失败（落盘失败已回滚）：$id")
        }
        return ToolResult.Success(buildJsonObject {
            put("deleted", true)
            put("id", id)
            put("name", existing.name)
            put("deletedMessageCount", messageCount)
            put("deletedFileCount", existing.files.size)
        })
    }

    private fun groupJson(
        group: GroupChat,
        snapshot: com.hulicode.feature.groupchat.domain.GroupChatSnapshot,
        fullText: Boolean
    ): JsonObject {
        val agentsById = snapshot.agents.associateBy { it.id }
        val textCap = if (fullText) Int.MAX_VALUE else LIST_TEXT_CAP
        return buildJsonObject {
            put("id", group.id)
            put("name", group.name)
            put("avatar", group.avatar)
            put("hasAvatarImage", !group.avatarImagePath.isNullOrBlank())
            put("colorArgb", group.colorArgb)
            put("commanderId", group.commanderId)
            put("commanderName", agentsById[group.commanderId]?.name)
            put("memberIds", JsonArray(group.memberIds.map { JsonPrimitive(it) }))
            put("members", buildJsonArray {
                group.memberIds.forEach { memberId ->
                    val agent = agentsById[memberId]
                    add(buildJsonObject {
                        put("id", memberId)
                        put("name", agent?.name)
                        put("enabled", agent?.enabled)
                        put("providerId", agent?.providerId)
                        put("model", agent?.model)
                        put("isCommander", memberId == group.commanderId)
                    })
                }
            })
            put("announcement", group.announcement.take(textCap))
            if (group.announcement.length > textCap) {
                put("announcementTruncated", true)
                put("announcementChars", group.announcement.length)
            }
            put("rules", group.rules.take(textCap))
            if (group.rules.length > textCap) {
                put("rulesTruncated", true)
                put("rulesChars", group.rules.length)
            }
            put("messageCount", snapshot.messages[group.id]?.size ?: 0)
            put("files", buildJsonArray {
                group.files.take(MAX_GROUP_FILES_RETURNED).forEach { file ->
                    add(buildJsonObject {
                        put("id", file.id)
                        put("name", file.name)
                        put("sizeBytes", file.size)
                        put("mimeType", file.mimeType)
                        put("uploadedBy", file.uploadedBy)
                        put("uploadedAt", file.uploadedAt)
                        // path/containerPath 是本机/容器绝对路径，不回显。
                    })
                }
            })
            if (group.files.size > MAX_GROUP_FILES_RETURNED) {
                put("filesTruncated", true)
                put("fileCount", group.files.size)
            }
            put("createdAt", group.createdAt)
            put("updatedAt", group.updatedAt)
        }
    }

    // ── 存储 ────────────────────────────────────────────────────────────

    suspend fun getStorageUsage(args: Map<String, JsonElement>): ToolResult {
        configError(args, emptySet())?.let { return ToolResult.Error(it) }
        val scanner = storageScanner.get()
        val query = args.stringArg("query")?.trim()
        val category = query?.let { raw ->
            StorageCategory.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: return ToolResult.Error(
                    "query 不是存储分类：$raw（可选 " +
                        StorageCategory.entries.joinToString("/") { it.name } + "，省略查全部）"
                )
        }
        // 全量扫描含容器/工作区目录遍历，可能较慢；单分类在该分类
        // 发射后即取消上游，不扫后续分类。
        val entries = if (category == null) {
            scanner.scan().toList()
        } else {
            listOf(scanner.scan().first { it.category == category })
        }
        val space = scanner.deviceSpace()
        return ToolResult.Success(buildJsonObject {
            put("deviceTotalBytes", space.totalBytes)
            put("deviceAvailableBytes", space.availableBytes)
            if (category == null) {
                put("totalBytes", entries.sumOf { it.bytes })
                put("cleanableBytes", buildJsonObject {
                    cleanableSizes(entries).forEach { (kind, bytes) ->
                        put(cleanupKindKey(kind), bytes)
                    }
                })
            }
            put("categories", buildJsonArray {
                entries.forEach { entry -> add(storageEntryJson(entry)) }
            })
            put(
                "note",
                "外部目录工作区不计入；cleanableBytes 为 clear_storage_cache 可清项当前大小"
            )
        })
    }

    private fun storageEntryJson(entry: StorageEntry): JsonObject = buildJsonObject {
        put("category", entry.category.name)
        put("bytes", entry.bytes)
        put("details", buildJsonArray {
            entry.details.take(MAX_STORAGE_DETAILS).forEach { detail ->
                add(buildJsonObject {
                    put("label", detail.label.take(120))
                    put("bytes", detail.bytes)
                    detail.note?.let { put("note", it.take(200)) }
                    detail.key?.let { put("key", it) }
                    if (detail.indent) put("indent", true)
                })
            }
        })
        if (entry.details.size > MAX_STORAGE_DETAILS) {
            put("detailsTruncated", true)
            put("detailCount", entry.details.size)
        }
    }

    /** 与设置存储页相同的可清理项大小口径。 */
    private fun cleanableSizes(entries: List<StorageEntry>): Map<CleanupKind, Long> {
        fun categoryBytes(category: StorageCategory): Long =
            entries.firstOrNull { it.category == category }?.bytes ?: 0L
        fun aiConfigDetail(key: String): Long =
            entries.firstOrNull { it.category == StorageCategory.AiConfig }
                ?.details?.firstOrNull { it.key == key }?.bytes ?: 0L
        return mapOf(
            CleanupKind.Caches to categoryBytes(StorageCategory.Caches),
            CleanupKind.Logs to categoryBytes(StorageCategory.Logs),
            CleanupKind.ToolOutput to aiConfigDetail(StorageDetailKey.TOOL_OUTPUT),
            CleanupKind.VisionSessions to aiConfigDetail(StorageDetailKey.VISION_SESSIONS),
            CleanupKind.UpdatePackages to categoryBytes(StorageCategory.UpdatePackages)
        )
    }

    suspend fun clearStorageCache(args: Map<String, JsonElement>): ToolResult {
        configError(args, setOf("kinds"))?.let { return ToolResult.Error(it) }
        val kinds = try {
            parseCleanupKinds(args)
        } catch (e: IllegalArgumentException) {
            return ToolResult.Error(e.message ?: "kinds 不合法")
        }
        val scanner = storageScanner.get()
        val freed = linkedMapOf<CleanupKind, Long>()
        val failures = mutableListOf<String>()
        kinds.forEach { kind ->
            runCatching { scanner.clean(kind) }
                .onSuccess { freed[kind] = it }
                .onFailure { failures += "${cleanupKindKey(kind)}: ${it.javaClass.simpleName}" }
        }
        if (freed.isEmpty()) {
            return ToolResult.Error("存储清理失败：${failures.joinToString("; ")}")
        }
        return ToolResult.Success(buildJsonObject {
            put("cleared", buildJsonArray {
                freed.forEach { (kind, bytes) ->
                    add(buildJsonObject {
                        put("kind", cleanupKindKey(kind))
                        put("freedBytes", bytes)
                        put("what", cleanupKindDescription(kind))
                    })
                }
            })
            put("totalFreedBytes", freed.values.sum())
            if (failures.isNotEmpty()) {
                put("failures", JsonArray(failures.map { JsonPrimitive(it) }))
            }
            if (CleanupKind.UpdatePackages in freed) {
                put("remainingUpdatePackages", scanner.downloadedUpdatePackages().size)
            }
            if (CleanupKind.Logs in freed) {
                put("remainingAppLogFiles", FileLogger.listLogFiles().size)
                put("remainingAiLogFiles", AILogger.listLogFiles().size)
            }
            put("note", "只清上述可再生项；会话/容器/工作区/用户文件未动")
        })
    }

    /** config.kinds 缺省只清 caches；未知项拒绝，不静默忽略。 */
    private fun parseCleanupKinds(args: Map<String, JsonElement>): List<CleanupKind> {
        val config = args.configObject() ?: return listOf(CleanupKind.Caches)
        val raw = config.stringListField("kinds") ?: return listOf(CleanupKind.Caches)
        if (raw.isEmpty()) throw IllegalArgumentException("config.kinds 不能为空数组")
        return raw.map { item ->
            CLEANUP_KIND_ALIASES[item.trim().lowercase()]
                ?: throw IllegalArgumentException(
                    "config.kinds 不支持项：$item（可选 caches/updatePackages/logs/toolOutput/visionSessions）"
                )
        }.distinct()
    }

    private fun cleanupKindKey(kind: CleanupKind): String = when (kind) {
        CleanupKind.Caches -> "caches"
        CleanupKind.Logs -> "logs"
        CleanupKind.ToolOutput -> "toolOutput"
        CleanupKind.VisionSessions -> "visionSessions"
        CleanupKind.UpdatePackages -> "updatePackages"
    }

    private fun cleanupKindDescription(kind: CleanupKind): String = when (kind) {
        CleanupKind.Caches -> "应用缓存目录内容（保留其中的更新包子目录）与代码缓存，可自动重建"
        CleanupKind.UpdatePackages -> "已下载的更新安装包 APK（cacheDir/update 内），需要时可重新下载"
        CleanupKind.Logs -> "应用日志与 AI 会话日志文件（不含崩溃追踪）"
        CleanupKind.ToolOutput -> "工具输出落盘目录，历史工具输出回看将受影响"
        CleanupKind.VisionSessions -> "识图会话临时目录，可自动重建"
    }

    // ── Token 统计 ──────────────────────────────────────────────────────

    suspend fun getTokenUsage(args: Map<String, JsonElement>): ToolResult {
        configError(args, TOKEN_CONFIG_KEYS)?.let { return ToolResult.Error(it) }
        val config = args.configObject()
        val periodRaw = try {
            config?.strField("period") ?: args.stringArg("query")
        } catch (e: IllegalArgumentException) {
            return ToolResult.Error(e.message ?: "period 不合法")
        }
        val period = parseTokenPeriod(periodRaw)
            ?: return ToolResult.Error(
                "period 不支持：$periodRaw（可选 today/last7days/last30days/all，缺省 last7days）"
            )
        val providerId: String?
        val model: String?
        val kind: String?
        val status: String?
        val limit: Int
        val includeTrend: Boolean
        try {
            providerId = config?.strField("providerId")?.trim()?.takeIf { it.isNotBlank() }
            model = config?.strField("model")?.trim()?.takeIf { it.isNotBlank() }
            kind = config?.strField("kind")?.trim()?.takeIf { it.isNotBlank() }
            status = config?.strField("status")?.trim()?.takeIf { it.isNotBlank() }
            limit = config?.intField("limit") ?: DEFAULT_RECENT_CALLS
            includeTrend = config?.boolField("includeTrend") ?: true
        } catch (e: IllegalArgumentException) {
            return ToolResult.Error(e.message ?: "get_token_usage config 不合法")
        }
        if (limit !in 0..MAX_RECENT_CALLS) {
            return ToolResult.Error("config.limit 需在 0..$MAX_RECENT_CALLS：$limit")
        }
        listOf(providerId, model, kind, status).forEach { value ->
            if (value != null && value.length > 256) {
                return ToolResult.Error("get_token_usage 过滤字段过长（<=256）")
            }
        }

        val now = System.currentTimeMillis()
        val start = tokenPeriodStart(period, now)
        val tzOffset = java.util.TimeZone.getDefault().getOffset(now).toLong()
        val repo = llmCallRecords.get()
        val summary = repo.getSummary(start, providerId, model).first()
        val byModel = repo.getModelStats(start, providerId, model).first()
        val byProvider = repo.getProviderStats(start, providerId, model).first()
        val trend = if (!includeTrend) {
            emptyList()
        } else if (period == TokenPeriod.TODAY) {
            repo.getHourStats(start, tzOffset, providerId, model).first()
        } else {
            repo.getDayStats(start, tzOffset, providerId, model).first()
        }
        val callsTotal = repo.getCallsCount(start, providerId, model, kind, status).first()
        val recent = if (limit == 0) {
            emptyList()
        } else {
            repo.getRecentCalls(start, limit, 0, providerId, model, kind, status).first()
        }

        return ToolResult.Success(buildJsonObject {
            put("period", period.key)
            put("startMillis", start)
            providerId?.let { put("providerId", it) }
            model?.let { put("model", it) }
            put("summary", buildJsonObject {
                put("calls", summary.calls)
                put("inputTokens", summary.inputTokens)
                put("outputTokens", summary.outputTokens)
                put("cachedInputTokens", summary.cachedInputTokens)
                put("cacheCreationTokens", summary.cacheCreationTokens)
                put("totalTokens", summary.inputTokens + summary.outputTokens)
                put("errors", summary.errors)
                put("retryCount", summary.retryCount)
                summary.avgTtfbMillis?.let { put("avgTtfbMillis", it) }
                summary.avgDurationMillis?.let { put("avgDurationMillis", it) }
                summary.outputTokensPerSecond?.let { put("outputTokensPerSecond", it) }
            })
            put("byModel", buildJsonArray {
                byModel.take(MAX_TOKEN_GROUPS).forEach { stats ->
                    add(buildJsonObject {
                        put("model", stats.model)
                        put("calls", stats.calls)
                        put("inputTokens", stats.inputTokens)
                        put("outputTokens", stats.outputTokens)
                        put("cachedInputTokens", stats.cachedInputTokens)
                        put("cacheCreationTokens", stats.cacheCreationTokens)
                        put("errors", stats.errors)
                        put("retryCount", stats.retryCount)
                        stats.avgTtfbMillis?.let { put("avgTtfbMillis", it) }
                        stats.avgDurationMillis?.let { put("avgDurationMillis", it) }
                    })
                }
            })
            if (byModel.size > MAX_TOKEN_GROUPS) put("byModelTruncated", true)
            put("byProvider", buildJsonArray {
                byProvider.take(MAX_TOKEN_GROUPS).forEach { stats ->
                    add(buildJsonObject {
                        put("providerId", stats.providerId)
                        put("providerName", stats.providerName)
                        put("calls", stats.calls)
                        put("inputTokens", stats.inputTokens)
                        put("outputTokens", stats.outputTokens)
                        put("cachedInputTokens", stats.cachedInputTokens)
                        put("errors", stats.errors)
                        put("retryCount", stats.retryCount)
                    })
                }
            })
            if (byProvider.size > MAX_TOKEN_GROUPS) put("byProviderTruncated", true)
            if (includeTrend) {
                put("trendGranularity", if (period == TokenPeriod.TODAY) "hour" else "day")
                put("trend", buildJsonArray {
                    trend.takeLast(MAX_TREND_BUCKETS).forEach { stats ->
                        add(buildJsonObject {
                            put(
                                "bucket",
                                if (period == TokenPeriod.TODAY) {
                                    val hour = ((stats.day % 24) + 24) % 24
                                    "%02d:00".format(hour)
                                } else {
                                    java.time.LocalDate.ofEpochDay(stats.day).toString()
                                }
                            )
                            put("calls", stats.calls)
                            put("inputTokens", stats.inputTokens)
                            put("outputTokens", stats.outputTokens)
                            put("cachedInputTokens", stats.cachedInputTokens)
                            put("errors", stats.errors)
                            put("cancelled", stats.cancelled)
                            put("retryCount", stats.retryCount)
                        })
                    }
                })
                if (trend.size > MAX_TREND_BUCKETS) put("trendTruncated", true)
            }
            put("callsTotal", callsTotal)
            put("recentCalls", buildJsonArray {
                recent.forEach { call ->
                    add(buildJsonObject {
                        put("id", call.id)
                        put("sessionId", call.sessionId)
                        put("providerId", call.providerId)
                        put("providerName", call.providerName)
                        put("model", call.model)
                        put("kind", call.kind)
                        put("status", call.status)
                        put("inputTokens", call.inputTokens)
                        put("outputTokens", call.outputTokens)
                        put("cachedInputTokens", call.cachedInputTokens)
                        put("cacheCreationTokens", call.cacheCreationTokens)
                        call.ttfbMillis?.let { put("ttfbMillis", it) }
                        call.durationMillis?.let { put("durationMillis", it) }
                        put("retryCount", call.retryCount)
                        put("tokensEstimated", call.tokensEstimated)
                        call.stopReason?.let { put("stopReason", it.take(120)) }
                        call.errorMessage?.let {
                            put("errorMessage", LogRedactor.redact(it).take(200))
                        }
                        put("createdAt", call.createdAt)
                    })
                }
            })
            put("note", "无按会话聚合接口；recentCalls 带 sessionId 可自行归组")
        })
    }

    private enum class TokenPeriod(val key: String) {
        TODAY("today"), LAST_7_DAYS("last7days"), LAST_30_DAYS("last30days"), ALL("all")
    }

    private fun parseTokenPeriod(raw: String?): TokenPeriod? = when (
        raw?.trim()?.lowercase()?.replace("_", "")?.replace("-", "")
    ) {
        null, "" -> TokenPeriod.LAST_7_DAYS
        "today" -> TokenPeriod.TODAY
        "last7days", "7d", "week" -> TokenPeriod.LAST_7_DAYS
        "last30days", "30d", "month" -> TokenPeriod.LAST_30_DAYS
        "all" -> TokenPeriod.ALL
        else -> null
    }

    /** 与 Token 统计页周期口径一致（本地时区零点 / 滚动天数 / 全部）。 */
    private fun tokenPeriodStart(period: TokenPeriod, now: Long): Long = when (period) {
        TokenPeriod.TODAY -> java.util.Calendar.getInstance().apply {
            timeInMillis = now
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        TokenPeriod.LAST_7_DAYS -> now - 7 * 86_400_000L
        TokenPeriod.LAST_30_DAYS -> now - 30 * 86_400_000L
        TokenPeriod.ALL -> 0L
    }

    // ── 日志 ────────────────────────────────────────────────────────────

    suspend fun listLogs(args: Map<String, JsonElement>): ToolResult {
        configError(args, LOG_CONFIG_KEYS)?.let { return ToolResult.Error(it) }
        val config = args.configObject()
        val source: String
        val lines: Int
        val fileName: String?
        try {
            source = config?.strField("source")?.trim()?.lowercase() ?: "all"
            lines = config?.intField("lines") ?: 0
            fileName = config?.strField("file")?.trim()?.takeIf { it.isNotBlank() }
        } catch (e: IllegalArgumentException) {
            return ToolResult.Error(e.message ?: "list_logs config 不合法")
        }
        if (source !in LOG_SOURCES) {
            return ToolResult.Error("config.source 不支持：$source（可选 all/app/ai/crash/jank）")
        }
        if (lines !in 0..MAX_LOG_LINES) {
            return ToolResult.Error("config.lines 需在 0..$MAX_LOG_LINES：$lines")
        }
        if (fileName != null && (fileName.contains('/') || fileName.contains('\\'))) {
            return ToolResult.Error("config.file 只能是日志文件名，不能含路径")
        }

        val appFiles = if (source == "all" || source == "app") FileLogger.listLogFiles() else emptyList()
        val aiFiles = if (source == "all" || source == "ai") AILogger.listLogFiles() else emptyList()
        val crashFiles = if (source == "all" || source == "crash") {
            FileLogger.listCrashTraceFiles()
        } else {
            emptyList()
        }
        val jankFiles = if (source == "all" || source == "jank") JankLogger.listLogFiles() else emptyList()

        // 尾部目标：指定文件须在对应清单内（防路径穿越）；未指定按 source 取最新
        // （all 取最新应用日志）。四类日志都可读，尾部有界且逐行脱敏。
        val tailFile: File? = when {
            lines == 0 -> null
            fileName != null -> (appFiles + aiFiles + crashFiles + jankFiles).firstOrNull { it.name == fileName }
                ?: return ToolResult.Error(
                    "日志文件不在清单中：$fileName（先 list_logs 不带 lines 确认文件名）"
                )
            source == "ai" -> aiFiles.maxByOrNull { it.lastModified() }
            source == "crash" -> crashFiles.firstOrNull()
            source == "jank" -> jankFiles.lastOrNull()
            else -> appFiles.lastOrNull()
        }
        val keyword = args.stringArg("query")?.trim()?.lowercase()
        val tailLines = tailFile?.let { file ->
            withContext(Dispatchers.IO) { readTailLines(file, lines, keyword) }
        }

        return ToolResult.Success(buildJsonObject {
            put("files", buildJsonArray {
                fun addFiles(sourceName: String, files: List<File>) {
                    files.takeLast(MAX_LOG_FILES).forEach { file ->
                        add(buildJsonObject {
                            put("source", sourceName)
                            put("name", file.name)
                            put("sizeBytes", file.length())
                            put("lastModified", file.lastModified())
                        })
                    }
                }
                addFiles("app", appFiles)
                addFiles("ai", aiFiles)
                addFiles("crash", crashFiles)
                addFiles("jank", jankFiles)
            })
            put("appLogFileCount", appFiles.size)
            put("aiLogFileCount", aiFiles.size)
            put("crashTraceFileCount", crashFiles.size)
            put("jankLogFileCount", jankFiles.size)
            put("totalBytes", (appFiles + aiFiles + crashFiles + jankFiles).sumOf { it.length() })
            if (tailFile != null && tailLines != null) {
                put("tailFile", tailFile.name)
                keyword?.let { put("tailKeyword", it) }
                put("tailLines", JsonArray(tailLines.map { JsonPrimitive(it) }))
                put("tailLineCount", tailLines.size)
            } else if (lines > 0) {
                put("tailNote", "暂无可读的日志文件")
            }
            put("note", "尾部行已脱敏并截断；四类日志（app/ai/crash/jank）都可读，source 指定类别、file 指定文件、query 过滤关键词")
        })
    }

    /** 有界读文件尾部：最多读最后 512KB，逐行脱敏、单行截断、总量封顶。 */
    private fun readTailLines(file: File, maxLines: Int, keyword: String?): List<String> {
        val text = runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val length = raf.length()
                val start = maxOf(0L, length - MAX_LOG_TAIL_BYTES)
                raf.seek(start)
                val buffer = ByteArray((length - start).toInt())
                raf.readFully(buffer)
                // 截断读到的第一行大概率是半行，丢弃。
                val raw = buffer.toString(Charsets.UTF_8)
                if (start > 0) raw.substringAfter('\n', "") else raw
            }
        }.getOrDefault("")
        val matched = text.lineSequence()
            .filter { it.isNotBlank() }
            .filter { keyword == null || it.lowercase().contains(keyword) }
            .toList()
            .takeLast(maxLines)
        val result = mutableListOf<String>()
        var totalChars = 0
        for (line in matched) {
            val redacted = LogRedactor.redact(line).take(MAX_LOG_LINE_CHARS)
            if (totalChars + redacted.length > MAX_LOG_TOTAL_CHARS) break
            result += redacted
            totalChars += redacted.length
        }
        return result
    }

    suspend fun clearLogs(args: Map<String, JsonElement>): ToolResult {
        configError(args, setOf("source"))?.let { return ToolResult.Error(it) }
        val source = try {
            args.configObject()?.strField("source")?.trim()?.lowercase() ?: "all"
        } catch (e: IllegalArgumentException) {
            return ToolResult.Error(e.message ?: "clear_logs config 不合法")
        }
        if (source !in LOG_SOURCES) {
            return ToolResult.Error("config.source 不支持：$source（可选 all/app/ai/crash/jank）")
        }
        // 清空接口内部排队并等完成（当天日志句柄先关），在 IO 线程调用。
        val freed = withContext(Dispatchers.IO) {
            buildMap {
                if (source == "all" || source == "app") put("app", FileLogger.clearLogs())
                if (source == "all" || source == "ai") put("ai", AILogger.clearLogs())
                if (source == "all" || source == "crash") put("crash", FileLogger.clearCrashTraces())
                if (source == "all" || source == "jank") put("jank", JankLogger.clearLogs())
            }
        }
        return ToolResult.Success(buildJsonObject {
            put("cleared", buildJsonObject {
                freed.forEach { (key, bytes) -> put(key, bytes) }
            })
            put("totalFreedBytes", freed.values.sum())
            put("remainingAppLogFiles", FileLogger.listLogFiles().size)
            put("remainingAiLogFiles", AILogger.listLogFiles().size)
            put("remainingCrashTraceFiles", FileLogger.listCrashTraceFiles().size)
            put("remainingJankLogFiles", JankLogger.listLogFiles().size)
            put("note", "当前日志文件删后后续写入会新建；不影响会话与设置")
        })
    }

    // ── 强确认详情 ──────────────────────────────────────────────────────

    /**
     * 写操作的强确认详情（非空）；只读与未知 action 返回 null。
     * 参数不合法时也返回非空警示（执行将被拒绝），绝不降级为普通确认。
     */
    suspend fun sensitiveDetail(action: String, args: Map<String, JsonElement>): String? =
        when (action.trim().lowercase()) {
            "save_group_chat" -> saveGroupChatDetail(args)
            "delete_group_chat" -> deleteGroupChatDetail(args)
            "clear_storage_cache" -> clearStorageCacheDetail(args)
            "clear_logs" -> clearLogsDetail(args)
            else -> null
        }

    private suspend fun saveGroupChatDetail(args: Map<String, JsonElement>): String {
        val config = args.configObject()
            ?: return "⚠ 保存群聊：config 缺失或不是合法 JSON，执行将被拒绝，请核对参数。"
        groupChatRepository.ensureLoaded()
        val snapshot = groupChatRepository.snapshot.value
        val id = args.stringArg("entity_id")
            ?: runCatching { config.strField("id") }.getOrNull()?.takeIf { it.isNotBlank() }
        val existing = id?.let { gid -> snapshot.groups.firstOrNull { it.id == gid } }
        val agentsById = snapshot.agents.associateBy { it.id }
        fun memberLabel(memberId: String): String =
            agentsById[memberId]?.name?.let { "$it（$memberId）" } ?: "$memberId（不存在）"
        val memberIds = runCatching {
            var members = config.stringListField("memberIds") ?: existing?.memberIds.orEmpty()
            config.stringListField("addMemberIds")?.let { members = members + it }
            config.stringListField("removeMemberIds")?.let { remove ->
                members = members.filterNot { it in remove }
            }
            members.distinct()
        }.getOrDefault(existing?.memberIds.orEmpty())
        val commanderId = runCatching { config.strField("commanderId") }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: existing?.commanderId?.takeIf { it in memberIds }
            ?: memberIds.firstOrNull()
        val name = runCatching { config.strField("name") }.getOrNull()
            ?: existing?.name ?: "（未命名）"
        return buildString {
            append("⚠ ${if (existing == null) "新建" else "修改"}群聊 $name")
            append("（${existing?.id ?: id ?: "自动生成 ID"}）\n")
            append("成员（${memberIds.size}）：")
            append(memberIds.joinToString("、") { memberLabel(it) }.ifBlank { "（无，执行将被拒绝）" })
            append("\n指挥官：${commanderId?.let { memberLabel(it) } ?: "（无）"}")
            if (existing != null) {
                val removed = existing.memberIds.filterNot { it in memberIds }
                if (removed.isNotEmpty()) {
                    append("\n将移出成员：${removed.joinToString("、") { memberLabel(it) }}")
                }
                append("\n现有消息 ${snapshot.messages[existing.id]?.size ?: 0} 条、群文件 ${existing.files.size} 个，均保留")
            }
            runCatching { config.strField("announcement") }.getOrNull()?.let {
                append("\n群公告将更新（${it.length} 字）")
            }
            runCatching { config.strField("rules") }.getOrNull()?.let {
                append("\n群规将更新（${it.length} 字）")
            }
            append("\n确认后立即持久化生效。")
        }
    }

    private suspend fun deleteGroupChatDetail(args: Map<String, JsonElement>): String {
        val id = args.stringArg("entity_id")
            ?: runCatching { args.configObject()?.strField("id") }.getOrNull()
                ?.takeIf { it.isNotBlank() }
            ?: return "⚠ 删除群聊：缺少 entity_id，执行将被拒绝，请核对参数。"
        groupChatRepository.ensureLoaded()
        val snapshot = groupChatRepository.snapshot.value
        val existing = snapshot.groups.firstOrNull { it.id == id }
        return if (existing == null) {
            "⚠ 删除群聊 $id：该群不存在，执行将被拒绝。"
        } else {
            "⚠ 删除群聊 ${existing.name}（$id，成员 ${existing.memberIds.size} 人）\n" +
                "该群全部消息（${snapshot.messages[id]?.size ?: 0} 条）与群文件" +
                "（${existing.files.size} 个）将一并删除，不可恢复；成员智能体本身保留。"
        }
    }

    private suspend fun clearStorageCacheDetail(args: Map<String, JsonElement>): String {
        val kinds = try {
            parseCleanupKinds(args)
        } catch (e: IllegalArgumentException) {
            return "⚠ 清理存储缓存：${e.message}，执行将被拒绝，请核对参数。"
        }
        val lines = kinds.map { kind ->
            val sizeNote = when (kind) {
                CleanupKind.Logs -> {
                    val bytes = FileLogger.listLogFiles().sumOf { it.length() } +
                        AILogger.listLogFiles().sumOf { it.length() }
                    "（当前约 $bytes 字节）"
                }
                CleanupKind.UpdatePackages -> runCatching {
                    val packages = storageScanner.get().downloadedUpdatePackages()
                    "（当前 ${packages.size} 个包、约 ${packages.sumOf { it.length() }} 字节）"
                }.getOrDefault("")
                else -> "（大小见 get_storage_usage 的 cleanableBytes）"
            }
            "- ${cleanupKindKey(kind)}：${cleanupKindDescription(kind)}$sizeNote"
        }
        return "⚠ 清理存储缓存，将删除：\n" + lines.joinToString("\n") +
            "\n只清上述可再生项；会话/容器/工作区/用户文件不动。删除不可恢复。"
    }

    private fun clearLogsDetail(args: Map<String, JsonElement>): String {
        val source = runCatching {
            args.configObject()?.strField("source")?.trim()?.lowercase() ?: "all"
        }.getOrDefault("all")
        if (source !in LOG_SOURCES) {
            return "⚠ 清空日志：config.source 不支持：$source，执行将被拒绝，请核对参数。"
        }
        val parts = buildList {
            if (source == "all" || source == "app") {
                val files = FileLogger.listLogFiles()
                add("应用日志 ${files.size} 个文件、约 ${files.sumOf { it.length() }} 字节")
            }
            if (source == "all" || source == "ai") {
                val files = AILogger.listLogFiles()
                add("AI 会话日志 ${files.size} 个文件、约 ${files.sumOf { it.length() }} 字节")
            }
            if (source == "all" || source == "crash") {
                val files = FileLogger.listCrashTraceFiles()
                add("崩溃追踪 ${files.size} 个文件、约 ${files.sumOf { it.length() }} 字节")
            }
            if (source == "all" || source == "jank") {
                val files = JankLogger.listLogFiles()
                add("卡顿日志 ${files.size} 个文件、约 ${files.sumOf { it.length() }} 字节")
            }
        }
        return "⚠ 清空日志（source=$source）：将删除" + parts.joinToString("、") +
            "，不可恢复；后续写入会新建日志文件，不影响会话与设置。"
    }

    // ── 参数助手 ────────────────────────────────────────────────────────

    private fun Map<String, JsonElement>.stringArg(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    /** config 既接受 JSON 字符串，也接受模型直接传的 JSON 对象。 */
    private fun Map<String, JsonElement>.configObject(): JsonObject? = when (val raw = this["config"]) {
        is JsonObject -> raw
        is JsonPrimitive -> raw.contentOrNull?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
        else -> null
    }

    /**
     * config 校验：传了非空 config 但解析不出对象、或含未知字段时返回
     * 错误文案；未传/空串视为无 config。未知字段一律拒绝，不静默忽略。
     */
    private fun configError(args: Map<String, JsonElement>, allowedKeys: Set<String>): String? {
        val raw = args["config"] ?: return null
        if (raw is JsonPrimitive && raw.contentOrNull.isNullOrBlank()) return null
        val config = args.configObject()
            ?: return "config 不是合法 JSON 对象（传 JSON 字符串或对象）"
        val unknown = config.keys - allowedKeys
        return if (unknown.isEmpty()) {
            null
        } else {
            "config 不支持字段：${unknown.joinToString(", ")}" +
                if (allowedKeys.isEmpty()) "（本 action 不接受 config）"
                else "（可选 ${allowedKeys.joinToString("/")})"
        }
    }

    /** 字符串字段：缺失返回 null，JsonNull 返回空串（清空语义），类型不对抛错。 */
    private fun JsonObject.strField(key: String): String? {
        val raw = this[key] ?: return null
        if (raw is JsonNull) return ""
        return (raw as? JsonPrimitive)?.contentOrNull
            ?: throw IllegalArgumentException("config.$key 必须是字符串")
    }

    private fun JsonObject.boolField(key: String): Boolean? {
        val raw = this[key] ?: return null
        val prim = raw as? JsonPrimitive
            ?: throw IllegalArgumentException("config.$key 必须是布尔值")
        return prim.booleanOrNull ?: prim.contentOrNull?.trim()?.lowercase()?.let {
            when (it) {
                "true", "1", "yes", "on" -> true
                "false", "0", "no", "off" -> false
                else -> null
            }
        } ?: throw IllegalArgumentException("config.$key 必须是布尔值")
    }

    private fun JsonObject.intField(key: String): Int? {
        val raw = this[key] ?: return null
        val prim = raw as? JsonPrimitive
            ?: throw IllegalArgumentException("config.$key 必须是整数")
        // colorArgb 可能以无符号 ARGB 长整型传入，截断回 Int 位模式。
        return prim.intOrNull
            ?: prim.longOrNull?.takeIf { it in Int.MIN_VALUE.toLong()..0xFFFF_FFFFL }?.toInt()
            ?: prim.contentOrNull?.trim()?.toLongOrNull()
                ?.takeIf { it in Int.MIN_VALUE.toLong()..0xFFFF_FFFFL }?.toInt()
            ?: throw IllegalArgumentException("config.$key 必须是整数")
    }

    private fun JsonObject.stringListField(key: String): List<String>? {
        val raw = this[key] ?: return null
        val array = raw as? JsonArray
            ?: throw IllegalArgumentException("config.$key 必须是字符串数组")
        if (array.size > MAX_LIST_ITEMS) {
            throw IllegalArgumentException("config.$key 过多（<=$MAX_LIST_ITEMS 项）")
        }
        return array.map { element ->
            (element as? JsonPrimitive)?.contentOrNull
                ?: throw IllegalArgumentException("config.$key 数组元素必须都是字符串")
        }
    }

    private companion object {
        // 群聊上限与 GroupChatRepository 写入封顶一致，超限先拒绝不静默截断。
        const val MAX_GROUP_NAME_CHARS = 80
        const val MAX_AVATAR_CHARS = 16
        const val MAX_ANNOUNCEMENT_CHARS = 4_000
        const val MAX_RULES_CHARS = 8_000
        const val MAX_GROUPS_RETURNED = 100
        const val MAX_GROUP_FILES_RETURNED = 50
        const val LIST_TEXT_CAP = 1_000
        const val MAX_LIST_ITEMS = 512

        const val MAX_STORAGE_DETAILS = 20

        const val DEFAULT_RECENT_CALLS = 10
        const val MAX_RECENT_CALLS = 50
        const val MAX_TOKEN_GROUPS = 20
        const val MAX_TREND_BUCKETS = 31

        const val MAX_LOG_FILES = 50
        const val MAX_LOG_LINES = 200
        const val MAX_LOG_TAIL_BYTES = 512L * 1024
        const val MAX_LOG_LINE_CHARS = 500
        const val MAX_LOG_TOTAL_CHARS = 30_000

        val GROUP_CONFIG_KEYS = setOf(
            "id", "name", "avatar", "colorArgb", "commanderId",
            "memberIds", "addMemberIds", "removeMemberIds",
            "announcement", "rules"
        )
        val GROUP_MODEL_KEYS = setOf("providerId", "model", "defaultProviderId", "defaultModel")
        val TOKEN_CONFIG_KEYS = setOf(
            "period", "providerId", "model", "kind", "status", "limit", "includeTrend"
        )
        val LOG_CONFIG_KEYS = setOf("source", "lines", "file")
        val LOG_SOURCES = setOf("all", "app", "ai", "crash", "jank")

        val CLEANUP_KIND_ALIASES = mapOf(
            "caches" to CleanupKind.Caches,
            "cache" to CleanupKind.Caches,
            "updatepackages" to CleanupKind.UpdatePackages,
            "update-packages" to CleanupKind.UpdatePackages,
            "updates" to CleanupKind.UpdatePackages,
            "logs" to CleanupKind.Logs,
            "log" to CleanupKind.Logs,
            "tooloutput" to CleanupKind.ToolOutput,
            "tool-output" to CleanupKind.ToolOutput,
            "visionsessions" to CleanupKind.VisionSessions,
            "vision-sessions" to CleanupKind.VisionSessions,
            "vision" to CleanupKind.VisionSessions
        )
    }
}
