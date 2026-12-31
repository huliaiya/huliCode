package com.hulicode.di

import android.content.Context
import com.hulicode.core.net.addSensitiveRedirectProtection
import com.hulicode.core.net.applyTcpKeepAlive
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.hulicode.feature.agent.data.local.dao.AgentMessageDao
import com.hulicode.feature.agent.data.local.dao.ChatSessionDao
import com.hulicode.feature.agent.data.local.dao.CheckpointDao
import com.hulicode.feature.agent.data.local.dao.LlmCallRecordDao
import com.hulicode.feature.agent.data.local.dao.TodoItemDao
import com.hulicode.feature.backup.data.local.dao.BackupTargetDao
import com.hulicode.feature.settings.data.local.dao.AIProviderDao
import com.hulicode.feature.agent.data.local.database.AgentDatabase
import dagger.hilt.android.qualifiers.ApplicationContext
import com.hulicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.hulicode.feature.agent.data.remote.gemini.GeminiApi
import com.hulicode.feature.agent.data.remote.openai.ChatCompletionRequestConverterFactory
import com.hulicode.feature.agent.data.remote.openai.OpenAIApi
import com.hulicode.feature.execution.domain.CommandEngine
import com.hulicode.feature.execution.domain.DelegatingCommandEngine
import com.hulicode.feature.execution.domain.ExecutionBackendRegistry
import com.hulicode.feature.execution.domain.LinuxContainerEngine
import com.hulicode.feature.execution.domain.RemoteSshConnection
import com.hulicode.feature.execution.domain.RemoteSshEngine
import com.hulicode.feature.execution.domain.SharedPrefsSshHostKeyStore
import com.hulicode.feature.execution.domain.SharedPrefsSshLoginKeyStore
import com.hulicode.feature.execution.domain.SshHostKeyStore
import com.hulicode.feature.execution.domain.SshLoginKeyStore
import com.hulicode.feature.agent.domain.tool.file.ReadFileTool
import com.hulicode.feature.agent.domain.tool.file.SendFileTool
import com.hulicode.feature.agent.domain.tool.file.GenerateImageTool
import com.hulicode.feature.agent.domain.tool.file.ViewImageTool
import com.hulicode.feature.agent.domain.tool.file.WriteFileTool
import com.hulicode.feature.agent.domain.tool.editor.EditFileTool
import com.hulicode.feature.agent.domain.tool.container.ExecuteCommandTool
import com.hulicode.feature.agent.domain.tool.android.AndroidCliTool
import com.hulicode.feature.agent.domain.tool.container.TerminalSessionTool
import com.hulicode.feature.agent.domain.tool.explorer.ListFilesTool
import com.hulicode.feature.agent.domain.tool.explorer.SearchCodeTool
import com.hulicode.feature.agent.domain.tool.shizuku.ShizukuTool
import com.hulicode.feature.agent.domain.tool.phone.PhoneControlTool
import com.hulicode.feature.agent.domain.tool.phone.RootTool
import com.hulicode.feature.imbridge.runtime.ImBridgeSendTool
import com.hulicode.feature.imbridge.runtime.ImBridgeStatusTool
import com.hulicode.feature.agent.domain.tool.skill.LoadSkillTool
import com.hulicode.feature.agent.domain.tool.question.AskUserQuestionTool
import com.hulicode.feature.agent.domain.tool.todo.TodoTool
import com.hulicode.feature.agent.domain.tool.subagent.TaskTool
import com.hulicode.feature.agent.domain.tool.subagent.MessageParentTool
import com.hulicode.feature.agent.domain.subagent.SubAgentEventBus
import com.hulicode.feature.agent.domain.prompt.SystemPromptProvider
import com.hulicode.feature.agent.domain.workflow.AgentWorkflow
import com.hulicode.feature.agent.domain.tool.ToolRegistry
import com.hulicode.feature.terminal.domain.DelegatingTerminalSessionProvider
import com.hulicode.feature.terminal.domain.RemoteTerminalSessionManager
import com.hulicode.feature.terminal.domain.TerminalSessionManager
import com.hulicode.feature.execution.domain.TerminalSessionProvider
import com.hulicode.core.workspace.FileAccessProvider
import com.hulicode.feature.workspace.domain.DelegatingFileAccess
import com.hulicode.feature.workspace.domain.LocalFileAccess
import com.hulicode.feature.workspace.domain.RemoteSftpFileAccess
import com.hulicode.feature.workspace.domain.RemoteAgentConfigCache
import com.google.gson.Gson
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import javax.inject.Named
import javax.inject.Singleton

