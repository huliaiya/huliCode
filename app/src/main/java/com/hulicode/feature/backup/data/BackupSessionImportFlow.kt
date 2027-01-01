package com.hulicode.feature.backup.data

import androidx.room.withTransaction
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_LEGACY_SNAPSHOT
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_MESSAGES
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_METADATA
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_SESSIONS
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_TODOS
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.TAG
import com.hulicode.feature.backup.domain.AgentMessageDto
import com.hulicode.feature.backup.domain.BackupCorruptedException
import com.hulicode.feature.backup.domain.BackupMetadata
import com.hulicode.feature.backup.domain.BackupSecurity
import com.hulicode.feature.backup.domain.ChatSessionDto
import com.hulicode.feature.backup.domain.SessionImportPreview
import com.hulicode.feature.backup.domain.SessionImportResult
import com.hulicode.feature.backup.domain.SessionImportTarget
import com.hulicode.feature.backup.domain.TodoItemDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.UUID

/**
 * 会话包（仅会话导出/导入）流程：与普通备份共用包格式与解密链路，但导入走独立路径——
 * 只写会话/消息/待办三表，副本 ID 按目标实例派生，单个 Room 事务提交。
 *
 * 不迁移：群聊（group_chat 状态文件在包外）、插件外部会话；不复制设置/插件/工作区文件。
 */

/** 副本 ID 派生：UUID v3，同实例 ref 下同源 ID 结果恒定，保证重复导入幂等。 */
internal fun deriveSessionImportId(instanceRef: String, sourceId: String): String =
    UUID.nameUUIDFromBytes("chat-import:$instanceRef:$sourceId".toByteArray(Charsets.UTF_8)).toString()

/** 解析会话导入目标：当前激活后端实例 + 前台工作区；未初始化或无工作区时抛出可读错误。 */
internal fun BackupManagerImpl.resolveSessionImportTarget(): SessionImportTarget {
    val backend = executionBackendRegistry.currentBackend()
    val workspace = workspaceRepository.activeWorkspace()
    if (workspace == null || !workspaceRepository.isInitializedForActiveBackend()) {
        FileLogger.e(
            TAG,
            "会话导入目标不可用：initialized=${workspaceRepository.isInitializedForActiveBackend()} " +
                "activeWorkspace=${workspace?.name}"
        )
        error(context.getString(R.string.backup_session_import_target_unavailable))
    }
    return SessionImportTarget(
        backendId = backend.id,
        instanceId = backend.instanceId,
        workspaceName = workspace.name,
        workspacePath = workspace.path
    )
}

internal suspend fun BackupManagerImpl.previewSessionImportFromStream(
    input: InputStream,
    password: CharArray?,
    onProgress: (Int) -> Unit = {},
    alreadyDecrypted: Boolean = false
): Result<SessionImportPreview> {
    require(!alreadyDecrypted || (password == null || password.isEmpty())) {
        "alreadyDecrypted 与口令不能同时提供"
    }
    val pw = password?.takeIf { it.isNotEmpty() }
    return withContext(Dispatchers.IO) {
        onProgress(0)
        FileLogger.i(TAG, "会话包导入预览开始（${if (pw != null) "加密" else "明文"}）")
        runCatching {
            val target = resolveSessionImportTarget()
            val scan = openTar(input, pw).use { source ->
                readSessionPackage(source.tar, target.instanceId, onProgress)
            }
            if (scan.sessions.isEmpty()) error(context.getString(R.string.backup_session_import_empty))
            SessionImportPreview(
                sessionCount = scan.sessions.size,
                messageCount = scan.messageCount,
                todoCount = scan.todoCount,
                target = target
            )
        }
            .onSuccess {
                onProgress(100)
                FileLogger.i(TAG, "会话包导入预览完成：${it.sessionCount} 个会话 -> ${it.target.workspaceName}")
            }
            .onFailure { FileLogger.e(TAG, "会话包导入预览失败", it) }
            .recoverCatching { e -> mapImportError(e, pw) }
    }
}

