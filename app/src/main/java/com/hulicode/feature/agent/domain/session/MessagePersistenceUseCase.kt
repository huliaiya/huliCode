package com.hulicode.feature.agent.domain.session

import com.hulicode.core.util.AppCoroutineExceptionHandler

import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.AgentMessageRecord
import com.hulicode.feature.agent.domain.model.CONTEXT_COMPACTION_MARKER
import com.hulicode.feature.agent.domain.model.CONTEXT_SUMMARY_LEGACY_PREFIX
import com.hulicode.feature.agent.domain.repository.MessageRepository
import com.hulicode.feature.agent.domain.tool.ToolCall
import com.hulicode.feature.agent.domain.model.AgentAttachment
import com.hulicode.feature.agent.domain.model.AgentImage
import com.hulicode.feature.agent.domain.model.MessageRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private val snapshotJson = Json { ignoreUnknownKeys = true }

/** 附件进模型上下文的文本清单（历史回放与运行中插话注入共用同一格式）。 */
internal fun attachmentContextText(content: String, attachments: List<AgentAttachment>): String {
    if (attachments.isEmpty()) return content
    val attachmentText = buildString {
        append("附件：")
        attachments.forEach { att ->
            append('\n')
            append("- ")
            append(att.fileName)
            append("：")
            append(att.containerPath)
        }
    }
    return if (content.isBlank()) attachmentText else "${content.trimEnd()}\n\n$attachmentText"
}

private enum class SnapshotShape { ANTHROPIC, GEMINI_PARTS, INTERACTIONS_STEPS, RESPONSES_REASONING }

private val SNAPSHOT_ANTHROPIC_TYPES = setOf("thinking", "redacted_thinking")
private val SNAPSHOT_INTERACTION_TYPES = setOf("user_input", "model_output", "thought", "function_call", "function_result")
private val SNAPSHOT_GEMINI_PART_KEYS = listOf("text", "thought", "thoughtSignature", "inlineData", "inline_data", "functionCall")

private fun JsonObject.stringAt(key: String): String? {
    val primitive = get(key) as? JsonPrimitive ?: return null
    if (!primitive.isString) return null
    return primitive.content
}

private fun classifySnapshot(root: JsonElement): SnapshotShape? {
    if (root is JsonObject) {
        return if (root.stringAt("type") == "reasoning") SnapshotShape.RESPONSES_REASONING else null
    }
    if (root !is JsonArray || root.isEmpty()) return null
    val objects = root.map { it as? JsonObject ?: return null }
    if (objects.any { it.containsKey("functionCall") }) return SnapshotShape.GEMINI_PARTS
    val types = objects.map { it.stringAt("type") }
    if (types.all { it != null && it in SNAPSHOT_ANTHROPIC_TYPES }) return SnapshotShape.ANTHROPIC
    if (types.any { it != null && it in SNAPSHOT_INTERACTION_TYPES }) return SnapshotShape.INTERACTIONS_STEPS
    if (types.all { it != null }) return SnapshotShape.INTERACTIONS_STEPS
    if (objects.all { obj -> SNAPSHOT_GEMINI_PART_KEYS.any { obj.containsKey(it) } }) return SnapshotShape.GEMINI_PARTS
    return null
}

private fun isValidAnthropicSnapshot(root: JsonArray): Boolean =
    root.isNotEmpty() && root.all { element ->
        val obj = element as? JsonObject ?: return@all false
        obj.stringAt("type") in SNAPSHOT_ANTHROPIC_TYPES
    }

private fun isValidResponsesSnapshot(root: JsonObject): Boolean =
    root.stringAt("type") == "reasoning" && !root.stringAt("encrypted_content").isNullOrBlank()