import com.hulicode.core.db.DatabaseBlockedException
import com.hulicode.core.db.DatabaseOpenGuard
import com.hulicode.core.db.MigrationLoader
import com.hulicode.core.db.PaidProviderRescue
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.notification.AgentEventInjector
import com.hulicode.feature.agent.domain.notification.AgentNotificationCenter
import com.hulicode.feature.agent.domain.notification.DefaultAgentEventInjector
import com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.hulicode.feature.agent.data.provider.BoundedProviderResponseInterceptor
import com.hulicode.feature.agent.domain.tool.mcp.ManageMcpTool
import com.hulicode.feature.agent.domain.tool.credential.GitHubRepoTool
import com.hulicode.feature.agent.domain.tool.credential.ManageCredentialsTool
import com.hulicode.feature.agent.domain.tool.memory.MemoryTool
import com.hulicode.feature.agent.domain.tool.mode.PlanModeTool
import com.hulicode.feature.agent.domain.tool.goal.GoalStatusTool
import com.hulicode.feature.agent.domain.tool.search.WebFetchTool
import com.hulicode.feature.agent.domain.tool.search.WebSearchTool
import com.hulicode.feature.agent.domain.tool.browser.BrowserTool
import com.hulicode.feature.settings.runtime.AppControlTool
import com.hulicode.feature.agent.domain.tool.remote.RemoteConnectionTool
import com.hulicode.feature.agent.domain.workflow.AgentModeTransitions
import com.hulicode.feature.agent.domain.workflow.LlmCallRecorder
import com.hulicode.feature.agent.domain.workflow.LlmRequestPipeline
import com.hulicode.feature.agent.domain.workflow.RunCompactor
import com.hulicode.feature.agent.domain.workflow.StatefulAgentWorkflow
import com.hulicode.feature.agent.domain.workflow.ToolCallPipeline
import com.hulicode.feature.agent.domain.workflow.WorkflowModelResolver
import com.hulicode.feature.workspace.data.local.dao.RemoteConnectionDao
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository

@Module
@InstallIn(SingletonComponent::class)
object AgentModule {