internal suspend fun BackupManagerImpl.importSessionsFromStream(
    input: InputStream,
    password: CharArray?,
    onProgress: (Int) -> Unit = {},
    alreadyDecrypted: Boolean = false
): Result<SessionImportResult> {
    require(!alreadyDecrypted || (password == null || password.isEmpty())) {
        "alreadyDecrypted 与口令不能同时提供"
    }
    val pw = password?.takeIf { it.isNotEmpty() }
    return withContext(Dispatchers.IO) {
        onProgress(0)
        FileLogger.i(TAG, "会话包导入开始（${if (pw != null) "加密" else "明文"}）")
        runCatching {
            // 副本 ID 依赖全量消息/待办 id 映射（compactedBySummaryId 可能前向引用），需要两遍读取，
            // 因此先物化到临时文件再逐遍解析。
            val (temp, _) = prepareImportFile(input, pw) { progress -> onProgress(progress * 10 / 100) }
            try {
                val target = resolveSessionImportTarget()
                val scan = FileInputStream(temp).buffered().use { fileInput ->
                    openTar(fileInput, null).use { source ->
                        readSessionPackage(source.tar, target.instanceId) { progress ->
                            onProgress(10 + progress * 25 / 100)
                        }
                    }
                }
                if (scan.sessions.isEmpty()) error(context.getString(R.string.backup_session_import_empty))
                val plan = buildSessionImportPlan(scan, target.instanceId)
                onProgress(35)
                val result = writeSessionPackage(temp, plan, target) { progress ->
                    onProgress(35 + progress * 60 / 100)
                }
                onProgress(100)
                FileLogger.i(TAG, "会话包导入完成：$result")
                result
            } finally {
                // 物化的会话包可能是解密明文，覆写后删。
                deleteTempSecurely(temp)
            }
        }
            .onFailure { FileLogger.e(TAG, "会话包导入失败", it) }
            .recoverCatching { e -> mapImportError(e, pw) }
    }
}

/** 会话包第一遍扫描：版本校验 + 会话行 + 消息 id 派生映射与计数，不写库。 */
internal class SessionPackageScan(
    val sessions: List<ChatSessionDto>,
    val messageIdMap: Map<String, String>,
    val messageCount: Int,
    val todoCount: Int
)

/** 会话组决策：Imported 写入 / Skipped 已存在（整组跳过，首次导入为准）/ Orphan 父链断裂（过滤）。 */
internal sealed interface SessionImportDecision {
    data class Imported(val derivedId: String) : SessionImportDecision
    data object Skipped : SessionImportDecision
    data object Orphan : SessionImportDecision
}

/** 导入计划：全量派生 id 映射 + 每个源会话的决策。 */
internal class SessionImportPlan(
    val decisions: Map<String, SessionImportDecision>,
    val idMap: Map<String, String>,
    val messageIdMap: Map<String, String>,
    val importedSessions: Map<String, String>
)

internal suspend fun BackupManagerImpl.readSessionPackage(
    tar: TarArchiveInputStream,
    instanceRef: String,
    onProgress: (Int) -> Unit = {}
): SessionPackageScan {
    var metadataSeen = false
    var legacySeen = false
    val sessions = ArrayList<ChatSessionDto>()
    val messageIdMap = HashMap<String, String>()
    var messageCount = 0
    var todoCount = 0
    var entryCount = 0
    var totalBytes = 0L
    val jsonlBudget = com.hulicode.feature.backup.domain.JsonlRowBudget()
    val duplicates = TarDuplicateTracker()
    var entry = tar.nextEntry
    while (entry != null) {
        entryCount++
        if (entry.isSymbolicLink || entry.isLink || entry.isCharacterDevice ||
            entry.isBlockDevice || entry.isFIFO || entry.size < 0
        ) throw BackupCorruptedException()
        // 重复 sessions/messages 条目拒绝：第二份不得覆盖/重复导入第一份。
        duplicates.check(entry.name, entry.isDirectory)
        totalBytes += entry.size
        BackupSecurity.checkTarBudget(entryCount, totalBytes)
        when (entry.name) {
            FILE_METADATA -> {
                if (entry.size > BackupSecurity.MAX_METADATA_BYTES) throw BackupCorruptedException()
                if (metadataSeen) throw BackupCorruptedException()
                val plain = readEntryCapped(tar, BackupSecurity.MAX_METADATA_BYTES)
                val metadata = json.decodeFromString(BackupMetadata.serializer(), String(plain, Charsets.UTF_8))
                checkVersion(metadata.schemaVersion)
                metadataSeen = true
                onProgress(5)
            }
            FILE_LEGACY_SNAPSHOT -> legacySeen = true
            FILE_SESSIONS -> {
                restoreJsonl(tar, ChatSessionDto.serializer(), jsonlBudget) { batch ->
                    sessions.addAll(batch)
                }
                onProgress(20)
            }
            FILE_MESSAGES -> {
                messageCount = restoreJsonl(tar, AgentMessageDto.serializer(), jsonlBudget) { batch ->
                    batch.forEach { messageIdMap[it.id] = deriveSessionImportId(instanceRef, it.id) }
                }
                onProgress(35)
            }
            FILE_TODOS -> {
                todoCount = restoreJsonl(tar, TodoItemDto.serializer(), jsonlBudget) { }
                onProgress(40)
            }
        }
        entry = tar.nextEntry
    }
    if (legacySeen && !metadataSeen) error(context.getString(R.string.backup_session_package_legacy))
    if (!metadataSeen) error(context.getString(R.string.backup_session_package_invalid))
    return SessionPackageScan(sessions, messageIdMap, messageCount, todoCount)
}

