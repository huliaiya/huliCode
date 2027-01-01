package com.hulicode.feature.plugin.runtime

import com.hulicode.feature.agent.domain.session.external.ExternalAttachmentChunk
import com.hulicode.feature.agent.domain.session.external.ExternalSessionException
import com.hulicode.feature.agent.domain.session.external.ExternalSessionGroup
import com.hulicode.feature.agent.domain.session.external.ExternalSessionMessage
import com.hulicode.feature.agent.domain.session.external.ExternalSessionPage
import com.hulicode.feature.agent.domain.session.external.ExternalSessionPort
import com.hulicode.feature.agent.domain.session.external.ExternalSessionSourceInfo
import com.hulicode.feature.agent.domain.session.external.ExternalSessionSummary
import com.hulicode.feature.agent.domain.session.external.ExternalSessionWatch
import com.hulicode.feature.agent.domain.session.external.ExternalSessionWatchEvent
import com.hulicode.feature.agent.domain.session.external.PendingExternalQuestion
import com.hulicode.feature.agent.domain.tool.question.UserQuestionAnswer
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.plugin.domain.PluginHostException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonElement

/**
 * 把 agent 侧的 [ExternalSessionPort] / [ExternalSessionWatch] 委托给插件运行时的会话服务、
 * 状态仓库与问答服务；JSON-RPC 调用、watch 协议帧与退避策略留在这里，插件错误统一映射为
 * [ExternalSessionException]。
 */
@Singleton
class ExternalSessionPortAdapter @Inject constructor(
    private val service: ExternalSessionService,
    private val store: ExternalSessionStore,
    private val questions: ExternalSessionQuestionService
) : ExternalSessionPort, ExternalSessionWatch {

    override val groups: StateFlow<List<ExternalSessionGroup>> = store.groups

    override val thinking: StateFlow<Map<String, String>> = store.thinking

    override val pendingQuestions: StateFlow<List<PendingExternalQuestion>> = questions.pendingQuestions

    override val maxFailuresWithoutProgress: Int = ExternalSessionWatchRetry.MAX_FAILURES_WITHOUT_PROGRESS

    override fun syncDeclaredSources() {
        runCatching { service.syncDeclaredSources() }
            .onFailure { FileLogger.w(TAG, "同步外部会话来源失败", it) }
    }

    override suspend fun requestRefresh(sourceKey: String?) {
        mappingPluginErrors { service.requestRefresh(sourceKey) }
    }

    override suspend fun readMessages(
        sourceKey: String,
        sessionId: String,
        cursor: JsonElement?,
        maxMessages: Int
    ): ExternalSessionPage = mappingPluginErrors {
        service.readMessages(
            sourceKey = sourceKey,
            sessionId = sessionId,
            cursor = cursor,
            maxMessages = maxMessages
        )
    }

    override fun supportsAttachmentRead(sourceKey: String): Boolean =
        runCatching { service.supportsAttachmentRead(sourceKey) }
            .onFailure { FileLogger.w(TAG, "读取外部附件支持状态失败: $sourceKey", it) }
            .getOrDefault(false)

    override suspend fun readAttachment(
        sourceKey: String,
        sessionId: String,
        messageId: String,
        attachmentId: String,
        offset: Long,
        maxBytes: Int
    ): ExternalAttachmentChunk = mappingPluginErrors {
        service.readAttachment(
            sourceKey = sourceKey,
            sessionId = sessionId,
            messageId = messageId,
            attachmentId = attachmentId,
            offset = offset,
            maxBytes = maxBytes
        )
    }

    override suspend fun deleteSession(sourceKey: String, sessionId: String): Boolean =
        mappingPluginErrors { service.deleteSession(sourceKey, sessionId) }

    override suspend fun renameSession(
        sourceKey: String,
        sessionId: String,
        title: String
    ): ExternalSessionSummary? = mappingPluginErrors { service.renameSession(sourceKey, sessionId, title) }

    override suspend fun pinSession(
        sourceKey: String,
        sessionId: String,
        pinned: Boolean
    ): ExternalSessionSummary? = mappingPluginErrors { service.pinSession(sourceKey, sessionId, pinned) }

    override fun findSession(compositeId: String): ExternalSessionSummary? =
        runCatching { store.findSession(compositeId) }
            .onFailure { FileLogger.w(TAG, "查找外部会话失败", it) }
            .getOrNull()

    override fun findSource(sourceKey: String): ExternalSessionSourceInfo? =
        runCatching {
            store.findSource(sourceKey)?.let { source ->
                ExternalSessionSourceInfo(
                    pluginId = source.pluginId,
                    readAttachmentSupported = !source.handlers.readAttachment.isNullOrBlank(),
                    watchMessagesSupported = !source.handlers.watchMessages.isNullOrBlank()
                )
            }
        }.onFailure { FileLogger.w(TAG, "查找外部会话来源失败: $sourceKey", it) }
            .getOrNull()

    override fun updateSummary(
        sourceKey: String,
        sessionId: String,
        transform: (ExternalSessionSummary) -> ExternalSessionSummary
    ) {
        runCatching { store.updateSummary(sourceKey, sessionId, transform) }
            .onFailure { FileLogger.w(TAG, "更新外部会话摘要失败: $sourceKey", it) }
    }

    override fun clearThinking(sessionId: String) {
        runCatching { store.clearThinking(sessionId) }
            .onFailure { FileLogger.w(TAG, "清除外部会话思考状态失败", it) }
    }

    override fun resolveQuestion(
        pendingId: String,
        selectedSessionId: String,
        answer: UserQuestionAnswer
    ): Boolean = runCatching { questions.resolve(pendingId, selectedSessionId, answer) }
        .onFailure { FileLogger.w(TAG, "回答外部会话问题失败", it) }
        .getOrDefault(false)

    override fun watchMessages(
        sourceKey: String,
        sessionId: String,
        afterCursor: JsonElement?
    ): Flow<ExternalSessionWatchEvent> = flow {
        mappingPluginErrors { emitAll(service.watchMessages(sourceKey, sessionId, afterCursor)) }
    }

    override fun registerWatchAttachments(
        sourceKey: String,
        sessionId: String,
        messages: List<ExternalSessionMessage>
    ) {
        runCatching { service.registerWatchAttachments(sourceKey, sessionId, messages) }
            .onFailure { FileLogger.w(TAG, "登记外部会话订阅附件失败: $sourceKey", it) }
    }

    private companion object {
        const val TAG = "ExternalSessionPort"
    }

    /** 适配器抛出的 [ExternalSessionException] 先还原为插件异常再判断，保证错误码语义不变。 */
    override fun shouldFallBackToHistory(error: Throwable): Boolean =
        ExternalSessionWatchProtocol.shouldFallBackToHistory(
            (error as? ExternalSessionException)?.cause ?: error
        )

    override fun backoffMs(failures: Int): Long = ExternalSessionWatchRetry.backoffMs(failures)
}

/** 把插件宿主/进程及其它 Throwable 映射为 agent 侧 [ExternalSessionException]；取消原样抛出。 */
private inline fun <T> mappingPluginErrors(block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: ExternalSessionException) {
    throw e
} catch (e: PluginHostException) {
    throw ExternalSessionException(e.code, e.message, e)
} catch (e: PluginProcessException) {
    throw ExternalSessionException(e.code, e.message, e)
} catch (e: Throwable) {
    FileLogger.w("ExternalSessionPort", "外部会话调用失败", e)
    throw ExternalSessionException("PLUGIN_ERROR", e.message ?: e.javaClass.simpleName, e)
}