    @Provides
    @Singleton
    fun provideAgentDatabase(@ApplicationContext context: Context): AgentDatabase {
        // 绝不加 fallbackToDestructiveMigration（含 OnDowngrade 变体）：
        // 它会在降级/迁移缺失时静默 DROP 全部实体表重建空库，会话数据
        // 无声丢失。降级在下方打开前显式阻断并保留原库；升级迁移缺失
        // 走 DatabaseOpenGuard 分类（隔离保留原文件），都不静默删库。
        fun build(): AgentDatabase = Room.databaseBuilder(
            context,
            AgentDatabase::class.java,
            AgentDatabase.DATABASE_NAME
        ).addMigrations(*MigrationLoader.loadMigrations(context))
            .build()

        val dbFile = context.getDatabasePath(AgentDatabase.DATABASE_NAME)
        // 升级/降级前备份：先读 user_version；版本将变时先 wal_checkpoint 把
        // -wal 并入主文件，再原子备份，避免主文件/-wal 拷贝不一致（只读打开
        // 做不了 checkpoint，故版本变化时改读写打开；失败不阻断正常打开）。
        if (dbFile.isFile) {
            val currentVersion = runCatching {
                android.database.sqlite.SQLiteDatabase.openDatabase(
                    dbFile.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY
                ).use { it.version }
            }.getOrDefault(0)
            if (currentVersion > 0 && currentVersion != AgentDatabase.SCHEMA_VERSION) {
                var checkpointBusy = false
                runCatching {
                    android.database.sqlite.SQLiteDatabase.openDatabase(
                        dbFile.path, null,
                        android.database.sqlite.SQLiteDatabase.OPEN_READWRITE
                    ).use { db ->
                        db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { cursor ->
                            if (cursor.moveToFirst() && cursor.columnCount >= 3) {
                                checkpointBusy = !DatabaseOpenGuard.isCheckpointComplete(
                                    busy = cursor.getInt(0),
                                    logPages = cursor.getInt(1),
                                    checkpointedPages = cursor.getInt(2)
                                )
                            }
                        }
                    }
                }.onFailure {
                    // 打开/checkpoint 抛错可能是库已损坏：不阻断，后续打开
                    // 会分类处理（确定性损坏隔离重建），备份按现文件做。
                    FileLogger.w("AgentModule", "升级前 wal_checkpoint 失败，按现文件备份", it)
                }
                if (checkpointBusy) {
                    // busy = 还有读者占着 WAL，未并入的事务只在 -wal 里；
                    // 此时分开拷贝主文件与 -wal 会得到不一致的备份对。
                    // 阻断本次迁移（原库未动），下次启动重试 checkpoint。
                    throw DatabaseBlockedException(
                        "数据库升级前 wal_checkpoint 未完成（WAL 被占用），已阻断打开以免备份不一致（原库未动），请稍后重新打开应用重试"
                    )
                }
            }
            // 备份没备成绝不继续迁移：无备份升级一旦迁移失败数据无从回退。
            // 版本读不出来（currentVersion=0）同样先备份，不跳过。
            if (!DatabaseOpenGuard.backupBeforeVersionChange(
                    dbFile, currentVersion, AgentDatabase.SCHEMA_VERSION
                )
            ) {
                throw DatabaseBlockedException(
                    "数据库升级前备份失败，已阻断打开以免无备份迁移（原库未动），请确认存储空间充足后重新打开应用重试"
                )
            }
            if (currentVersion > AgentDatabase.SCHEMA_VERSION) {
                // 降级（装回旧版）：没有反向迁移，Room 打开必然抛
                // 「migration from 高 to 低 was required but not found」，
                // 若放行会被分类为确定性失败、隔离原库后空库重建——
                // 用户看到的是会话全没了。备份已在上面完成，此处在打开
                // 前阻断、原库一字不动，装回新版即可继续用原数据。
                // 代价是旧版进不去（上抛），但绝不拿会话数据换能打开。
                throw DatabaseBlockedException(
                    "数据库版本 v$currentVersion 高于本版支持的 " +
                        "v${AgentDatabase.SCHEMA_VERSION}（降级安装），" +
                        "已保留原库未做任何删除，请装回较新版本后即可继续使用原数据"
                )
            }
            // 已发布迁移 73/74 会误清 aiapi 付费条目的 Key（文件冻结不可改）：
            // 备份完成后、Room 触发迁移前快照付费行，76/78 号迁移恢复。
            // fail-closed 但不永久卡死：快照失败先阻断重试（原库未动）；
            // 库确定性损坏时隔离原库保留后空库重建（迁移本就跑不了，
            // 此前每启动都卡在救援阻断、永远进不去）；其他失败连续达
            // 上限后降级——升级前备份完整则跳过救援继续迁移（Key 在
            // 备份里），备份不完整则同样隔离保留重建。已在 74+ 的设备
            // 误清已发生、救不回，不阻断（decide 已按版本判定）。
            val rescue = PaidProviderRescue.snapshotBeforeFrozenCleanup(dbFile, currentVersion)
            val rescueFailed = rescue.outcome ==
                PaidProviderRescue.SnapshotOutcome.FAILED && currentVersion <= 73
            val failedAttempts = if (rescueFailed) {
                PaidProviderRescue.recordFailedAttempt(dbFile, currentVersion)
            } else {
                0
            }
            val backupLabel = if (currentVersion > 0) "v$currentVersion" else "unknown"
            val preUpgradeBackup = java.io.File(
                dbFile.parentFile,
                "${dbFile.name}.bak-$backupLabel-to-v${AgentDatabase.SCHEMA_VERSION}"
            )
            when (PaidProviderRescue.decide(
                currentVersion, rescue, failedAttempts,
                preUpgradeBackupComplete =
                    DatabaseOpenGuard.isBackupComplete(preUpgradeBackup)
            )) {
                PaidProviderRescue.Decision.PROCEED ->
                    PaidProviderRescue.clearFailedAttempts(dbFile)
                PaidProviderRescue.Decision.BLOCK_RETRY ->
                    throw DatabaseBlockedException(
                        "升级前付费供应商快照失败，已阻断打开以免迁移误清付费 Key" +
                            "（原库未动，第 $failedAttempts/" +
                            "${PaidProviderRescue.MAX_SNAPSHOT_ATTEMPTS} 次），" +
                            "请重新打开应用重试"
                    )
                PaidProviderRescue.Decision.SKIP_RESCUE_DEGRADED -> {
                    PaidProviderRescue.clearFailedAttempts(dbFile)
                    FileLogger.w(
                        "AgentModule",
                        "付费供应商快照连续失败 $failedAttempts 次，降级跳过救援继续迁移；" +
                            "付费 Key 可能被 73/74 清理，升级前备份 ${preUpgradeBackup.name} 保留可找回"
                    )
                }
                PaidProviderRescue.Decision.QUARANTINE_REBUILD -> {
                    val quarantined = DatabaseOpenGuard.quarantine(dbFile)
                    if (quarantined == null &&
                        (dbFile.exists() ||
                            java.io.File(dbFile.path + "-wal").exists() ||
                            java.io.File(dbFile.path + "-journal").exists() ||
                            java.io.File(dbFile.path + "-shm").exists())
                    ) {
                        throw DatabaseBlockedException(
                            "数据库已损坏且原库隔离失败，已阻断打开保留现场（原库未删），" +
                                "请保留数据并反馈"
                        )
                    }
                    PaidProviderRescue.clearFailedAttempts(dbFile)
                    FileLogger.e(
                        "AgentModule",
                        "付费供应商救援失败且库不可迁移（${rescue.failureKind}），" +
                            "原库已隔离保留到 ${quarantined?.name}，将以空库重建"
                    )
                }
            }
        }
        // 强制打开以在此处触发迁移。瞬时错误（磁盘满/锁/IO）绝不隔离重建：
        // 有限重试后上抛，原库完好保留，下次启动环境恢复即可自愈；只有确定性
        // 损坏/迁移失败才隔离原库（改名保留）后空库重建（审查 P0-12 + 二轮）。
        var lastFailure: Throwable? = null
        repeat(3) { attempt ->
            val database = build()
            try {
                database.openHelper.writableDatabase
                return database
            } catch (t: Throwable) {
                runCatching { database.close() }
                if (DatabaseOpenGuard.classify(t) ==
                    DatabaseOpenGuard.OpenFailure.TRANSIENT
                ) {
                    lastFailure = t
                    FileLogger.w("AgentModule", "数据库打开瞬时失败（第 ${attempt + 1} 次），保留原库重试", t)
                    if (attempt < 2) Thread.sleep(300L * (attempt + 1))
                } else {
                    FileLogger.e("AgentModule", "数据库打开/迁移确定性失败，隔离原库后重建", t)
                    val quarantined = DatabaseOpenGuard.quarantine(dbFile)
                    if (quarantined == null &&
                        (dbFile.exists() || java.io.File(dbFile.path + "-wal").exists() ||
                            java.io.File(dbFile.path + "-journal").exists() ||
                            java.io.File(dbFile.path + "-shm").exists())
                    ) {
                        // 原库或旧 -wal/-journal 没能移走：在坏文件/旧 WAL 上重建
                        // 只会每启动崩一轮或把旧事务回放进新库，上抛保留现场。
                        throw t
                    }
                    val rebuilt = build()
                    try {
                        rebuilt.openHelper.writableDatabase
                        return rebuilt
                    } catch (rebuildFailure: Throwable) {
                        // 重建再失败：清掉本次半成品空库，避免下次启动在半成品上
                        // 再隔离一份、无限崩循环；上抛重建失败供排查。
                        runCatching { rebuilt.close() }
                        DatabaseOpenGuard.discardPartialRebuild(dbFile)
                        FileLogger.e("AgentModule", "隔离后重建仍失败，已清理半成品空库", rebuildFailure)
                        throw rebuildFailure
                    }
                }
            }
        }
        throw lastFailure ?: IllegalStateException("数据库打开失败")
    }