internal suspend fun BackupManagerImpl.buildSessionImportPlan(
    scan: SessionPackageScan,
    instanceRef: String
): SessionImportPlan {
    val existingIds = chatSessionDao.getAllOnce().map { it.id }.toSet()
    val idMap = HashMap<String, String>(scan.sessions.size)
    val decisions = HashMap<String, SessionImportDecision>(scan.sessions.size)
    scan.sessions.forEach { session ->
        val derived = deriveSessionImportId(instanceRef, session.id)
        idMap[session.id] = derived
        decisions[session.id] =
            if (derived in existingIds) SessionImportDecision.Skipped else SessionImportDecision.Imported(derived)
    }
    // 孤儿过滤：父会话不在包内或父链已被过滤时，子会话整组过滤（迭代到不动点，处理多层嵌套）。
    var changed = true
    while (changed) {
        changed = false
        scan.sessions.forEach { session ->
            if (decisions[session.id] !is SessionImportDecision.Imported) return@forEach
            val parentId = session.parentId ?: return@forEach
            val parentGone = idMap[parentId] == null || decisions[parentId] is SessionImportDecision.Orphan
            if (parentGone) {
                decisions[session.id] = SessionImportDecision.Orphan
                changed = true
            }
        }
    }
    val importedSessions = decisions.mapNotNull { (sourceId, decision) ->
        (decision as? SessionImportDecision.Imported)?.let { sourceId to it.derivedId }
    }.toMap()
    return SessionImportPlan(
        decisions = decisions,
        idMap = idMap,
        messageIdMap = scan.messageIdMap,
        importedSessions = importedSessions
    )
}

