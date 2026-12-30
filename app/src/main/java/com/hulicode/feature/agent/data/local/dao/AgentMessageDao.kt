package com.hulicode.feature.agent.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.hulicode.feature.agent.data.local.entity.AgentMessageEntity
import com.hulicode.feature.agent.domain.model.AgentMessageUiRow
import com.hulicode.feature.agent.domain.model.ChatSearchMatch
import com.hulicode.feature.agent.domain.model.ScopedChatSearchMatch
import com.hulicode.feature.agent.domain.model.SessionMessageCount
import com.hulicode.feature.agent.domain.model.SessionStorageUsage
import com.hulicode.feature.agent.domain.model.UserMessageAnchor
import com.hulicode.feature.agent.domain.prompt.SkillEvent
import kotlinx.coroutines.flow.Flow

@Dao
interface AgentMessageDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: AgentMessageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(messages: List<AgentMessageEntity>)

    @Query("SELECT EXISTS(SELECT 1 FROM chat_sessions WHERE id = :sessionId)")
    suspend fun sessionExists(sessionId: String): Boolean

    /**
     * 会话仍存在才插入，检查与插入同一事务：此前仓储先查存在再插入，
     * 删除恰好落在两步之间会写入孤儿消息（删后复活的残留）。
     */
    @Transaction
    suspend fun insertIfSessionExists(message: AgentMessageEntity) {
        if (sessionExists(message.sessionId)) insert(message)
    }

    @Transaction
    suspend fun insertAllIfSessionExists(messages: List<AgentMessageEntity>) {
        val existing = messages.map { it.sessionId }.distinct()
            .filter { sessionExists(it) }.toSet()
        val kept = messages.filter { it.sessionId in existing }
        if (kept.isNotEmpty()) insertAll(kept)
    }

    @Query("SELECT * FROM agent_messages WHERE sessionId = :sessionId ORDER BY timestamp ASC")
    fun getMessagesBySession(sessionId: String): Flow<List<AgentMessageEntity>>

    /**
     * 分页读取当前会话消息（仅 UI 渲染所需列，见 [AgentMessageUiRow]）。
     * 超长列截断必须留标记：正文/参数/思考截断后加省略号；
     * attachmentsJson 是 JSON，substr 截断后解码失败、附件会静默
     * 消失，故超限时整列置空并置 attachmentsTruncated 标记，
     * UI 明示附件未完整显示（原始数据仍在库里，未被改动）。
     *
     * 走只读事务执行：一页可能横跨多个 CursorWindow，框架游标在翻页时会重跑语句，
     * 若此时同会话的消息被并发删除，窗口里的行数与首次计数的行数不再一致，
     * getString 会抛 "Couldn't read row N, col 0 from CursorWindow"。
     */
    @Transaction
    @Query(
        """
        SELECT id, role,
               substr(content, 1, 120000) ||
                   CASE WHEN length(content) > 120000 THEN '…' ELSE '' END AS content,
               timestamp, toolName,
               substr(toolArgs, 1, 40000) ||
                   CASE WHEN length(toolArgs) > 40000 THEN '…' ELSE '' END AS toolArgs,
               isError,
               substr(reasoning, 1, 60000) ||
                   CASE WHEN length(reasoning) > 60000 THEN '…' ELSE '' END AS reasoning,
               CASE WHEN length(attachmentsJson) > 20000 THEN NULL
                    ELSE attachmentsJson END AS attachmentsJson,
               CASE WHEN length(attachmentsJson) > 20000 THEN 1 ELSE 0 END
                   AS attachmentsTruncated,
               isCompactionMarker, isContextSummary, inputTokens, outputTokens, cachedInputTokens,
               ttfbMillis, generationWindowMillis
        FROM (
            SELECT * FROM agent_messages WHERE sessionId = :sessionId ORDER BY timestamp DESC LIMIT :limit
        ) ORDER BY timestamp ASC
        """
    )
    fun getMessagesBySessionPaged(sessionId: String, limit: Int): Flow<List<AgentMessageUiRow>>

    /** 一次性读取（非 Flow），用于跨请求重建上下文历史。 */
    @Query("SELECT * FROM agent_messages WHERE sessionId = :sessionId ORDER BY timestamp ASC")
    suspend fun getMessagesBySessionOnce(sessionId: String): List<AgentMessageEntity>

    // 被压缩的指令仍决定会话状态；移除事件不进入模型历史，但也必须参与这里的回放。
    @Query("""
        SELECT id, content, toolArgs AS contentHash FROM agent_messages
        WHERE sessionId = :sessionId AND toolName = :marker AND toolCallId IS NULL
          AND ((role = 'USER' AND isContextExcluded = 0 AND toolArgs IS NOT NULL)
            OR (role = 'TOOL' AND isContextExcluded = 1 AND toolArgs IS NULL))
        ORDER BY timestamp ASC, id ASC
    """)
    suspend fun getSkillEvents(sessionId: String, marker: String): List<SkillEvent>

    /**
     * 按时间倒序读取一页消息，供插件只读会话内容。
     * [before] / [after] 为空表示不设该边界；返回按 timestamp 倒序，调用方需要时可再反转。
     */
    @Query(
        """
        SELECT * FROM agent_messages
        WHERE sessionId = :sessionId
          AND (:before IS NULL OR timestamp < :before)
          AND (:after IS NULL OR timestamp > :after)
        ORDER BY timestamp DESC
        LIMIT :limit
        """
    )
    suspend fun getMessagesPageDescending(
        sessionId: String,
        before: Long?,
        after: Long?,
        limit: Int
    ): List<AgentMessageEntity>

    @Query("DELETE FROM agent_messages WHERE sessionId = :sessionId")
    suspend fun deleteBySession(sessionId: String)

    @Query("SELECT * FROM agent_messages WHERE sessionId = :sessionId AND isCompacted = 0 AND isContextExcluded = 0 ORDER BY timestamp ASC, id ASC")
    suspend fun getCompactionCandidates(sessionId: String): List<AgentMessageEntity>

    @Query("UPDATE agent_messages SET isCompacted = 1, compactedBySummaryId = :summaryId WHERE sessionId = :sessionId AND id IN (:headIds) AND isCompacted = 0 AND isContextExcluded = 0")
    suspend fun markMessagesCompactedByIds(sessionId: String, headIds: List<String>, summaryId: String): Int

    @Query("UPDATE chat_sessions SET lastInputTokens = 0 WHERE id = :sessionId")
    suspend fun resetLastInputTokens(sessionId: String)

    @Transaction
    suspend fun commitCompaction(
        sessionId: String,
        headIds: List<String>,
        messages: List<AgentMessageEntity>,
        summaryId: String,
        expectedHistory: List<AgentMessageEntity>
    ) {
        // 孤儿摘要防线：没有被压缩的历史行、摘要行缺失/串会话时拒绝落库，
        // 否则摘要无归属地留在会话里，回放时冒充一段不存在的历史。
        check(headIds.isNotEmpty() && headIds.distinct().size == headIds.size) {
            "Compaction head is empty or duplicated"
        }
        check(messages.all { it.sessionId == sessionId }) { "Compaction rows belong to another session" }
        check(messages.any { it.id == summaryId && it.isContextSummary }) {
            "Compaction summary row missing"
        }
        check(messages.none { it.id in headIds }) { "Compaction summary overlaps head" }
        check(sessionExists(sessionId)) { "Session missing while committing compaction" }
        // 乐观锁只守「摘要材料未被改动」，不要求整表冻结：摘要生成期间
        // 插话/新消息追加落库是正常并发，此前全量相等校验让手动压缩
        // 期间一插话摘要就白跑不落库。允许追加新行（回放时摘要在前、
        // 新行在保留段后，语义不变）；但期望行被删/被改、或期间已有
        // 另一份压缩落库（新增标记/摘要行）时仍拒绝，防双摘要叠加。
        val current = getCompactionCandidates(sessionId)
        val currentById = current.associateBy { it.id }
        check(expectedHistory.all { currentById[it.id] == it }) {
            "History changed while summarizing"
        }
        val expectedIds = expectedHistory.mapTo(HashSet()) { it.id }
        check(current.none {
            it.id !in expectedIds && (it.isCompactionMarker || it.isContextSummary)
        }) { "Another compaction committed while summarizing" }
        for (ids in headIds.chunked(900)) {
            check(markMessagesCompactedByIds(sessionId, ids, summaryId) == ids.size) { "Compaction candidates changed" }
        }
        insertAll(messages)
        resetLastInputTokens(sessionId)
    }

    /**
     * 恢复「所有者摘要已不存在」的压缩行，含被更晚压缩吞掉的旧摘要与压缩标记。返回受影响行数。
     * 回退点在压缩之前时，该压缩的摘要被删掉，它覆盖的历史才需要重新参与回放。
     */
    @Query(
        """
        UPDATE agent_messages SET isCompacted = 0, compactedBySummaryId = NULL
        WHERE sessionId = :sessionId
          AND isCompacted = 1
          AND isContextExcluded = 0
          AND compactedBySummaryId IS NOT NULL
          AND NOT EXISTS (SELECT 1 FROM agent_messages s WHERE s.id = agent_messages.compactedBySummaryId)
        """
    )
    suspend fun restoreCompactedByMissingSummary(sessionId: String): Int

    /**
     * 旧版压缩没有逐条摘要归属（[AgentMessageEntity.compactedBySummaryId] 为空）：
     * 无法判断归属哪个摘要，只在会话已无存活摘要（压缩被整体撤销）时恢复。
     */
    @Query(
        """
        UPDATE agent_messages SET isCompacted = 0, compactedBySummaryId = NULL
        WHERE sessionId = :sessionId
          AND isCompacted = 1
          AND isContextExcluded = 0
          AND isContextSummary = 0
          AND isCompactionMarker = 0
          AND compactedBySummaryId IS NULL
          AND NOT EXISTS (SELECT 1 FROM agent_messages s WHERE s.sessionId = :sessionId AND s.isContextSummary = 1 AND s.isCompacted = 0)
        """
    )
    suspend fun restoreUnattributedCompactedWithoutSummary(sessionId: String): Int

    @Transaction
    suspend fun rewindConversation(sessionId: String, cutoff: Long) {
        // 先删回滚点及之后：落在该范围内的压缩摘要一并删除，留在库里的才是回退点之前已生效的摘要。
        deleteMessagesFromTimestamp(sessionId, cutoff)
        // 压缩链逐层恢复：被删摘要吞掉的旧摘要本身也带 isCompacted 标记，需先恢复为存活，
        // 它覆盖的历史才能继续留在压缩状态。每轮解开一层，直到没有归属失效的压缩行为止。
        while (restoreCompactedByMissingSummary(sessionId) > 0) {
            // 仅用于迭代至收敛，无循环体。
        }
        restoreUnattributedCompactedWithoutSummary(sessionId)
        deleteOrphanCompactionMarkers(sessionId)
        resetLastInputTokens(sessionId)
    }

    /** 存活的压缩标记/摘要行（按时间序），用于标记-摘要配对清理。 */
    @Query(
        "SELECT * FROM agent_messages WHERE sessionId = :sessionId " +
            "AND (isCompactionMarker = 1 OR isContextSummary = 1) AND isCompacted = 0 " +
            "ORDER BY timestamp ASC, id ASC"
    )
    suspend fun getLiveCompactionPairRows(sessionId: String): List<AgentMessageEntity>

    /**
     * 删除没有配对摘要的孤儿压缩标记：摘要被删/回退掉后标记单独留在
     * 回放里，模型只看到「已压缩」却没有摘要内容。摘要单独存在（旧版
     * 无标记）仍携带上下文，不删。标记与摘要按时间序相邻配对。
     */
    suspend fun deleteOrphanCompactionMarkers(sessionId: String) {
        val rows = getLiveCompactionPairRows(sessionId)
        var i = 0
        while (i < rows.size) {
            val row = rows[i]
            if (row.isCompactionMarker) {
                val next = rows.getOrNull(i + 1)
                if (next != null && next.isContextSummary) {
                    i += 2
                } else {
                    deleteMessageRowById(row.id)
                    i++
                }
            } else {
                i++
            }
        }
    }

    /** 摘要被删后逐层恢复被它吞掉的历史（含旧摘要），再清孤儿标记。 */
    suspend fun restoreAfterSummaryRemoval(sessionId: String) {
        while (restoreCompactedByMissingSummary(sessionId) > 0) {
            // 迭代至收敛：每轮解开一层压缩链。
        }
        restoreUnattributedCompactedWithoutSummary(sessionId)
        deleteOrphanCompactionMarkers(sessionId)
    }

    @Query(
        "SELECT DISTINCT sessionId FROM agent_messages " +
            "WHERE isContextSummary = 1 AND content LIKE :prefix || '%'"
    )
    suspend fun localFallbackSummarySessionIds(prefix: String): List<String>

    /**
     * 被后续压缩吞掉的兜底摘要：它覆盖的原文改挂到吞掉它的摘要名下。原文继续
     * 保持压缩（模型摘要已包含其信息，不重复回放），但归属链不再断在兜底行上——
     * 日后模型摘要被删/回退时原文能直接恢复，而不是先复活一份抽取式兜底。
     */
    @Query(
        """
        UPDATE agent_messages
        SET compactedBySummaryId = (
            SELECT f.compactedBySummaryId FROM agent_messages f
            WHERE f.id = agent_messages.compactedBySummaryId
        )
        WHERE isCompacted = 1 AND compactedBySummaryId IN (
            SELECT fb.id FROM agent_messages fb
            WHERE fb.isContextSummary = 1 AND fb.isCompacted = 1
              AND fb.compactedBySummaryId IS NOT NULL
              AND fb.content LIKE :prefix || '%'
              AND EXISTS (
                  SELECT 1 FROM agent_messages owner
                  WHERE owner.id = fb.compactedBySummaryId
              )
        )
        """
    )
    suspend fun reassignCompactedBySwallowedLocalFallback(prefix: String): Int

    /** 存活兜底（或吞它的摘要已不存在）覆盖的原文直接恢复参与回放。 */
    @Query(
        """
        UPDATE agent_messages SET isCompacted = 0, compactedBySummaryId = NULL
        WHERE isCompacted = 1 AND compactedBySummaryId IN (
            SELECT id FROM agent_messages
            WHERE isContextSummary = 1 AND content LIKE :prefix || '%'
        )
        """
    )
    suspend fun restoreCompactedByLocalFallback(prefix: String): Int

    @Query(
        "DELETE FROM agent_messages " +
            "WHERE isContextSummary = 1 AND content LIKE :prefix || '%'"
    )
    suspend fun deleteLocalFallbackSummaries(prefix: String): Int

    /**
     * 恢复旧版已落库的本地兜底压缩：模型摘要失败时抽取式摘要曾被写进历史并
     * 标记原文已压缩，原文从回放里消失。冷启动时把原文恢复、删掉兜底摘要与
     * 配对标记，下一轮重新尝试模型摘要。被兜底吞掉的旧模型摘要一并恢复存活，
     * 它覆盖的历史继续保持压缩。
     *
     * 兜底本身已被后续模型压缩吞掉时（兜底行 isCompacted=1）同样处理：覆盖
     * 原文先改挂到吞它的模型摘要（链式兜底逐层改挂至收敛），再删兜底行；
     * 吞它的摘要已不存在则原文直接恢复。返回恢复/改挂的原文行数。
     */
    @Transaction
    suspend fun restoreLocalFallbackCompactions(prefix: String): Int {
        val sessionIds = localFallbackSummarySessionIds(prefix)
        if (sessionIds.isEmpty()) return 0
        var reassigned = 0
        // 改挂必须有界：兜底摘要互相 compactedBy 成环（A 吞 B、B 吞 A，
        // 数据损坏/旧版 bug 可造成）时每轮都 moved>0，无上限 while(true)
        // 会在冷启动死循环。正常链深远小于上限；到顶仍未收敛说明成环，
        // 跳出后走下方 restoreCompactedByLocalFallback 把原文直接恢复
        // 回放、再删兜底行，数据不丢且必然终止。
        var rounds = 0
        while (rounds < MAX_FALLBACK_REASSIGN_ROUNDS) {
            val moved = reassignCompactedBySwallowedLocalFallback(prefix)
            if (moved == 0) break
            reassigned += moved
            rounds++
        }
        val restored = restoreCompactedByLocalFallback(prefix)
        deleteLocalFallbackSummaries(prefix)
        sessionIds.forEach { sessionId ->
            deleteOrphanCompactionMarkers(sessionId)
            resetLastInputTokens(sessionId)
        }
        return restored + reassigned
    }

    @Query("DELETE FROM agent_messages")
    suspend fun deleteAllMessages()

    @Query("SELECT * FROM agent_messages WHERE id = :id LIMIT 1")
    suspend fun getMessageById(id: String): AgentMessageEntity?

    /** 会话是否已有任何消息（LIMIT 1 快速判断，避免全量读取）。 */
    @Query("SELECT EXISTS(SELECT 1 FROM agent_messages WHERE sessionId = :sessionId LIMIT 1)")
    suspend fun hasMessages(sessionId: String): Boolean

    /** 批量版：一次 GROUP BY 查出给定会话集合里「有消息」的 sessionId，替代逐会话 hasMessages 的 N+1。 */
    @Query("SELECT sessionId FROM agent_messages WHERE sessionId IN (:sessionIds) GROUP BY sessionId")
    suspend fun sessionsWithMessages(sessionIds: List<String>): List<String>

    @Query("UPDATE agent_messages SET content = :content WHERE id = :id")
    suspend fun updateMessageContent(id: String, content: String)

    /** 清掉指定消息的 thinking 快照：签名校验失败后降级恢复，避免下一轮继续原样回传。 */
    @Query("UPDATE agent_messages SET signature = NULL, thinkingBlocksJson = NULL WHERE id IN (:ids)")
    suspend fun clearThinkingSnapshots(ids: List<String>)

    @Query("DELETE FROM agent_messages WHERE id = :id")
    suspend fun deleteMessageRowById(id: String)

    /**
     * 删除单条消息并维护压缩链：删的是摘要时连同配对标记一起删并恢复
     * 被吞历史；删的是标记时连同配对摘要一起删并恢复。此前只删一行，
     * 被压缩的历史永久隐藏（孤儿压缩行）、标记/摘要成对残缺。
     */
    @Transaction
    suspend fun deleteMessageById(id: String) {
        val target = getMessageById(id) ?: return
        if (target.isCompactionMarker || target.isContextSummary) {
            val rows = getLiveCompactionPairRows(target.sessionId)
            val index = rows.indexOfFirst { it.id == id }
            val partner = when {
                index < 0 -> null
                target.isCompactionMarker ->
                    rows.getOrNull(index + 1)?.takeIf { it.isContextSummary }
                else ->
                    rows.getOrNull(index - 1)?.takeIf { it.isCompactionMarker }
            }
            partner?.let { deleteMessageRowById(it.id) }
        }
        deleteMessageRowById(id)
        restoreAfterSummaryRemoval(target.sessionId)
    }

    @Query("DELETE FROM agent_messages WHERE sessionId = :sessionId AND timestamp >= :cutoffTimestamp")
    suspend fun deleteMessagesFromTimestamp(sessionId: String, cutoffTimestamp: Long)

    @Query("DELETE FROM agent_messages WHERE sessionId = :sessionId AND timestamp > :cutoffTimestamp")
    suspend fun deleteMessagesAfterTimestampRow(sessionId: String, cutoffTimestamp: Long)

    /**
     * 删除某时刻之后的消息（删用户消息连带整轮）：范围内的压缩摘要被
     * 删后必须恢复被它吞掉的历史并清孤儿标记，与回退路径一致；此前
     * 直删会让被压缩历史永久隐藏。
     */
    @Transaction
    suspend fun deleteMessagesAfterTimestamp(sessionId: String, cutoffTimestamp: Long) {
        deleteMessagesAfterTimestampRow(sessionId, cutoffTimestamp)
        restoreAfterSummaryRemoval(sessionId)
        resetLastInputTokens(sessionId)
    }

    /**
     * 把残留的「执行中」工具行（content 以占位标记开头）批量收尾为「已中断」。
     * 用于冷启动：上次进程被杀时正在执行的工具不可能仍在跑，否则其占位行会永久显示转圈。
     * 返回受影响的行数。
     */
    @Query("UPDATE agent_messages SET content = :interruptedContent, isError = 1 WHERE role = :toolRole AND content LIKE :pendingPrefix AND timestamp < :beforeMs")
    suspend fun markPendingToolsInterrupted(
        toolRole: String,
        pendingPrefix: String,
        interruptedContent: String,
        beforeMs: Long
    ): Int

    @Query("SELECT * FROM agent_messages WHERE content LIKE '%' || :query || '%' ORDER BY timestamp ASC")
    suspend fun searchMessages(query: String): List<AgentMessageEntity>

    /**
     * 跨会话搜索某工作区下的聊天记录：命中用户 / 助手正文，含已被压缩的原文（压缩不该让历史搜不到），仅排除内部摘要行。
     * [escapedQuery] 已由调用方转义 LIKE 通配符（`!` `%` `_`），配合 SQL 里的 ESCAPE '!'。
     */
    @Query(
        """
        SELECT m.id AS messageId,
               m.sessionId AS sessionId,
               s.title AS sessionTitle,
               s.workspacePath AS workspacePath,
               m.role AS role,
               m.content AS content,
               m.timestamp AS timestamp
        FROM agent_messages m
        JOIN chat_sessions s ON s.id = m.sessionId
        WHERE s.workspacePath = :workspacePath
          AND s.backendInstanceId IS NULL
          AND s.workspaceId IS NULL
          AND m.isContextSummary = 0
          AND m.isCompactionMarker = 0
          AND m.role IN ('USER', 'ASSISTANT')
          AND m.content LIKE '%' || :escapedQuery || '%' ESCAPE '!'
        ORDER BY m.timestamp DESC
        LIMIT :limit
        """
    )
    suspend fun searchInWorkspace(workspacePath: String, escapedQuery: String, limit: Int): List<ChatSearchMatch>

    /** 跨多个工作区搜索聊天记录，供「全部工作区」侧栏视图检索。 */
    @Query(
        """
        SELECT m.id AS messageId,
               m.sessionId AS sessionId,
               s.title AS sessionTitle,
               s.workspacePath AS workspacePath,
               m.role AS role,
               m.content AS content,
               m.timestamp AS timestamp
        FROM agent_messages m
        JOIN chat_sessions s ON s.id = m.sessionId
        WHERE s.workspacePath IN (:workspacePaths)
          AND s.backendInstanceId IS NULL
          AND s.workspaceId IS NULL
          AND m.isContextSummary = 0
          AND m.isCompactionMarker = 0
          AND m.role IN ('USER', 'ASSISTANT')
          AND m.content LIKE '%' || :escapedQuery || '%' ESCAPE '!'
        ORDER BY m.timestamp DESC
        LIMIT :limit
        """
    )
    suspend fun searchInWorkspaces(workspacePaths: List<String>, escapedQuery: String, limit: Int): List<ChatSearchMatch>

    /** 全库搜索所有工作区（含本地与离线远程历史）的聊天记录，供设置页「会话管理」使用。 */
    @Query(
        """
        SELECT m.id AS messageId,
               m.sessionId AS sessionId,
               s.title AS sessionTitle,
               s.workspacePath AS workspacePath,
               m.role AS role,
               m.content AS content,
               m.timestamp AS timestamp
        FROM agent_messages m
        JOIN chat_sessions s ON s.id = m.sessionId
        WHERE m.isContextSummary = 0
          AND m.isCompactionMarker = 0
          AND m.role IN ('USER', 'ASSISTANT')
          AND m.content LIKE '%' || :escapedQuery || '%' ESCAPE '!'
        ORDER BY m.timestamp DESC
        LIMIT :limit
        """
    )
    suspend fun searchAllWorkspaces(escapedQuery: String, limit: Int): List<ChatSearchMatch>

    /**
     * 当前后端可见工作区范围搜索：ref 精确匹配 + 同路径无歧义 legacy。
     * 结果带 ref 身份，供侧边栏命中后精准切区。
     */
    @Query(
        """
        SELECT m.id AS messageId,
               m.sessionId AS sessionId,
               s.title AS sessionTitle,
               s.workspacePath AS workspacePath,
               s.backendInstanceId AS backendInstanceId,
               s.workspaceId AS workspaceId,
               m.role AS role,
               m.content AS content,
               m.timestamp AS timestamp
        FROM agent_messages m
        JOIN chat_sessions s ON s.id = m.sessionId
        WHERE ((s.backendInstanceId = :backendInstanceId AND s.workspaceId IN (:workspaceIds))
            OR (s.backendInstanceId IS NULL AND s.workspaceId IS NULL AND s.workspacePath IN (:legacyPaths)
                AND NOT EXISTS (
                    SELECT 1 FROM chat_sessions bound
                    WHERE bound.workspacePath = s.workspacePath
                      AND (bound.backendInstanceId IS NOT NULL OR bound.workspaceId IS NOT NULL)
                      AND NOT (bound.backendInstanceId = :backendInstanceId AND bound.workspaceId IN (:workspaceIds))
                )))
          AND m.isContextSummary = 0
          AND m.isCompactionMarker = 0
          AND m.role IN ('USER', 'ASSISTANT')
          AND m.content LIKE '%' || :escapedQuery || '%' ESCAPE '!'
        ORDER BY m.timestamp DESC
        LIMIT :limit
        """
    )
    suspend fun searchInBackendWorkspaces(
        backendInstanceId: String,
        workspaceIds: List<String>,
        legacyPaths: List<String>,
        escapedQuery: String,
        limit: Int
    ): List<ScopedChatSearchMatch>

    /** 实时统计各会话的可见消息条数（含已压缩原文，与聊天分页口径一致），供设置页「会话管理」列表展示。 */
    @Query(
        """
        SELECT sessionId, COUNT(*) AS messageCount
        FROM agent_messages
        WHERE isContextSummary = 0
          AND isCompactionMarker = 0
        GROUP BY sessionId
        """
    )
    fun getSessionMessageCountsFlow(): Flow<List<SessionMessageCount>>

    /** 指定会话中时间戳不早于 [timestamp] 的消息条数（含并列时间戳），供定位时确定所需分页上限。 */
    @Query("SELECT COUNT(*) FROM agent_messages WHERE sessionId = :sessionId AND timestamp >= :timestamp")
    suspend fun countMessagesFromTimestamp(sessionId: String, timestamp: Long): Int

    /**
     * 会话内全部用户消息的定位信息（按时间正序），供聊天区右侧导航条使用。
     *
     * 导航条要能跳到会话任意一轮，而 UI 侧消息是按条数分页加载的，只能用轻量投影
     * （id + timestamp + 正文开头）把全量轮次单独取出来，不把历史正文一并读进内存。
     * 排除后台通知与压缩锚点：它们同样是 USER 角色，但不是用户发出的内容。
     * 已被压缩的用户原文仍保留锚点：压缩只改模型上下文，不该让历史导航消失。
     */
    @Query(
        """
        SELECT id, timestamp, substr(content, 1, 120) AS content FROM agent_messages
        WHERE sessionId = :sessionId
          AND role = 'USER'
          AND isContextSummary = 0
          AND isCompactionMarker = 0
        ORDER BY timestamp ASC, id ASC
        """
    )
    fun getUserMessageAnchors(sessionId: String): Flow<List<UserMessageAnchor>>

    @Query("SELECT * FROM agent_messages ORDER BY timestamp ASC")
    suspend fun getAllOnce(): List<AgentMessageEntity>

    /** 备份还原回滚日志：批量取将被覆盖的原行 / 删除还原新增行。 */
    @Query("SELECT * FROM agent_messages WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<AgentMessageEntity>

    @Query("DELETE FROM agent_messages WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    /** 分页读取（keyset：按 timestamp,id 字典序取 [limit] 条），供备份流式导出。 */
    @Query("SELECT * FROM agent_messages WHERE timestamp > :lastTimestamp OR (timestamp = :lastTimestamp AND id > :lastId) ORDER BY timestamp ASC, id ASC LIMIT :limit")
    suspend fun getPageAfter(lastTimestamp: Long, lastId: String, limit: Int): List<AgentMessageEntity>

    /** 按会话分页读取（keyset），供单会话备份流式导出。 */
    @Query("SELECT * FROM agent_messages WHERE sessionId = :sessionId AND (timestamp > :lastTimestamp OR (timestamp = :lastTimestamp AND id > :lastId)) ORDER BY timestamp ASC, id ASC LIMIT :limit")
    suspend fun getPageBySessionAfter(sessionId: String, lastTimestamp: Long, lastId: String, limit: Int): List<AgentMessageEntity>

    /**
     * 各会话消息正文占用的字节数（降序取前 [limit] 个），供存储空间页拆解「聊天记录」构成。
     *
     * `LENGTH(CAST(x AS BLOB))` 取的是 UTF-8 字节数——直接 `LENGTH(x)` 对文本返回字符数，中文会少算三分之二。
     * 只统计几个大字段，因此是估算值：不含索引、页对齐与 WAL 开销，必然小于数据库文件本身。
     */
    @Query(
        """
        SELECT m.sessionId AS sessionId,
               s.title AS title,
               COUNT(*) AS messageCount,
               SUM(
                   LENGTH(CAST(m.content AS BLOB))
                   + LENGTH(CAST(IFNULL(m.toolCallsJson, '') AS BLOB))
                   + LENGTH(CAST(IFNULL(m.toolArgs, '') AS BLOB))
                   + LENGTH(CAST(IFNULL(m.reasoning, '') AS BLOB))
                   + LENGTH(CAST(IFNULL(m.thinkingBlocksJson, '') AS BLOB))
                   + LENGTH(CAST(IFNULL(m.attachmentsJson, '') AS BLOB))
               ) AS bytes
        FROM agent_messages m
        LEFT JOIN chat_sessions s ON s.id = m.sessionId
        GROUP BY m.sessionId
        ORDER BY bytes DESC
        LIMIT :limit
        """
    )
    suspend fun sessionStorageUsage(limit: Int): List<SessionStorageUsage>

    companion object {
        /** 兜底摘要链式改挂的轮次上限，防 compactedBy 成环冷启动死循环。 */
        const val MAX_FALLBACK_REASSIGN_ROUNDS = 128
    }
}