    @Provides
    @Singleton
    fun provideCheckpointDao(database: AgentDatabase): CheckpointDao {
        return database.checkpointDao()
    }

    @Provides
    @Singleton
    fun provideAgentMessageDao(database: AgentDatabase): AgentMessageDao {
        return database.agentMessageDao()
    }

    @Provides
    @Singleton
    fun provideChatSessionDao(database: AgentDatabase): ChatSessionDao {
        return database.chatSessionDao()
    }

    @Provides
    @Singleton
    fun provideAIProviderDao(database: AgentDatabase): AIProviderDao {
        return database.aiProviderDao()
    }

    @Provides
    @Singleton
    fun provideRemoteConnectionDao(database: AgentDatabase): RemoteConnectionDao {
        return database.remoteConnectionDao()
    }

    @Provides
    @Singleton
    fun provideLlmCallRecordDao(database: AgentDatabase): LlmCallRecordDao {
        return database.llmCallRecordDao()
    }

    @Provides
    @Singleton
    fun provideTodoItemDao(database: AgentDatabase): TodoItemDao {
        return database.todoItemDao()
    }

    @Provides
    @Singleton
    fun provideBackupTargetDao(database: AgentDatabase): BackupTargetDao {
        return database.backupTargetDao()
    }

    @Provides
    @Singleton
    fun provideOkHttpClient(
        @ApplicationContext context: Context,
        pluginHttpHookInterceptor: dagger.Lazy<com.hulicode.feature.plugin.runtime.PluginHttpHookInterceptor>
    ): OkHttpClient {
        // 统一 UA 为 hulicode/<版本> (Android)；请求已带显式 UA（如用户自定义头）时不覆盖。
        // 版本号走 PackageManager（项目未开启 BuildConfig），dev 构建为 1.x.y-dev.N+hash 天然可溯源。
        val userAgent = runCatching {
            val name = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
            "hulicode/$name (Android)"
        }.getOrDefault("hulicode (Android)")
        val keepAliveConfigured: MutableSet<Connection> =
            java.util.Collections.newSetFromMap(java.util.WeakHashMap())
        // 流式 SSE 下读超时是「相邻数据块之间」的等待上限，设为 0（无限制），
        // 慢生成不会因块间隔超时被掐断；首字节前的卡死由上层 watchdog（RetryPolicy）兜底。
        return OkHttpClient.Builder()
            // 多子代理/桥接会话可能并发请求同一 Provider，提高默认 5/主机的并发上限避免请求排队。
            .dispatcher(
                okhttp3.Dispatcher().apply {
                    maxRequests = 64
                    maxRequestsPerHost = 16
                }
            )
            // 连接池显式放大：多子代理并发打同一主机时默认 5 条空闲连接会频繁重建 TLS。
            .connectionPool(okhttp3.ConnectionPool(16, 5, TimeUnit.MINUTES))
            // 显式 HTTP/2 优先：长流式请求多路复用同一连接，减少握手与 HOL 阻塞；
            // 不支持 h2 的中转自动回落 HTTP/1.1。
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .eventListenerFactory(EventListener.Factory { call ->
                object : EventListener() {
                    private val callId = Integer.toHexString(System.identityHashCode(call))
                    private val host = call.request().url.host
                    private var callStartNanos = 0L
                    private var connectStartNanos = 0L
                    private var connectMs: Long? = null
                    private var connectionId = "none"
                    private var protocol = "unknown"

                    /** 每次请求只在结束/失败时落一条；中间阶段仅记录状态，不落盘。 */
                    private fun logResult(stage: String, details: String = "") {
                        val totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - callStartNanos)
                        FileLogger.i(
                            "OkHttp",
                            "call=$callId host=$host connection=$connectionId protocol=$protocol " +
                                "stage=$stage totalMs=$totalMs" +
                                (connectMs?.let { " connectMs=$it" } ?: "") + details
                        )
                    }

                    override fun callStart(call: Call) {
                        callStartNanos = System.nanoTime()
                    }

                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        connectStartNanos = System.nanoTime()
                        connectMs = null
                        connectionId = "none"
                        protocol = "unknown"
                    }

                    override fun connectEnd(
                        call: Call,
                        inetSocketAddress: InetSocketAddress,
                        proxy: Proxy,
                        protocol: Protocol?
                    ) {
                        this.protocol = protocol?.toString() ?: "unknown"
                        connectMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - connectStartNanos)
                    }

                    override fun connectFailed(
                        call: Call,
                        inetSocketAddress: InetSocketAddress,
                        proxy: Proxy,
                        protocol: Protocol?,
                        ioe: IOException
                    ) {
                        this.protocol = protocol?.toString() ?: "unknown"
                        connectMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - connectStartNanos)
                    }