private fun trimGeminiSnapshot(
    original: String,
    root: JsonArray,
    originalCalls: List<ToolCall>,
    keptCallIndices: Set<Int>
): String {
    val objects = root.map { it as? JsonObject ?: return "" }
    val callPartIndices = mutableListOf<Int>()
    val snapshotIds = mutableListOf<String>()
    val snapshotNames = mutableListOf<String?>()
    for ((index, obj) in objects.withIndex()) {
        if (!obj.containsKey("functionCall")) continue
        val call = obj["functionCall"] as? JsonObject ?: return ""
        val fnId = call.stringAt("id")?.takeIf { it.isNotBlank() }
        val fnName = call.stringAt("name")?.takeIf { it.isNotBlank() }
        val effectiveId = fnId ?: fnName ?: return ""
        callPartIndices.add(index)
        snapshotIds.add(effectiveId)
        snapshotNames.add(fnName)
    }
    if (snapshotIds.size != originalCalls.size) return ""
    for (i in originalCalls.indices) {
        if (snapshotIds[i] != originalCalls[i].id) return ""
        val snapshotName = snapshotNames[i]
        if (snapshotName != null && snapshotName != originalCalls[i].name) return ""
    }
    if (keptCallIndices.any { it !in originalCalls.indices }) return ""
    if (keptCallIndices.size == originalCalls.size) return original
    val keptPartIndices = callPartIndices.filterIndexed { callIndex, _ -> callIndex in keptCallIndices }.toSet()
    val remaining = objects.filterIndexed { partIndex, obj ->
        !obj.containsKey("functionCall") || partIndex in keptPartIndices
    }
    return if (remaining.isEmpty()) "" else JsonArray(remaining).toString()
}

private fun trimInteractionsSnapshot(
    original: String,
    root: JsonArray,
    originalCalls: List<ToolCall>,
    keptCallIndices: Set<Int>
): String {
    val objects = root.map { it as? JsonObject ?: return "" }
    val callStepIndices = mutableListOf<Int>()
    val snapshotIds = mutableListOf<String>()
    val snapshotNames = mutableListOf<String?>()
    for ((index, obj) in objects.withIndex()) {
        if (obj.stringAt("type") != "function_call") continue
        val stepId = obj.stringAt("id")?.takeIf { it.isNotBlank() }
        val stepName = obj.stringAt("name")?.takeIf { it.isNotBlank() }
        val effectiveId = stepId ?: stepName ?: return ""
        callStepIndices.add(index)
        snapshotIds.add(effectiveId)
        snapshotNames.add(stepName)
    }
    if (snapshotIds.size != originalCalls.size) return ""
    for (i in originalCalls.indices) {
        if (snapshotIds[i] != originalCalls[i].id) return ""
        val snapshotName = snapshotNames[i]
        if (snapshotName != null && snapshotName != originalCalls[i].name) return ""
    }
    if (keptCallIndices.any { it !in originalCalls.indices }) return ""
    if (keptCallIndices.size == originalCalls.size) return original
    val keptStepIndices = callStepIndices.filterIndexed { callIndex, _ -> callIndex in keptCallIndices }.toSet()
    val remaining = objects.filterIndexed { stepIndex, obj ->
        obj.stringAt("type") != "function_call" || stepIndex in keptStepIndices
    }
    return if (remaining.isEmpty()) "" else JsonArray(remaining).toString()
}

/**
 * 工具调用裁剪后同步修剪 thinking 快照中指向未配对调用的条目。
 * 支持 Anthropic thinking/redacted_thinking、Gemini parts、Interactions steps、Responses reasoning
 * 四种形状；形状无法识别、校验失败或无法与调用可靠对齐时整体丢弃快照（返回空串），
 * 由调用方保留正文与思考文本。
 */
internal fun syncThinkingBlocksSnapshot(
    snapshot: String,
    originalCalls: List<ToolCall>,
    keptCallIndices: Set<Int>
): String {
    if (snapshot.isBlank()) return ""
    val root = runCatching { snapshotJson.parseToJsonElement(snapshot) }.getOrNull() ?: return ""
    if (keptCallIndices.any { it !in originalCalls.indices }) return ""
    return when (classifySnapshot(root)) {
        SnapshotShape.ANTHROPIC ->
            if (root is JsonArray && isValidAnthropicSnapshot(root)) snapshot else ""
        SnapshotShape.RESPONSES_REASONING ->
            if (root is JsonObject && isValidResponsesSnapshot(root)) snapshot else ""
        SnapshotShape.GEMINI_PARTS ->
            if (root is JsonArray) trimGeminiSnapshot(snapshot, root, originalCalls, keptCallIndices) else ""
        SnapshotShape.INTERACTIONS_STEPS ->
            if (root is JsonArray) trimInteractionsSnapshot(snapshot, root, originalCalls, keptCallIndices) else ""
        null -> ""
    }
}

internal data class HistoryToolPairing(
    val keptAssistantCallIndices: Map<Int, Set<Int>>,
    val matchedToolCallIds: Map<Int, String>
)

/**
 * 按 assistant 轮次把声明调用与后续工具结果按 callId 一一配对（保序、占用不重用）。
 * 运行中占位行不参与配对；空 ID 无法配对；同一轮重复 callId 按出现顺序逐个匹配。
 */