internal suspend fun BackupManagerImpl.writeSessionPackage(
    temp: File,
    plan: SessionImportPlan,
    target: SessionImportTarget,
    onProgress: (Int) -> Unit = {}
): SessionImportResult {
    // 提交前复核：预览与确认之间用户可能已切换工作区/后端，不一致时中止而不是写错目标。
    val ws = workspaceRepository.activeWorkspace()
    if (ws == null || ws.path != target.workspacePath || ws.instanceId != target.instanceId) {
        FileLogger.e(TAG, "会话导入目标已变化：preview=${target.workspaceName} current=${ws?.name}")
        error(context.getString(R.string.backup_session_import_target_changed))
    }
    val idRemap = plan.idMap + plan.messageIdMap
    var sessions = 0
    var messages = 0
    var todos = 0

    FileInputStream(temp).buffered().use { fileInput ->
        openTar(fileInput, null).use { source ->
            val tar = source.tar
            agentDatabase.withTransaction {
                var entryCount = 0
                var totalBytes = 0L
                val jsonlBudget = com.hulicode.feature.backup.domain.JsonlRowBudget()
                val duplicates = TarDuplicateTracker()
                var entry = tar.nextEntry
                while (entry != null) {
                    entryCount++
                    if (entry.isSymbolicLink || entry.isLink || entry.isCharacterDevice ||
                        entry.isBlockDevice || entry.isFIFO || entry.size < 0
                    ) throw BackupCorruptedException()
                    duplicates.check(entry.name, entry.isDirectory)
                    totalBytes += entry.size
                    BackupSecurity.checkTarBudget(entryCount, totalBytes)
                    when (entry.name) {
                        FILE_SESSIONS -> {
                            restoreJsonl(tar, ChatSessionDto.serializer(), jsonlBudget) { batch ->
                                val entities = batch.mapNotNull { dto ->
                                    val derived = plan.importedSessions[dto.id] ?: return@mapNotNull null
                                    // 会话包导入同样降级 AUTO：不能绕过应用设置 AUTO 的高危门控，
                                    // 直接给导入会话最高权限（与普通备份还原一致）。
                                    val (safeMode, safeModeBeforePlan) =
                                        BackupSecurity.downgradeAutoMode(dto.mode, dto.modeBeforePlan)
                                    val boundRepoPath = if (dto.parentId == null) {
                                        ensureSessionRepoDir(ws, derived)
                                    } else null
                                    dto.copy(
                                        id = derived,
                                        mode = safeMode,
                                        modeBeforePlan = safeModeBeforePlan,
                                        parentId = dto.parentId?.let { plan.idMap[it] },
                                        workspacePath = ws.path,
                                        backendInstanceId = ws.ref.backendInstanceId,
                                        workspaceId = ws.ref.workspaceId,
                                        // 单独导出导入的根会话自动绑定仓库：
                                        // 在目标工作区建会话专属目录（与新建会话一致），
                                        // 不再置空让导入会话裸奔共享工作区。
                                        // 子代理会话不单独绑仓库；远程工作区建不了则为 null。
                                        repoPath = boundRepoPath,
                                        repoOwnerSessionId = if (boundRepoPath != null) derived else null
                                    ).toEntity()
                                }
                                if (entities.isNotEmpty()) chatSessionDao.upsertAll(entities)
                                sessions += entities.size
                            }
                            onProgress(15)
                        }
                        FILE_MESSAGES -> {
                            restoreJsonl(tar, AgentMessageDto.serializer(), jsonlBudget) { batch ->
                                val entities = batch.mapNotNull { dto ->
                                    val derivedSessionId = plan.importedSessions[dto.sessionId]
                                        ?: return@mapNotNull null
                                    dto.copy(
                                        id = plan.messageIdMap[dto.id]
                                            ?: deriveSessionImportId(target.instanceId, dto.id),
                                        sessionId = derivedSessionId,
                                        content = remapImportedIdReferences(dto.content, idRemap),
                                        toolCallsJson = dto.toolCallsJson?.let { remapImportedIdReferences(it, idRemap) },
                                        toolArgs = dto.toolArgs?.let { remapImportedIdReferences(it, idRemap) },
                                        compactedBySummaryId = dto.compactedBySummaryId?.let { plan.messageIdMap[it] },
                                        attachmentsJson = dto.attachmentsJson?.let { clearAttachmentLocalPaths(it) }
                                    ).toEntity()
                                }
                                if (entities.isNotEmpty()) agentMessageDao.insertAll(entities)
                                messages += entities.size
                            }
                            onProgress(80)
                        }
                        FILE_TODOS -> {
                            restoreJsonl(tar, TodoItemDto.serializer(), jsonlBudget) { batch ->
                                val entities = batch.mapNotNull { dto ->
                                    val derivedSessionId = plan.importedSessions[dto.sessionId]
                                        ?: return@mapNotNull null
                                    dto.copy(
                                        id = deriveSessionImportId(target.instanceId, dto.id),
                                        sessionId = derivedSessionId
                                    ).toEntity()
                                }
                                if (entities.isNotEmpty()) todoItemDao.upsertAll(entities)
                                todos += entities.size
                            }
                            onProgress(95)
                        }
                    }
                    entry = tar.nextEntry
                }
            }
        }
    }
    return SessionImportResult(
        sessions = sessions,
        messages = messages,
        todoItems = todos,
        skippedSessions = plan.decisions.values.count { it is SessionImportDecision.Skipped },
        filteredOrphanSessions = plan.decisions.values.count { it is SessionImportDecision.Orphan }
    )
}

/**
 * 重映射消息文本里的会话/消息 id 引用（子代理派发与 task(send/read/stop) 的参数、结果 JSON）。
 * 只替换与源 id 完全一致的 UUID 记号，避免误伤普通文本。
 */
internal fun remapImportedIdReferences(text: String, idRemap: Map<String, String>): String {
    if (idRemap.isEmpty()) return text
    return UUID_TOKEN.replace(text) { match -> idRemap[match.value] ?: match.value }
}

private val UUID_TOKEN =
    Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

/** 附件不随会话包迁移：localPath 一律置空，保留文件名等展示元数据；结构异常时原样返回。 */
internal fun BackupManagerImpl.clearAttachmentLocalPaths(attachmentsJson: String): String {
    val element = runCatching { json.parseToJsonElement(attachmentsJson) }.getOrNull() ?: return attachmentsJson
    if (element !is JsonArray) return attachmentsJson
    val cleared = element.map { item ->
        if (item is JsonObject) JsonObject(LinkedHashMap(item).apply { put("localPath", JsonPrimitive("")) })
        else item
    }
    return json.encodeToString(JsonArray.serializer(), JsonArray(cleared))
}