                    override fun connectionAcquired(call: Call, connection: Connection) {
                        connectionId = Integer.toHexString(System.identityHashCode(connection))
                        protocol = connection.protocol().toString()
                        // 长连接在后台空闲时会被 NAT/路由器回收，缩短 keepalive 探测间隔以维持映射。
                        // 同一连接被复用时不必重复 setsockopt。
                        synchronized(keepAliveConfigured) {
                            if (keepAliveConfigured.add(connection)) {
                                connection.socket().applyTcpKeepAlive()
                            }
                        }
                    }

                    override fun callFailed(call: Call, ioe: IOException) {
                        logResult("callFailed", " exception=${ioe.javaClass.name}")
                    }

                    override fun callEnd(call: Call) {
                        logResult("callEnd")
                    }
                }
            })
            .addInterceptor { chain ->
                val request = chain.request()
                val finalRequest = if (request.header("User-Agent") != null) {
                    request
                } else {
                    request.newBuilder().header("User-Agent", userAgent).build()
                }
                chain.proceed(finalRequest)
            }
            .addInterceptor { chain -> pluginHttpHookInterceptor.get().intercept(chain) }
            .proxyAuthenticator(com.hulicode.core.net.AppProxy.okHttpAuthenticator)
            .addSensitiveRedirectProtection()
            .build()
    }

    @Provides
    @Singleton
    @Named("OpenAIResponsesWebSocket")
    fun provideOpenAIResponsesWebSocketClient(client: OkHttpClient): OkHttpClient =
        client.newBuilder()
            .proxyAuthenticator(com.hulicode.core.net.AppProxy.okHttpAuthenticator)
            .build()

    /**
     * Provider 专用客户端：响应体总量有界（见 BoundedProviderResponseInterceptor）。
     * 非流式整包缓冲与错误体读取都在此约束内，异常上游不能靠超大响应撑爆堆；
     * 共享 client 的其他用途（MCP/插件等）不受影响。
     */
    private fun boundedProviderClient(client: OkHttpClient): OkHttpClient =
        client.newBuilder().addInterceptor(BoundedProviderResponseInterceptor()).build()

    @Provides
    @Singleton
    @Named("OpenAI")
    fun provideOpenAIRetrofit(
        client: OkHttpClient,
        @ApplicationContext context: Context
    ): Retrofit {
        // 两个工厂共用同一默认 Gson，保证 Chat Completions 的 JSON 线格式与原先完全一致。
        val gson = Gson()
        return Retrofit.Builder()
            .baseUrl("https://api.openai.com/")
            .client(boundedProviderClient(client))
            .addConverterFactory(ChatCompletionRequestConverterFactory.create(gson, context))
            .addConverterFactory(GsonConverterFactory.create(gson))
            .build()
    }

    @Provides
    @Singleton
    @Named("Anthropic")
    fun provideAnthropicRetrofit(client: OkHttpClient): Retrofit {
        return Retrofit.Builder()
            .baseUrl("https://api.anthropic.com/")
            .client(boundedProviderClient(client))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
    }

    @Provides
    @Singleton
    fun provideOpenAIApi(@Named("OpenAI") retrofit: Retrofit): OpenAIApi {
        return retrofit.create(OpenAIApi::class.java)
    }

    @Provides
    @Singleton
    fun provideAnthropicApi(@Named("Anthropic") retrofit: Retrofit): AnthropicApi {
        return retrofit.create(AnthropicApi::class.java)
    }

    @Provides
    @Singleton
    @Named("Gemini")
    fun provideGeminiRetrofit(client: OkHttpClient): Retrofit {
        return Retrofit.Builder()
            .baseUrl("https://generativelanguage.googleapis.com/")
            .client(boundedProviderClient(client))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
    }

    @Provides
    @Singleton
    fun provideGeminiApi(@Named("Gemini") retrofit: Retrofit): GeminiApi {
        return retrofit.create(GeminiApi::class.java)
    }

    @Provides
    @Singleton
    fun provideCommandEngine(delegate: DelegatingCommandEngine): CommandEngine = delegate

    @Provides
    @Singleton
    fun provideFileAccess(delegate: DelegatingFileAccess): FileAccessProvider = delegate

    @Provides
    @Singleton
    fun provideTerminalSessionProvider(delegate: DelegatingTerminalSessionProvider): TerminalSessionProvider = delegate

    @Provides
    @Singleton
    fun provideDelegatingTerminalSessionProvider(
        executionBackendRegistry: ExecutionBackendRegistry,
        local: TerminalSessionManager
    ): DelegatingTerminalSessionProvider =
        DelegatingTerminalSessionProvider(executionBackendRegistry, local)

    @Provides
    @Singleton
    fun provideRemoteSftpFileAccess(
        connection: RemoteSshConnection,
        workspaceRepository: WorkspaceRepository,
        agentConfigCache: RemoteAgentConfigCache
    ): RemoteSftpFileAccess = RemoteSftpFileAccess(connection, workspaceRepository, agentConfigCache)

    @Provides
    @Singleton
    fun provideSshHostKeyStore(impl: SharedPrefsSshHostKeyStore): SshHostKeyStore = impl

    @Provides
    @Singleton
    fun provideSshLoginKeyStore(impl: SharedPrefsSshLoginKeyStore): SshLoginKeyStore = impl

    @Provides
    @Singleton
    fun provideToolRegistry(
        readFileTool: ReadFileTool,
        sendFileTool: SendFileTool,
        viewImageTool: ViewImageTool,
        writeFileTool: WriteFileTool,
        editFileTool: EditFileTool,
        generateImageTool: GenerateImageTool,
        executeCommandTool: ExecuteCommandTool,
        androidCliTool: AndroidCliTool,
        shizukuTool: ShizukuTool,
        rootTool: RootTool,
        phoneControlTool: PhoneControlTool,
        imBridgeStatusTool: ImBridgeStatusTool,
        imBridgeSendTool: ImBridgeSendTool,
        terminalSessionTool: TerminalSessionTool,
        listFilesTool: ListFilesTool,
        searchCodeTool: SearchCodeTool,
        loadSkillTool: LoadSkillTool,
        askUserQuestionTool: AskUserQuestionTool,
        manageMcpTool: ManageMcpTool,
        manageCredentialsTool: ManageCredentialsTool,
        gitHubRepoTool: GitHubRepoTool,
        webSearchTool: WebSearchTool,
        webFetchTool: WebFetchTool,
        planModeTool: PlanModeTool,
        goalStatusTool: GoalStatusTool,
        todoTool: TodoTool,
        memoryTool: MemoryTool,
        taskTool: TaskTool,
        messageParentTool: MessageParentTool,
        browserTool: BrowserTool,
        appControlTool: AppControlTool,
        remoteConnectionTool: RemoteConnectionTool
    ): ToolRegistry {
        return ToolRegistry().apply {
            register("readFile", readFileTool)
            register("sendFile", sendFileTool)
            register("viewImage", viewImageTool)
            register("writeFile", writeFileTool)
            register("editFile", editFileTool)
            register("generateImage", generateImageTool)
            register("Bash", executeCommandTool)
            register("androidCli", androidCliTool)
            register("Shizuku", shizukuTool)
            register("Root", rootTool)
            register("PhoneControl", phoneControlTool)
            register("ImBridgeStatus", imBridgeStatusTool)
            register("ImBridgeSend", imBridgeSendTool)
            register("terminal", terminalSessionTool)
            register("list", listFilesTool)
            register("search", searchCodeTool)
            register("loadSkill", loadSkillTool)
            register("askUserQuestion", askUserQuestionTool)
            register("manageMcp", manageMcpTool)
            register("manageCredentials", manageCredentialsTool)
            register("githubRepo", gitHubRepoTool)
            register("websearch", webSearchTool)
            register("webfetch", webFetchTool)
            register("planMode", planModeTool)
            register("goalStatus", goalStatusTool)
            register("todo", todoTool)
            register("memory", memoryTool)
            register("task", taskTool)
            register("messageParent", messageParentTool)
            register("browser", browserTool)
            register("appControl", appControlTool)
            register("remoteConnection", remoteConnectionTool)
        }
    }

    @Provides
    @Singleton
    fun provideAgentEventInjector(): AgentEventInjector = DefaultAgentEventInjector()

    @Provides
    @Singleton
    fun provideAgentWorkflow(
        promptProvider: SystemPromptProvider,
        modelResolver: WorkflowModelResolver,
        runCompactor: RunCompactor,
        llmRequestPipeline: LlmRequestPipeline,
        toolCallPipeline: ToolCallPipeline,
        modeTransitions: AgentModeTransitions,
        messagePersistenceUseCase: MessagePersistenceUseCase,
        agentNotificationCenter: AgentNotificationCenter,
        interjectionQueue: com.hulicode.feature.agent.domain.notification.InterjectionQueue,
        callRecorder: LlmCallRecorder,
        pluginHookDispatcher: com.hulicode.feature.agent.domain.hook.AgentHookDispatcher
    ): AgentWorkflow {
        return StatefulAgentWorkflow(
            promptProvider,
            modelResolver,
            runCompactor,
            llmRequestPipeline,
            toolCallPipeline,
            modeTransitions,
            messagePersistenceUseCase,
            agentNotificationCenter,
            interjectionQueue,
            pluginHookDispatcher,
            callRecorder
        )
    }
}