internal fun planHistoryToolPairing(
    records: List<AgentMessageRecord>,
    pendingMarkers: List<String>
): HistoryToolPairing {
    val markers = pendingMarkers.filter { it.isNotEmpty() }
    val kept = mutableMapOf<Int, MutableSet<Int>>()
    val matchedTools = mutableMapOf<Int, String>()
    var currentAssistantIndex = -1
    var currentCalls: List<ToolCall> = emptyList()
    var matchedFlags = mutableListOf<Boolean>()
    records.forEachIndexed { index, record ->
        when (record.role) {
            MessageRole.ASSISTANT -> {
                currentAssistantIndex = index
                currentCalls = record.toolCalls
                matchedFlags = MutableList(currentCalls.size) { false }
                kept[index] = mutableSetOf()
            }
            MessageRole.TOOL -> {
                if (currentAssistantIndex < 0) return@forEachIndexed
                if (markers.any { record.content.startsWith(it) }) return@forEachIndexed
                val callId = record.toolCallId?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
                val callIndex = currentCalls.indices.firstOrNull { i ->
                    !matchedFlags[i] && currentCalls[i].id.isNotBlank() && currentCalls[i].id == callId
                } ?: return@forEachIndexed
                matchedFlags[callIndex] = true
                kept.getValue(currentAssistantIndex).add(callIndex)
                matchedTools[index] = callId
            }
            else -> {}
        }
    }
    return HistoryToolPairing(kept, matchedTools)
}

/**
 * 插话行在落库时序上可能落在 assistant(toolCalls) 与其工具结果之间
 * （工具执行期间插话先落库、结果后落库）。Anthropic 要求 tool_result
 * 紧跟 tool_use、Gemini 要求 functionResponse 紧跟 functionCall 轮，
 * 中间夹 user 行会被判配对错误。此处把夹在中间的用户行挪到本批
 * 工具结果之后，内容与相对顺序（用户行之间、结果之间）不变。
 */
internal fun reorderInterjectionsAfterToolResults(
    messages: List<AgentMessage>
): List<AgentMessage> {
    val result = mutableListOf<AgentMessage>()
    var index = 0
    while (index < messages.size) {
        val message = messages[index]
        result.add(message)
        index++
        if (message !is AgentMessage.AssistantMessage || message.toolCalls.isEmpty()) continue
        val deferredUsers = mutableListOf<AgentMessage>()
        val toolResults = mutableListOf<AgentMessage>()
        var cursor = index
        while (cursor < messages.size) {
            when (val next = messages[cursor]) {
                is AgentMessage.UserMessage -> {
                    if (next.isCompactionMarker) break
                    deferredUsers.add(next)
                    cursor++
                }
                is AgentMessage.ToolResultMessage -> {
                    toolResults.add(next)
                    cursor++
                }
                is AgentMessage.AssistantMessage -> break
            }
        }
        if (deferredUsers.isNotEmpty() && toolResults.isNotEmpty()) {
            result.addAll(toolResults)
            result.addAll(deferredUsers)
            index = cursor
        }
    }
    return result
}

