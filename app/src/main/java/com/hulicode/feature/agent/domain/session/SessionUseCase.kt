package com.hulicode.feature.agent.domain.session

import android.content.Context
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.model.AgentMode
import com.hulicode.feature.agent.domain.run.runCatchingCancellable
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.domain.model.GoalStatus
import com.hulicode.feature.agent.domain.model.ReasoningEffort
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.agent.domain.repository.ChatSessionRepository
import com.hulicode.feature.agent.domain.repository.CheckpointRepository
import com.hulicode.feature.agent.domain.repository.MessageRepository
import com.hulicode.feature.agent.domain.repository.TodoRepository
import com.hulicode.core.workspace.FileAccessProvider
import com.hulicode.core.workspace.model.WorkspaceRef
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import java.util.UUID
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

@Singleton
class SessionUseCase @Inject constructor(
    private val chatSessionRepository: ChatSessionRepository,
    private val messageRepository: MessageRepository,
    @param:ApplicationContext private val appContext: Context,
    private val sessionRepoStore: SessionRepoStore,
    private val artifactStore: SessionArtifactStore? = null,
    private val checkpointRepository: CheckpointRepository? = null,
    // Provider 延迟注入断环：FileAccessProvider(Delegating) -> 后端注册表 -> WorkspaceRepositoryImpl -> SessionUseCase
    private val fileAccessProvider: Provider<FileAccessProvider>? = null,
    // Provider 延迟注入断环：SessionRunStopper -> AgentRunManager -> SessionUseCase。
    // 测试可不传（无运行可停）；生产由 Hilt 绑定适配器。
    private val runStopper: Provider<SessionRunStopper>? = null,
    // 与仓储层共享同一墓碑注册表：直写 upsert/消息/待办/检查点都受守卫，
    // 不再只有 upsertSession 一条路径防复活。测试可传共享实例。
    private val deletedSessions: DeletedSessionRegistry = DeletedSessionRegistry(),
    private val todoRepository: TodoRepository? = null
) {
    fun isSessionDeleted(id: String): Boolean = deletedSessions.isDeleted(id)

    private suspend fun markDeleted(ids: Collection<String>) = deletedSessions.markDeleted(ids)

    /** BFS 收集会话家族（含孙会话，防环）：根在首位，后代按层序。 */
    suspend fun collectFamily(rootId: String): List<ChatSession> {
        val root = chatSessionRepository.getById(rootId)
        val family = mutableListOf<ChatSession>()
        root?.let { family.add(it) }
        val seen = mutableSetOf(rootId)
        val queue = ArrayDeque<String>()
        queue.add(rootId)
        while (queue.isNotEmpty()) {
            val parentId = queue.removeFirst()
            chatSessionRepository.getSubSessionsByParentOnce(parentId).forEach { child ->
                if (seen.add(child.id)) {
                    family.add(child)
                    queue.add(child.id)
                }
            }
        }
        return family
    }

    suspend fun collectFamilyIds(rootId: String): List<String> {
        val ids = collectFamily(rootId).map { it.id }
        return if (rootId in ids) ids else listOf(rootId) + ids
    }

    companion object {
        private const val TAG = "SessionUseCase"
        const val TITLE_MAX = 20
        /** 工具占位行前缀：标记「执行中、结果未回」的孤儿，UI 与回放据此识别。 */
        const val PENDING_TOOL_MARKER = "[running]"
        /** 历史版本 emoji 前缀；冷启动收尾与回放仍需识别。 */
        const val LEGACY_PENDING_TOOL_MARKER = "\u23F3"
        /** 历史版本停止 emoji 前缀；UI 剥离结果文本时兼容。 */
        const val LEGACY_STOPPED_TOOL_MARKER = "\u23F9"
        /** 迟到子会话收割轮数上限，防病态派生让删除永不结束。 */
        const val MAX_LATE_FAMILY_ROUNDS = 8
    }

    /**
     * 冷启动收尾：上次进程被杀时若有工具正在执行，其占位行会永久显示「执行中」。
     * 只收尾本进程启动之前落库的占位行：进程先被 IM 桥/插件/保活在后台拉起
     * 并已开始跑工具、用户随后打开聊天页时，无截断的清理会把正在执行的
     * 工具误标「已中断」，假错误结果还会配对进历史上下文。
     */
    suspend fun initColdStartCleanup() {
        runCatchingCancellable {
            val processStartWallMs = System.currentTimeMillis() -
                (android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime())
            val n = listOf(PENDING_TOOL_MARKER, LEGACY_PENDING_TOOL_MARKER).sumOf { marker ->
                messageRepository.markPendingToolsInterrupted(
                    toolRole = MessageRole.TOOL.name,
                    pendingPrefix = "$marker%",
                    interruptedContent = appContext.getString(R.string.chat_tool_interrupted),
                    beforeMs = processStartWallMs
                )
            }
            if (n > 0) FileLogger.i(TAG, "冷启动收尾 $n 条残留「执行中」工具行为已中断")
        }.onFailure { FileLogger.e(TAG, "回收残留执行中工具行失败", it) }
        // 旧版压缩失败时本地兜底摘要曾落库并标记原文已压缩，历史从回放消失；
        // 冷启动恢复原文（SSH 与本地会话同走 Room，一并恢复），下轮重试模型摘要。
        runCatchingCancellable {
            val restored = messageRepository.restoreLocalFallbackCompactions()
            if (restored > 0) FileLogger.i(TAG, "冷启动恢复 $restored 条被本地兜底压缩覆盖的历史原文")
        }.onFailure { FileLogger.e(TAG, "恢复本地兜底压缩历史失败", it) }
    }

    fun newSession(
        workspacePath: String,
        providerId: String? = null,
        model: String? = null,
        reasoningEffort: String = ReasoningEffort.MEDIUM.name,
        mode: AgentMode = AgentMode.BUILD,
        repoPath: String? = null,
        repoOwnerSessionId: String? = null
    ): ChatSession {
        val now = System.currentTimeMillis()
        return ChatSession(
            id = UUID.randomUUID().toString(),
            title = appContext.getString(R.string.chat_default_session_title),
            workspacePath = workspacePath,
            createdAt = now,
            updatedAt = now,
            mode = mode,
            providerId = providerId,
            model = model,
            reasoningEffort = runCatching { ReasoningEffort.valueOf(reasoningEffort) }.getOrDefault(ReasoningEffort.MEDIUM),
            repoPath = repoPath,
            repoOwnerSessionId = repoOwnerSessionId
        )
    }

    fun newSession(
        workspaceRef: WorkspaceRef,
        workspacePath: String,
        providerId: String? = null,
        model: String? = null,
        reasoningEffort: String = ReasoningEffort.MEDIUM.name,
        mode: AgentMode = AgentMode.BUILD,
        repoPath: String? = null,
        repoOwnerSessionId: String? = null
    ): ChatSession = newSession(
        workspacePath, providerId, model, reasoningEffort, mode, repoPath, repoOwnerSessionId
    ).copy(workspaceRef = workspaceRef)

    fun getSessionsOfWorkspace(workspaceRef: WorkspaceRef) =
        chatSessionRepository.getAllSessionsByWorkspaceRef(workspaceRef.backendInstanceId, workspaceRef.workspaceId)

    fun getRootSessionsOfWorkspace(workspaceRef: WorkspaceRef) =
        chatSessionRepository.getRootSessionsByWorkspaceRef(workspaceRef.backendInstanceId, workspaceRef.workspaceId)

    suspend fun deleteSessionsByWorkspace(workspaceRef: WorkspaceRef): Int {
        val sessions = chatSessionRepository.getAllSessionsByWorkspaceRefOnce(workspaceRef.backendInstanceId, workspaceRef.workspaceId)
        if (sessions.isEmpty()) return 0
        // 逐根会话走 deleteSession 级联（子会话/专属仓库/产物登记一致处理），
        // 不再整表删后只清仓库、漏掉子会话产物与登记。
        val deleted = mutableSetOf<String>()
        // 外部工作区只解除关联：不删产物文件，只清登记与会话专属仓库。
        sessions.filter { it.parentId == null }.forEach { root ->
            val ids = deleteSession(root.id, deleteRepo = false)
            deleted += ids
            ids.forEach { artifactStore?.clear(it) }
            cleanupOwnedRepo(root)
        }
        sessions.filter { it.id !in deleted }.forEach { orphan ->
            val ids = deleteSession(orphan.id, deleteRepo = false)
            deleted += ids
            ids.forEach { artifactStore?.clear(it) }
        }
        return sessions.size
    }

    suspend fun getFirstSessionOfWorkspace(workspaceRef: WorkspaceRef): ChatSession? =
        chatSessionRepository.getRootSessionsByWorkspaceRefOnce(workspaceRef.backendInstanceId, workspaceRef.workspaceId).firstOrNull()

    suspend fun getMostRecentSessionOfWorkspace(workspaceRef: WorkspaceRef): ChatSession? =
        chatSessionRepository.getLatestRootSessionByWorkspaceRef(workspaceRef.backendInstanceId, workspaceRef.workspaceId)

    suspend fun getEmptySessionOfWorkspace(workspaceRef: WorkspaceRef): ChatSession? =
        chatSessionRepository.getEmptyRootSessionByWorkspaceRef(workspaceRef.backendInstanceId, workspaceRef.workspaceId)

    suspend fun recycleEmptySessions(workspaceRef: WorkspaceRef, keepId: String? = null): Int {
        var count = 0
        chatSessionRepository.getRootSessionsByWorkspaceRefOnce(workspaceRef.backendInstanceId, workspaceRef.workspaceId).forEach { session ->
            if (session.id != keepId && !messageRepository.hasMessages(session.id)) {
                deleteSession(session.id, stopRunning = false)
                count++
            }
        }
        return count
    }

    suspend fun getLegacySessionsByWorkspace(workspacePath: String): List<ChatSession> =
        chatSessionRepository.getLegacySessionsByWorkspaceOnce(workspacePath)

    suspend fun claimLegacySessions(sessionIds: List<String>, workspaceRef: WorkspaceRef): Int {
        if (sessionIds.isEmpty()) return 0
        return chatSessionRepository.claimLegacySessions(sessionIds, workspaceRef.backendInstanceId, workspaceRef.workspaceId)
    }

    fun deriveTitle(request: String): String {
        val clean = request.trim().replace(Regex("\\s+"), " ")
        return if (clean.length <= TITLE_MAX) clean.ifBlank { appContext.getString(R.string.chat_session_fallback_title) }
        else clean.take(TITLE_MAX) + "…"
    }

    /** 删除会话及其全部子代理会话（消息 + 会话记录一并删除）。
     * [deleteRepo] 为 true 时级联删除本会话绑定的产物文件/脚本与专属仓库；
     * 只删本会话新建登记/检查点 CREATE 的文件，外部已有/共享仓库不删。
     *
     * 顺序（审查 P0-10）：
     * 1. 先递归收集子会话全集，并收集**每个**会话的产物路径——检查点/产物登记
     *    必须在删会话、清检查点之前读，否则产物列表为空、文件残留；
     * 2. 先删产物文件与专属仓库（失败记残留、保留登记供排查），再删消息与会话记录，
     *    避免会话已删而产物无从追溯；
     * 3. 子会话先于父会话删。本方法统一先落墓碑并经 SessionRunStopper 停掉
     *    整个家族（含孙会话）再删，所有删除入口都不再漏停、防删后复活。
     */
    suspend fun deleteSession(
        id: String,
        deleteRepo: Boolean = false,
        stopRunning: Boolean = true
    ): List<String> {
        // BFS 收集全部后代（含孙会话，防环）。
        val known = LinkedHashMap<String, ChatSession?>()
        collectFamily(id).forEach { known[it.id] = it }
        if (id !in known) known[id] = null
        val root = known[id]
        // 先落墓碑再停运行：停运行等待期间的迟到落盘也不能把会话写回。
        // 统一在此停整个家族，会话管理/删工作区/TaskTool 等入口不再漏停。
        markDeleted(known.keys)
        try {
            val stopper = if (stopRunning) {
                runCatching { runStopper?.get() }.getOrNull()
            } else {
                null
            }
            suspend fun stopOne(sessionId: String) {
                try {
                    stopper?.stopSessionAndJoin(sessionId)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    FileLogger.w(TAG, "删除前停止会话运行失败: $sessionId", e)
                }
            }
            if (stopRunning) {
                // 后代先停、根最后停：子代理结算通知父会话时父运行尚在，可正常收尾。
                (known.keys.filter { it != id }.asReversed() + id).forEach { stopOne(it) }
            }
            // 停运行/删产物期间可能新派生子会话（子会话又派孙会话）：循环收割
            // 直到家族不再增长（有界防病态派生），新成员同样落墓碑、停运行、
            // 走产物与行删除，不再只扫一轮留孤儿。
            var rounds = 0
            while (rounds++ < MAX_LATE_FAMILY_ROUNDS) {
                val late = collectFamily(id).filter { it.id !in known }
                if (late.isEmpty()) break
                late.forEach { known[it.id] = it }
                markDeleted(late.map { it.id })
                if (stopRunning) late.asReversed().forEach { stopOne(it.id) }
            }
            val allIds = known.keys.toList()
            val residualsBySession = mutableMapOf<String, MutableList<String>>()
            if (deleteRepo) {
                for (sessionId in allIds) {
                    val owner = known[sessionId]
                    val checkpointPaths = runCatchingCancellable {
                        checkpointRepository?.getCreatedFilePathsForSession(sessionId)
                    }.getOrElse {
                        // 读不到检查点产物清单就当没有产物会漏删文件还清登记：
                        // 记残留保留登记，删除结果不假报干净。
                        FileLogger.w(TAG, "读取检查点产物清单失败: $sessionId", it)
                        null
                    }
                    val artifactPaths = (artifactStore?.list(sessionId).orEmpty() +
                        checkpointPaths.orEmpty()).distinct()
                    val residuals = mutableListOf<String>()
                    if (checkpointRepository != null && checkpointPaths == null) {
                        residuals += "<checkpoint-artifacts-unreadable:$sessionId>"
                    }
                    artifactPaths.forEach { path ->
                        // 归属校验：工作区根/祖先/系统目录/专属仓库内文件一律不单独删。
                        // 跳过不等于删除成功：记残留保留登记，不能清登记假报成功。
                        if (!SessionArtifactGuard.isDeletableArtifact(path, owner?.workspacePath, root?.repoPath)) {
                            FileLogger.w(TAG, "跳过归属校验未通过的产物: $path")
                            residuals += path
                            return@forEach
                        }
                        runCatching {
                            val access = fileAccessProvider?.get()
                                ?: error("文件访问未就绪，产物未删除: $path")
                            // 只删普通文件；登记路径若已变成目录（用户后续放入内容）不递归删，记残留。
                            if (access.exists(path)) {
                                if (access.isFile(path)) {
                                    access.deleteRecursively(path)
                                    // deleteRecursively 无返回值：删后复查仍在即失败。
                                    if (access.exists(path)) error("产物删除后仍存在: $path")
                                } else {
                                    FileLogger.w(TAG, "产物已非普通文件，跳过删除: $path")
                                    residuals += path
                                }
                            }
                        }.onFailure { residuals += path }
                    }
                    if (residuals.isNotEmpty()) residualsBySession[sessionId] = residuals
                }
                if (root != null && root.parentId == null && root.repoOwnerSessionId == root.id) {
                    val repoDeleted = sessionRepoStore.delete(root.repoPath, root.repoOwnerSessionId)
                    val repoDir = root.repoPath?.let { java.io.File(it) }
                    if (!repoDeleted || (repoDir != null && repoDir.exists())) {
                        residualsBySession.getOrPut(id) { mutableListOf() } += root.repoPath.orEmpty()
                    }
                }
            }
            // 子会话先删、父会话最后删；消息/待办/检查点一并清，不留孤儿行
            // （此前只删消息+会话，todo/checkpoint 行永久残留）。
            allIds.filter { it != id }.asReversed().forEach { deleteSessionRows(it) }
            deleteSessionRows(id)
            // 删行期间最后派生的子会话（墓碑已挡住其落盘，正常不会出现）兜底再扫一轮。
            collectFamily(id).filter { it.id !in known }.forEach { orphan ->
                markDeleted(listOf(orphan.id))
                deleteSessionRows(orphan.id)
                known[orphan.id] = orphan
            }
            if (deleteRepo) {
                allIds.forEach { sessionId ->
                    val residuals = residualsBySession[sessionId]
                    if (residuals.isNullOrEmpty()) artifactStore?.clear(sessionId)
                    else FileLogger.w(TAG, "删除会话 $sessionId 后残留产物: ${residuals.joinToString()}")
                }
            }
            return known.keys.toList()
        } catch (t: Throwable) {
            // 删除未完成（取消/异常）且会话行仍在：撤销墓碑，避免活会话被
            // 永久封写（墓碑误伤）；已删掉的 id 保留墓碑防迟到复活。
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                val stillAlive = known.keys.filter { sessionId ->
                    runCatching { chatSessionRepository.getById(sessionId) }.getOrNull() != null
                }
                if (stillAlive.isNotEmpty()) deletedSessions.clear(stillAlive)
            }
            throw t
        }
    }

    /**
     * 删除单个会话的全部行：消息、待办、检查点快照/检查点、会话本身。
     * 子行删除失败绝不吞：此前 todo/checkpoint 失败只记日志照样删会话行
     * 并报成功，孤儿行永久残留且无从重试。现在全部子行都尝试删，任一
     * 失败就上抛且保留会话行（墓碑在 catch 里撤销），调用方能看到失败
     * 并重试；会话行还在，残留子行仍可追溯。
     */
    private suspend fun deleteSessionRows(sessionId: String) {
        val failures = mutableListOf<Throwable>()
        suspend fun attempt(label: String, block: suspend () -> Unit) {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "删除会话$label 失败: $sessionId", e)
                failures += e
            }
        }
        attempt("消息") { messageRepository.deleteBySession(sessionId) }
        attempt("待办") { todoRepository?.deleteBySession(sessionId) }
        attempt("检查点快照") { checkpointRepository?.deleteFileSnapshotsForSession(sessionId) }
        attempt("检查点") { checkpointRepository?.deleteCheckpointsForSession(sessionId) }
        if (failures.isNotEmpty()) {
            throw IllegalStateException(
                "删除会话子行失败（会话行保留可重试）: $sessionId",
                failures.first()
            )
        }
        chatSessionRepository.delete(sessionId)
    }

    /** 写入会话的仓库绑定；[repoPath] 为 null 表示解绑（不删除仓库文件），[ownedBySession] 标记是否为 App 为会话创建的专属目录。 */
    suspend fun updateRepoBinding(sessionId: String, repoPath: String?, ownedBySession: Boolean = false) {
        val clean = repoPath?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
        chatSessionRepository.updateRepoBinding(
            sessionId,
            clean,
            clean?.let { if (ownedBySession) sessionId else null }
        )
    }

    /**
     * 写入会话的附加绑定仓库列表（主仓库之外可同时绑多个）。
     * 自动去重、剔除与主仓库/工作区根相同的路径并封顶数量；不删除任何仓库文件。
     */
    suspend fun updateExtraRepoPaths(sessionId: String, paths: List<String>) {
        val session = getSessionById(sessionId)
        val clean = SessionRepoBindings.normalize(
            paths,
            primaryRepoPath = session?.repoPath,
            workspaceRoot = session?.workspacePath
        )
        chatSessionRepository.updateExtraRepoPaths(sessionId, SessionRepoBindings.encode(clean))
    }

    /** 观察单个会话（仓库绑定变化会即时推送）。 */
    fun observeSession(sessionId: String): Flow<ChatSession?> = chatSessionRepository.getByIdFlow(sessionId)

    /** 其他根会话中绑定同一仓库路径的数量（>0 表示共享仓库）。 */
    suspend fun countSessionsSharingRepo(repoPath: String, excludeSessionId: String): Int =
        chatSessionRepository.countByRepoPath(repoPath.trimEnd('/'), excludeSessionId)

    /** 删除某工作区下的全部会话（含子代理会话）及其消息，返回删除的会话数。 */
    suspend fun deleteSessionsByWorkspace(workspacePath: String): Int {
        val sessions = chatSessionRepository.getAllSessionsByWorkspaceOnce(workspacePath)
        if (sessions.isEmpty()) return 0
        val deleted = mutableSetOf<String>()
        sessions.filter { it.parentId == null }.forEach { root ->
            val ids = deleteSession(root.id, deleteRepo = false)
            deleted += ids
            ids.forEach { artifactStore?.clear(it) }
            cleanupOwnedRepo(root)
        }
        sessions.filter { it.id !in deleted }.forEach { orphan ->
            val ids = deleteSession(orphan.id, deleteRepo = false)
            deleted += ids
            ids.forEach { artifactStore?.clear(it) }
        }
        return sessions.size
    }

    private fun cleanupOwnedRepo(session: ChatSession) {
        if (session.parentId == null && session.repoOwnerSessionId == session.id) {
            sessionRepoStore.delete(session.repoPath, session.repoOwnerSessionId)
        }
    }

    suspend fun getFirstSessionOfWorkspace(workspacePath: String): ChatSession? {
        return chatSessionRepository.getRootSessionsByWorkspaceOnce(workspacePath).firstOrNull()
    }

    /** 工作区里最近更新的根会话（忽略置顶），供启动时进入最近会话。 */
    suspend fun getMostRecentSessionOfWorkspace(workspacePath: String): ChatSession? {
        return chatSessionRepository.getLatestRootSessionByWorkspace(workspacePath)
    }

    /** 工作区下可复用的空会话（从未发送过消息的根会话，取最近更新的一个），供「新建会话」直接切过去。 */
    suspend fun getEmptySessionOfWorkspace(workspacePath: String): ChatSession? {
        return chatSessionRepository.getEmptyRootSessionByWorkspace(workspacePath)
    }

    /** 回收工作区下多余的空会话（从未发送过消息），保留 [keepId]；保证列表最多一个空会话。 */
    suspend fun recycleEmptySessions(workspacePath: String, keepId: String? = null): Int {
        var count = 0
        chatSessionRepository.getRootSessionsByWorkspaceOnce(workspacePath).forEach { session ->
            if (session.id != keepId && !messageRepository.hasMessages(session.id)) {
                deleteSession(session.id, stopRunning = false)
                count++
            }
        }
        return count
    }

    /**
     * 创建子代理会话，继承父会话的 provider/model/reasoningEffort/workspacePath。
     * @param title 子会话标题（由 task 描述派生）
     * @param parentId 父会话 id
     * @param subagentType 子代理类型 id（自定义 agent 名，或默认通用子代理标识）
     * @param providerId 覆盖 provider；null 表示继承父会话
     * @param model 覆盖模型；null 表示继承父会话
     * @param reasoningEffort 覆盖思考强度；null 表示继承父会话
     * @param mode 覆盖运行模式；null 表示继承父会话（只能往更严的方向收，不能放大，见 [resolveChildMode]）
     */
    fun newSubSession(
        title: String,
        parentId: String,
        parent: ChatSession,
        subagentType: String,
        providerId: String? = null,
        model: String? = null,
        reasoningEffort: ReasoningEffort? = null,
        mode: AgentMode? = null
    ): ChatSession {
        val now = System.currentTimeMillis()
        return ChatSession(
            id = UUID.randomUUID().toString(),
            title = title,
            workspacePath = parent.workspacePath,
            workspaceRef = parent.workspaceRef,
            repoPath = parent.repoPath,
            repoOwnerSessionId = null,
            createdAt = now,
            updatedAt = now,
            // 默认继承父会话 mode：权限引擎按会话 mode 判定写拦截，默认 BUILD 会让 PLAN
            // 模式下派出的子代理绕过只读限制，反过来 AUTO 模式的子代理又会弹授权窗打扰用户。
            mode = resolveChildMode(mode, parent.mode),
            providerId = providerId ?: parent.providerId,
            model = model ?: parent.model,
            reasoningEffort = reasoningEffort ?: parent.reasoningEffort,
            parentId = parentId,
            subagentType = subagentType
        )
    }

    /**
     * 子会话实际生效的模式：默认继承父会话；自定义子代理的定义可覆盖，但只能更严、不能更宽。
     *
     * 若允许放大，PLAN 下派一个 `mode: build` 的子代理就能直接改文件——这正是业界把
     * 「子代理不继承父权限」列为安全漏洞的原因。
     */
    internal fun resolveChildMode(requested: AgentMode?, parent: AgentMode): AgentMode =
        (requested ?: parent).limitedBy(parent)

    suspend fun upsertSession(session: ChatSession) {
        if (isSessionDeleted(session.id)) {
            FileLogger.w(TAG, "拒绝复活已删除会话: ${session.id}")
            return
        }
        chatSessionRepository.upsert(session)
    }

    suspend fun updateTitle(sessionId: String, title: String) {
        chatSessionRepository.updateTitle(sessionId, title)
    }

    suspend fun updatePinned(sessionId: String, pinned: Boolean) {
        chatSessionRepository.updatePinned(sessionId, pinned)
    }

    suspend fun touch(sessionId: String, timestamp: Long) {
        chatSessionRepository.touch(sessionId, timestamp)
    }

    /** 当前选中会话 ID，由 UI 层同步；AI 工具调整默认会话配置时作为兜底目标。 */
    @Volatile var currentSessionId: String? = null

    suspend fun getSessionById(id: String): ChatSession? {
        return chatSessionRepository.getById(id)
    }

    suspend fun getSessionById(id: String, workspaceRef: WorkspaceRef): ChatSession? {
        return chatSessionRepository.getByIdAndWorkspaceRef(id, workspaceRef.backendInstanceId, workspaceRef.workspaceId)
    }

    suspend fun updateMode(sessionId: String, mode: String): AgentMode? {
        val newMode = AgentMode.entries.firstOrNull { it.name == mode } ?: return null
        return chatSessionRepository.changeMode(sessionId, newMode)
    }

    suspend fun changeProviderModel(sessionId: String, providerId: String, model: String): ChatSession? =
        chatSessionRepository.changeProviderModel(sessionId, providerId, model)

    suspend fun updateProviderModel(sessionId: String, providerId: String?, model: String?) {
        chatSessionRepository.updateProviderModel(sessionId, providerId, model)
    }

    suspend fun updateReasoningEffort(sessionId: String, effort: String) {
        chatSessionRepository.updateReasoningEffort(sessionId, effort)
    }

    suspend fun updateFastMode(sessionId: String, enabled: Boolean) {
        chatSessionRepository.updateFastMode(sessionId, enabled)
    }

    suspend fun updateWorkflow(id: String, workflowId: String?, workflowState: String? = null) {
        chatSessionRepository.updateWorkflow(id, workflowId, workflowState)
    }

    suspend fun updateWorkflowState(id: String, workflowState: String?) {
        chatSessionRepository.updateWorkflowState(id, workflowState)
    }

    /**
     * 设定/覆盖会话 goal：重置轮次计数，并记录当前累计 token 作为消耗基线，状态置 ACTIVE。
     * [goal] 为 null/空白则清除目标。
     */
    suspend fun setGoal(sessionId: String, goal: String?, startInputTokens: Int, startOutputTokens: Int) {
        val trimmed = goal?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmed == null) {
            chatSessionRepository.updateGoal(sessionId, null, null, 0, 0)
        } else {
            chatSessionRepository.updateGoal(sessionId, trimmed, GoalStatus.ACTIVE, startInputTokens, startOutputTokens)
        }
    }

    suspend fun updateGoalStatus(sessionId: String, status: GoalStatus?) {
        chatSessionRepository.updateGoalStatus(sessionId, status)
    }

    suspend fun incrementGoalTurn(sessionId: String) {
        chatSessionRepository.incrementGoalTurn(sessionId)
    }

    suspend fun isSessionEmpty(sessionId: String): Boolean {
        return !messageRepository.hasMessages(sessionId)
    }

    fun getAllStandardSessionsFlow(): Flow<List<ChatSession>> =
        chatSessionRepository.getAllStandardSessionsFlow()

    fun getAllSessionsByWorkspaces(workspacePaths: List<String>): Flow<List<ChatSession>> {
        val paths = workspacePaths.filter { it.isNotBlank() }.distinct()
        if (paths.isEmpty()) return flowOf(emptyList())
        return chatSessionRepository.getAllSessionsByWorkspaces(paths)
    }

    /**
     * 将指定的根会话（连同其子代理会话）迁移到 [targetWorkspacePath]。
     * 仅处理当前存在、属于根会话（`parentId == null`）且不在目标工作区的会话；不修改 `updatedAt`。
     * 若迁入了空会话，按目标工作区最多保留一个空会话的规则回收多余空会话（优先保留 [preferredEmptyId] 或首个迁入空会话）。
     * 传 [targetWorkspaceRef] 时一并写入目标 workspace 身份，并允许迁移已绑定其他 ref 的会话；
     * 此时空会话回收覆盖目标 ref 与同路径 legacy 记录（调用方需保证该路径在当前后端无歧义）。
     * 目标是离线 legacy 路径（[targetWorkspaceRef] 为 null）时，默认只迁移原本就是 legacy 的会话；
     * Settings 显式选择离线 bucket 时传 [allowBoundSessionsToLegacyTarget] = true，会把源会话（含子会话）清空 ref 后落到纯 path 目标。
     * 返回实际迁移的根会话列表（迁移前快照）。
     */
    suspend fun moveSessionsToWorkspace(
        sessionIds: Collection<String>,
        targetWorkspacePath: String,
        preferredEmptyId: String? = null,
        targetWorkspaceRef: WorkspaceRef? = null,
        allowBoundSessionsToLegacyTarget: Boolean = false
    ): List<ChatSession> {
        if (sessionIds.isEmpty() || targetWorkspacePath.isBlank()) return emptyList()
        val movable = sessionIds.distinct().mapNotNull { id ->
            val session = chatSessionRepository.getById(id) ?: return@mapNotNull null
            if (session.parentId != null) return@mapNotNull null
            when {
                targetWorkspaceRef != null -> session.takeUnless {
                    it.workspaceRef == targetWorkspaceRef && it.workspacePath == targetWorkspacePath
                }
                allowBoundSessionsToLegacyTarget -> session.takeUnless {
                    it.workspacePath == targetWorkspacePath
                }
                else -> session.takeIf {
                    it.workspaceRef == null && it.workspacePath != targetWorkspacePath
                }
            }
        }
        if (movable.isEmpty()) return emptyList()
        val movableIds = movable.map { it.id }
        when {
            targetWorkspaceRef != null -> chatSessionRepository.moveSessionsToWorkspaceRef(
                movableIds,
                targetWorkspacePath,
                targetWorkspaceRef.backendInstanceId,
                targetWorkspaceRef.workspaceId
            )
            allowBoundSessionsToLegacyTarget -> chatSessionRepository.moveSessionsToLegacyWorkspace(
                movableIds,
                targetWorkspacePath
            )
            else -> chatSessionRepository.moveSessionsToWorkspace(movableIds, targetWorkspacePath)
        }
        val movedEmptyIds = movable.filter { !messageRepository.hasMessages(it.id) }.map { it.id }
        if (movedEmptyIds.isNotEmpty()) {
            val keepEmpty = preferredEmptyId?.takeIf { it in movedEmptyIds } ?: movedEmptyIds.first()
            if (targetWorkspaceRef != null) {
                recycleEmptySessions(targetWorkspaceRef, targetWorkspacePath, keepId = keepEmpty)
            } else {
                recycleEmptySessions(targetWorkspacePath, keepId = keepEmpty)
            }
        }
        return movable
    }

    /** 回收目标工作区（ref + 同路径 legacy）的多余空根会话，保留 [keepId]。 */
    private suspend fun recycleEmptySessions(
        workspaceRef: WorkspaceRef,
        workspacePath: String,
        keepId: String?
    ): Int {
        var count = 0
        chatSessionRepository.getEmptyRootSessionsByWorkspaceRefOrLegacy(
            workspaceRef.backendInstanceId,
            workspaceRef.workspaceId,
            workspacePath
        ).forEach { session ->
            if (session.id != keepId) {
                deleteSession(session.id, stopRunning = false)
                count++
            }
        }
        return count
    }
}