internal fun assembleHistoryMessages(
    records: List<AgentMessageRecord>,
    pendingMarkers: List<String>,
    imagesFor: (AgentMessageRecord) -> List<AgentImage> = { emptyList() }
): List<AgentMessage> {
    val pairing = planHistoryToolPairing(records, pendingMarkers)
    val result = mutableListOf<AgentMessage>()
    records.forEachIndexed { index, e ->
        when (e.role) {
            MessageRole.USER -> {
                val rawContent = if (e.isCompactionMarker) CONTEXT_COMPACTION_MARKER else e.content
                val attachments = if (!e.isCompactionMarker) e.attachments else emptyList()

                val finalContent = attachmentContextText(rawContent, attachments)

                result.add(
                    AgentMessage.UserMessage(
                        id = e.id,
                        content = finalContent,
                        images = imagesFor(e),
                        isCompactionMarker = e.isCompactionMarker
                    )
                )
            }
            MessageRole.ASSISTANT -> {
                val originalCalls = e.toolCalls
                val keptIndices = pairing.keptAssistantCallIndices[index].orEmpty()
                val toolCalls = if (keptIndices.size == originalCalls.size) {
                    originalCalls
                } else {
                    originalCalls.filterIndexed { callIndex, _ -> callIndex in keptIndices }
                }
                val imageAttachments = imagesFor(e)
                if (e.content.isNotBlank() || toolCalls.isNotEmpty() || imageAttachments.isNotEmpty() ||
                    // reasoning-only 轮次（正文为空、只有思考/签名）同样保留：
                    // 此前整条丢弃，下一轮模型看不到自己已想过什么、签名链也断。
                    !e.reasoning.isNullOrBlank() || !e.signature.isNullOrBlank() ||
                    !e.thinkingBlocksJson.isNullOrBlank()
                ) {
                    val previous = result.lastOrNull()
                    if (
                        e.isContextSummary &&
                        !(previous is AgentMessage.UserMessage && previous.isCompactionMarker)
                    ) {
                        result.add(
                            AgentMessage.UserMessage(
                                content = CONTEXT_COMPACTION_MARKER,
                                isCompactionMarker = true
                            )
                        )
                    }
                    result.add(
                        AgentMessage.AssistantMessage(
                            id = e.id,
                            content = e.content.removePrefix(CONTEXT_SUMMARY_LEGACY_PREFIX).trimStart(),
                            toolCalls = toolCalls,
                            reasoning = e.reasoning ?: "",
                            signature = e.signature ?: "",
                            thinkingBlocksJson = syncThinkingBlocksSnapshot(
                                e.thinkingBlocksJson ?: "",
                                originalCalls,
                                keptIndices
                            ),
                            inputTokens = e.inputTokens,
                            images = imageAttachments
                        )
                    )
                }
            }
            MessageRole.TOOL -> {
                val tcId = pairing.matchedToolCallIds[index] ?: return@forEachIndexed
                result.add(
                    AgentMessage.ToolResultMessage(
                        id = tcId,
                        messageId = e.id,
                        toolName = e.toolName ?: "unknown",
                        result = e.content
                    )
                )
            }
        }
    }
    return reorderInterjectionsAfterToolResults(result)
}

@Singleton
class MessagePersistenceUseCase @Inject constructor(
    private val messageRepository: MessageRepository,
    private val observationEvents: ChatObservationEvents
) {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * [buildHistory] 缓存失效版本：按会话计数，显式失效只清本会话，
     * 不再一个会话写消息就让其他会话的缓存全部失效重建。
     * 表级变更通知不带会话 id（备份还原等 DAO 直写只能靠它感知）：
     * 作为全局纪元兜底；但常规落库会先显式失效本会话、表通知随后
     * 到达，若照单全局清，按会话失效形同虚设——故显式失效后短窗口内
     * 到达的表通知视为同一批写入的回声而合并掉。窗口内恰有旁路直写
     * 其他会话的极端竞态下，该会话缓存最迟在下一次失效时刷新。
     */
    private val globalHistoryEpoch = java.util.concurrent.atomic.AtomicLong(0)
    private val sessionHistoryVersions = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile
    private var lastExplicitInvalidationMs = 0L

    /** 按 sessionId 缓存重建后的上下文历史；只保留最近几个会话，其余重建一次即可。 */
    private val historyCache = object : LinkedHashMap<String, HistoryEntry>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, HistoryEntry>?): Boolean =
            size > MAX_CACHED_HISTORIES
    }

    private class HistoryEntry(
        val epoch: Long,
        val sessionVersion: Long,
        val pendingToolMarker: String,
        val messages: List<AgentMessage>
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + AppCoroutineExceptionHandler())

    /**
     * 已分配但可能尚未落库的工具消息 ID（防止同进程内快速重复分配撞号）。
     * 分配全程持 [toolMessageIdMutex]：此前查保留集/查库/登记三步非原子，
     * 多会话同 callId 并发分配会拿到同一行 id、REPLACE 互相覆盖。
     * 保留集有界（淘汰最旧）：已落库行由查库兜底，不必永久保留，
     * 此前只增不减长期多会话缓慢涨内存。
     */
    private val reservedToolMessageIds = LinkedHashSet<String>()
    private val toolMessageIdMutex = Mutex()

    init {
        scope.launch {
            messageRepository.messageTableInvalidations.collect {
                val sinceExplicit = System.currentTimeMillis() - lastExplicitInvalidationMs
                if (sinceExplicit !in 0..TABLE_INVALIDATION_ECHO_WINDOW_MS) {
                    globalHistoryEpoch.incrementAndGet()
                }
            }
        }
    }

    /** 内嵌图片 base64 的 LRU 缓存：key = path:size:lastModified，避免工具循环中
     *  每轮 LLM 调用都重读文件 + base64 编码。带条目与总字节双重上限。 */
    private class CachedImage(val mimeType: String, val base64: String)

    private val imageBase64Cache = object : LinkedHashMap<String, CachedImage>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedImage>?): Boolean =
            size > MAX_IMAGE_CACHE_ENTRIES
    }
    private var imageCacheBytes = 0L

    private fun cachedImageBase64(key: String): CachedImage? = synchronized(imageBase64Cache) { imageBase64Cache[key] }

    private fun cacheImageBase64(key: String, value: CachedImage) {
        synchronized(imageBase64Cache) {
            val old = imageBase64Cache.put(key, value)
            imageCacheBytes += value.base64.length - (old?.base64?.length ?: 0)
            while (imageCacheBytes > MAX_IMAGE_CACHE_BYTES && imageBase64Cache.isNotEmpty()) {
                val it = imageBase64Cache.entries.iterator()
                val eldest = it.next()
                it.remove()
                imageCacheBytes -= eldest.value.base64.length
            }
        }
    }

    // 单调递增时间戳：保证同毫秒内多次落库的顺序稳定（assistant 永远在其 tool 结果之前）。
    @Volatile
    private var lastTimestamp = 0L

    @Synchronized
    fun nextTimestamp(): Long {
        val now = System.currentTimeMillis()
        val ts = if (now > lastTimestamp) now else lastTimestamp + 1
        lastTimestamp = ts
        return ts
    }

    suspend fun persist(
        sessionId: String,
        role: MessageRole,
        content: String,
        id: String = UUID.randomUUID().toString(),
        toolCalls: List<ToolCall> = emptyList(),
        toolCallId: String? = null,
        toolName: String? = null,
        toolArgs: String? = null,
        isError: Boolean = false,
        reasoning: String? = null,
        signature: String? = null,
        thinkingBlocksJson: String? = null,
        attachments: List<AgentAttachment> = emptyList(),
        inputTokens: Int = 0,
        outputTokens: Int = 0,
        cachedInputTokens: Int = 0,
        ttfbMillis: Int? = null,
        generationWindowMillis: Int? = null,
        isCompacted: Boolean = false,
        isContextExcluded: Boolean = false
    ) {
        val workspaceRef = observationEvents.captureWorkspaceRef()
        messageRepository.insert(
            AgentMessageRecord(
                id = id,
                sessionId = sessionId,
                role = role,
                content = sanitizeContent(content),
                timestamp = nextTimestamp(),
                toolCallsJson = if (toolCalls.isNotEmpty()) encodeBoundedToolCalls(toolCalls) else null,
                toolCallId = toolCallId,
                toolName = toolName,
                toolArgs = toolArgs?.let { capBytes(redactToolArgs(toolName, it), MAX_TOOL_ARGS_BYTES) },
                isError = isError,
                reasoning = reasoning?.let { sanitizeContent(it) },
                // 签名与 JSON 快照不允许截断：截断出的签名必然失效，截断出的 JSON 无法回放。
                // 超出上限或无法完整解析时整体降级为 null，保留正文与思考文本。
                signature = signature?.let { fitBytesOrNull(it, MAX_SNAPSHOT_BYTES) },
                thinkingBlocksJson = thinkingBlocksJson?.let { boundedJsonOrNull(it, MAX_SNAPSHOT_BYTES) },
                attachmentsJson = if (attachments.isNotEmpty()) {
                    boundedJsonOrNull(json.encodeToString(attachments), MAX_ATTACHMENTS_BYTES)
                } else {
                    null
                },
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                cachedInputTokens = cachedInputTokens,
                ttfbMillis = ttfbMillis,
                generationWindowMillis = generationWindowMillis,
                isCompacted = isCompacted,
                isContextExcluded = isContextExcluded
            )
        )
        // 写后立即失效历史缓存（不依赖异步失效通知，避免快速续轮读到旧历史）
        invalidateHistory(sessionId)
        if (workspaceRef != null) observationEvents.messagesChanged(sessionId, workspaceRef)
    }

    /**
     * 序列化 toolCalls 并保证结果不超过 [MAX_SNAPSHOT_BYTES] 且仍是合法 JSON：
     * 截断字符串会得到非法 JSON，导致下一轮解码失败、整轮工具交互静默消失。
     * 降级顺序：超长参数替换为占位 → 全部参数置空 → 二分裁剪条数。
     */
    /** toolArgs（argsPreview）落库前再脱敏一遍，防调用方漏脱敏把 secret 写进 DB。 */
    private fun redactToolArgs(toolName: String?, raw: String): String {
        val parsed = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        return if (parsed != null && toolName != null) {
            com.hulicode.feature.agent.domain.permission.SensitiveToolArguments
                .redact(toolName, parsed).toString()
        } else {
            com.hulicode.core.util.LogRedactor.redactInlineSecrets(raw)
        }
    }

    private fun encodeBoundedToolCalls(toolCalls: List<ToolCall>): String {
        // 落库前脱敏：manageCredentials secret 等明文不进聊天 DB，
        // 历史回放给模型的也是掩码（凭据已存入凭据库，靠 id/名称引用）。
        val redactedCalls = toolCalls.map { call ->
            call.copy(
                arguments = com.hulicode.feature.agent.domain.permission
                    .SensitiveToolArguments.redactArguments(call.name, call.arguments)
            )
        }
        return encodeBoundedToolCallsRedacted(redactedCalls)
    }

    private fun encodeBoundedToolCallsRedacted(toolCalls: List<ToolCall>): String {
        val full = json.encodeToString(toolCalls)
        if (full.toByteArray(Charsets.UTF_8).size <= MAX_SNAPSHOT_BYTES) return full
        val slim = toolCalls.map { call ->
            val argsSize = json.encodeToString(call.arguments).toByteArray(Charsets.UTF_8).size
            if (argsSize > 512) ToolCall(call.id, call.name, mapOf("_truncated" to JsonPrimitive(true))) else call
        }
        val slimText = json.encodeToString(slim)
        if (slimText.toByteArray(Charsets.UTF_8).size <= MAX_SNAPSHOT_BYTES) return slimText
        val minimal = toolCalls.map { ToolCall(it.id, it.name, emptyMap()) }
        var keep = minimal.size
        while (keep > 0) {
            val candidate = json.encodeToString(minimal.take(keep))
            if (candidate.toByteArray(Charsets.UTF_8).size <= MAX_SNAPSHOT_BYTES) return candidate
            keep /= 2
        }
        return "[]"
    }

    fun invalidateHistory(sessionId: String) {
        lastExplicitInvalidationMs = System.currentTimeMillis()
        sessionHistoryVersions.merge(sessionId, 1L) { old, inc -> old + inc }
        // 版本表有界：会话数远超缓存数时清掉计数（缓存条目本就只留最近几个，
        // 清计数只会让对应条目版本对不上而重建，不会读到旧历史）。
        if (sessionHistoryVersions.size > MAX_TRACKED_HISTORY_VERSIONS) {
            sessionHistoryVersions.clear()
            globalHistoryEpoch.incrementAndGet()
        }
        synchronized(historyCache) {
            historyCache.remove(sessionId)
        }
    }

    suspend fun rewindConversation(sessionId: String, cutoff: Long) {
        messageRepository.rewindConversation(sessionId, cutoff)
        invalidateHistory(sessionId)
    }

    suspend fun updateContent(messageId: String, newContent: String) {
        messageRepository.updateMessageContent(messageId, sanitizeContent(newContent))
        // 不知道 message 所属 session，递增全局纪元令所有历史缓存失效
        globalHistoryEpoch.incrementAndGet()
    }

    /** 清掉指定消息的 thinking 快照（签名校验失败后的降级恢复），并让历史缓存失效。 */
    suspend fun clearThinkingSnapshots(sessionId: String, ids: List<String>) {
        if (ids.isEmpty()) return
        messageRepository.clearThinkingSnapshots(ids)
        invalidateHistory(sessionId)
    }

    /**
     * 为一次工具调用分配全局唯一的工具消息行 id。
     * 同一会话（乃至其他会话）重复出现相同 callId 时依次追加 _2、_3，避免 REPLACE 覆盖历史行。
     */
    suspend fun allocateToolMessageId(callId: String): String =
        toolMessageIdMutex.withLock {
            val base = "tool_$callId"
            var candidate = base
            var seq = 1
            while (candidate in reservedToolMessageIds ||
                messageRepository.getMessageById(candidate) != null
            ) {
                seq++
                candidate = "${base}_$seq"
            }
            reservedToolMessageIds.add(candidate)
            while (reservedToolMessageIds.size > MAX_RESERVED_TOOL_MESSAGE_IDS) {
                reservedToolMessageIds.remove(reservedToolMessageIds.first())
            }
            candidate
        }

    /** 由工具消息行 id 反查其真实的 toolCallId；供中断收尾等只持有 messageId 的调用方使用。 */
    suspend fun toolCallIdForMessage(messageId: String): String? =
        messageRepository.getMessageById(messageId)?.toolCallId

    companion object {
        /**
         * 单条消息各文本字段的持久化上限（UTF-8 字节数）。远小于 SQLite CursorWindow 单窗口约 2MB
         * 的硬限制，防止超大内容撑爆数据行导致读取消息时崩溃。
         *
         * 按字节而非字符设限：中文等文本单字符最多占 3 字节，字符数上限约束不住真实占用。
         * 也不能只限制单个字段——同一条消息可同时带正文、思考、工具入参等多份大快照，
         * 各字段上限之和（约 720KB）必须整体留在窗口大小之下，否则该行可能因窗口预填充
         * 而无处安放，读取时抛 IllegalStateException「Couldn't read row N, col 0 from CursorWindow」。
         */
        const val MAX_CONTENT_BYTES = 150_000
        const val MAX_SNAPSHOT_BYTES = 100_000
        const val MAX_ATTACHMENTS_BYTES = 20_000
        /** 工具入参上限：与正文同量级，长参数（如大段文件内容）能完整落库、由 UI 限高滚动查看。 */
        const val MAX_TOOL_ARGS_BYTES = 150_000
        const val IMAGE_OMITTED_MARKER = "[图片已省略：内嵌图片数据过大]"
        const val CONTENT_TRUNCATED_MARKER = "…[内容过长，已截断]"
        /** 图片 base64 缓存条目上限。 */
        private const val MAX_IMAGE_CACHE_ENTRIES = 12
        /** 图片 base64 缓存总字节上限（base64 为原始大小的 ~4/3，12MB 约可存 9MB 原始图片，256MB 机型上 48MB 占堆近两成）。 */
        private const val MAX_IMAGE_CACHE_BYTES = 12L * 1024 * 1024
        /** 上下文历史缓存保留的会话数上限：每份是整段会话消息（含图片 base64），不能按会话数无限累积。 */
        private const val MAX_CACHED_HISTORIES = 2
        /** 工具行 id 保留集上限：超出淘汰最旧，已落库行靠查库防撞。 */
        private const val MAX_RESERVED_TOOL_MESSAGE_IDS = 8192
        /** 显式失效后合并表级变更回声的窗口（毫秒）。 */
        private const val TABLE_INVALIDATION_ECHO_WINDOW_MS = 250L
        /** 按会话历史版本表上限。 */
        private const val MAX_TRACKED_HISTORY_VERSIONS = 512

        /** 内嵌 base64 图片 data URL（`data:image/...;base64,...`）。 */
        private val INLINE_BASE64_IMAGE = Regex("""data:image/[a-zA-Z0-9.+-]+;base64,[A-Za-z0-9+/=\r\n]+""")

        internal fun orderHistoryRecords(records: List<AgentMessageRecord>): List<AgentMessageRecord> {
            // 聊天按压缩触发时间展示；模型必须先读摘要，再读保留历史。
            val (compaction, retained) = records.partition { it.isCompactionMarker || it.isContextSummary }
            return compaction + retained
        }

        /** UTF-8 单字符最多占 3 字节，故 [String.length] 的三倍不超上限时无需实际编码即可放行。 */
        private fun definitelyFits(raw: String, maxBytes: Int): Boolean =
            raw.length.toLong() * 3 <= maxBytes

        /**
         * 落库前的内容净化，为所有 provider/模型提供统一兜底防线：
         * 1. 剥离内嵌的 base64 图片 data URL（替换为占位说明），此类内容本不该进数据库文本；
         * 2. 剥离后仍超长的内容按 UTF-8 字节截断到 [MAX_CONTENT_BYTES]，避免任何超大行触发 CursorWindow 崩溃。
         */
        internal fun sanitizeContent(raw: String): String {
            if (definitelyFits(raw, MAX_CONTENT_BYTES) && !raw.contains("data:image/", ignoreCase = true)) {
                return raw
            }
            val stripped = INLINE_BASE64_IMAGE.replace(raw, IMAGE_OMITTED_MARKER)
            val capped = capBytes(stripped, MAX_CONTENT_BYTES)
            return if (capped.length < stripped.length) capped + CONTENT_TRUNCATED_MARKER else capped
        }

        /** 超过 UTF-8 字节上限时整体返回 null（不保存截断后的残缺 JSON / 无效签名）。 */
        internal fun fitBytesOrNull(raw: String, maxBytes: Int): String? {
            if (definitelyFits(raw, maxBytes)) return raw
            return if (raw.toByteArray(Charsets.UTF_8).size <= maxBytes) raw else null
        }

        /** JSON 快照必须完整可解析且不超字节上限，否则整体降级为 null。 */
        internal fun boundedJsonOrNull(raw: String, maxBytes: Int): String? {
            val fitted = fitBytesOrNull(raw, maxBytes) ?: return null
            return if (runCatching { snapshotJson.parseToJsonElement(fitted) }.isSuccess) fitted else null
        }

        /**
         * 非 JSON 文本字段（正文 / 工具入参）按 UTF-8 字节截断到上限，按码点边界进行，
         * 不切出半个代理对。JSON 快照不走这里，避免截出不可解析的残缺快照。
         */
        internal fun capBytes(raw: String, maxBytes: Int): String {
            if (definitelyFits(raw, maxBytes)) return raw
            var used = 0
            var i = 0
            while (i < raw.length) {
                val c = raw[i]
                val isPair = c.isHighSurrogate() && i + 1 < raw.length && raw[i + 1].isLowSurrogate()
                val charBytes = when {
                    isPair -> 4
                    c.code < 0x80 -> 1
                    c.code < 0x800 -> 2
                    else -> 3
                }
                if (used + charBytes > maxBytes) break
                used += charBytes
                i += if (isPair) 2 else 1
            }
            return if (i >= raw.length) raw else raw.substring(0, i)
        }
    }

    /**
     * 从持久化的消息重建合法的上下文历史。
     * 关键：只保留「assistant 的 tool_call」与「tool 结果」能配对成功的部分，
     * 丢弃任何一方缺失的悬挂项，避免回放出现孤儿 tool_use / tool_result 违反 API 约束。
     * 已被上下文压缩标记的消息（isCompacted=true）不参与回放。
     */
    suspend fun buildHistory(sessionId: String, pendingToolMarker: String): List<AgentMessage> {
        // 版本化缓存：agent_messages 表无变更且 marker 相同时直接复用上次重建结果，
        // 避免工具循环中每轮 LLM 调用都全量读库 + 多次遍历 + JSON 解码。
        // 表级变更通知覆盖所有写路径（含 rewind 删除、压缩标记、冷启动清理），不会漏失效。
        val epoch = globalHistoryEpoch.get()
        val sessionVersion = sessionHistoryVersions[sessionId] ?: 0L
        synchronized(historyCache) {
            historyCache[sessionId]?.let { cached ->
                if (cached.epoch == epoch && cached.sessionVersion == sessionVersion &&
                    cached.pendingToolMarker == pendingToolMarker
                ) {
                    return cached.messages
                }
            }
        }
        val messages = withContext(Dispatchers.IO) {
            buildHistoryUncached(sessionId, pendingToolMarker)
        }
        synchronized(historyCache) {
            historyCache[sessionId] =
                HistoryEntry(epoch, sessionVersion, pendingToolMarker, messages)
        }
        return messages
    }

    private suspend fun buildHistoryUncached(sessionId: String, pendingToolMarker: String): List<AgentMessage> {
        val records = messageRepository.getMessagesBySessionOnce(sessionId)
            .filter { !it.isCompacted && !it.isContextExcluded }
            .let { orderHistoryRecords(it) }
        return assembleHistoryMessages(
            records = records,
            pendingMarkers = listOf(pendingToolMarker, SessionUseCase.LEGACY_PENDING_TOOL_MARKER)
        ) { e ->
            if (e.isCompactionMarker) emptyList() else e.attachments.mapNotNull { it.toAgentImage() }
        }
    }

    private fun AgentAttachment.toAgentImage(): com.hulicode.feature.agent.domain.model.AgentImage? {
        if (!isImage || localPath.isBlank()) return null
        val file = java.io.File(localPath)
        if (!file.exists() || !file.isFile || file.length() <= 0) return null
        // 按路径+大小+修改时间缓存 base64：文件未变时直接复用，省去每次 LLM 调用的重读+编码。
        val key = "$localPath:${file.length()}:${file.lastModified()}"
        cachedImageBase64(key)?.let { cached ->
            return com.hulicode.feature.agent.domain.model.AgentImage(
                mimeType = cached.mimeType,
                base64Data = cached.base64,
                path = containerPath
            )
        }
        return try {
            val (mime, base64) = com.hulicode.core.util.ImageDownscaler.downscaleFileToBase64(
                file, mimeType.ifBlank { "image/jpeg" }
            ) ?: return null
            cacheImageBase64(key, CachedImage(mime, base64))
            com.hulicode.feature.agent.domain.model.AgentImage(
                mimeType = mime,
                base64Data = base64,
                path = containerPath
            )
        } catch (e: Exception) {
            null
        }
    }
}
