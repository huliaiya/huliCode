package com.hulicode.feature.workspace.domain.repository

import com.hulicode.core.util.AppCoroutineExceptionHandler

import androidx.room.withTransaction
import com.hulicode.core.security.HostPrivateDir
import com.hulicode.core.security.KeystoreCipher
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.workspace.watch.FileChangeHub
import com.hulicode.feature.workspace.watch.WatchFilter
import com.hulicode.feature.agent.data.local.database.AgentDatabase
import com.hulicode.feature.execution.domain.ContainerInstaller
import com.hulicode.feature.execution.domain.SshHostKeyStore
import com.hulicode.feature.execution.domain.SshHostKeyVerifier
import com.hulicode.feature.execution.domain.SshLoginKeyStore
import com.hulicode.feature.execution.domain.SshPrivateKeyStore
import com.hulicode.feature.execution.domain.friendlySshError
import com.hulicode.feature.workspace.data.local.dao.RemoteConnectionDao
import com.hulicode.feature.workspace.data.local.entity.RemoteConnectionEntity
import com.hulicode.feature.workspace.data.local.entity.RemoteMountEntity
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
import com.hulicode.feature.workspace.domain.model.RemoteConnection
import com.hulicode.feature.workspace.domain.model.RemoteMount
import com.hulicode.feature.workspace.domain.model.RemoteProtocol
import com.hulicode.feature.workspace.domain.model.SyncConnectionState
import com.hulicode.feature.execution.domain.RemoteAuth
import com.hulicode.feature.workspace.domain.remote.RemoteSyncClient
import com.hulicode.feature.workspace.domain.remote.SyncEngine
import com.hulicode.feature.workspace.domain.remote.SyncIndexStore
import com.hulicode.feature.workspace.domain.remote.ftp.FtpPlaintextConfirmationRequiredException
import com.hulicode.feature.workspace.domain.remote.ftp.FtpPlaintextConfirmationStore
import com.hulicode.feature.workspace.domain.remote.ftp.FtpSyncClient
import com.hulicode.feature.workspace.domain.remote.sftp.SftpSyncClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RemoteRepository @Inject constructor(
    private val dao: RemoteConnectionDao,
    private val syncSettings: com.hulicode.feature.settings.data.repository.SyncSettingsRepository,
    private val workspaceRepository: WorkspaceRepository,
    private val hostKeyStore: SshHostKeyStore,
    private val hostKeyVerifier: SshHostKeyVerifier,
    private val privateKeyStore: SshPrivateKeyStore,
    private val loginKeyStore: SshLoginKeyStore,
    private val fileChangeHub: FileChangeHub,
    private val containerInstaller: ContainerInstaller,
    private val agentDatabase: AgentDatabase
) {
    /** 每个挂载的同步指纹索引，用于跳过未变文件；落在 app 私有的 `hulicode/sync-index/` 下。 */
    private val syncIndexStore = SyncIndexStore(File(containerInstaller.hulicodeDir, "sync-index"))
    /**
     * 局域网 FTP 明文降级的用户确认记录（按 host:port+账号，带有效期可撤销）。
     * 真源在宿主私有目录 host-private（容器不可写）；旧版放在容器绑定
     * 目录 hulicode/ 下，容器内代码可预写 host:port 跳过确认，故旧文件
     * 一律不采信、不迁移，直接删除，用户需重新确认一次。
     */
    private val ftpPlaintextStore = FtpPlaintextConfirmationStore(
        File(HostPrivateDir.fromBoundDir(containerInstaller.hulicodeDir), "ftp-plaintext-confirmed")
            .also {
                runCatching {
                    val legacy = File(containerInstaller.hulicodeDir, "ftp-plaintext-confirmed")
                    if (legacy.exists() || java.nio.file.Files.isSymbolicLink(legacy.toPath())) {
                        legacy.delete()
                    }
                    val legacyTmp = File(containerInstaller.hulicodeDir, "ftp-plaintext-confirmed.tmp")
                    if (legacyTmp.exists() || java.nio.file.Files.isSymbolicLink(legacyTmp.toPath())) {
                        legacyTmp.delete()
                    }
                }
            }
    )

    private fun ftpClientFor(host: String, port: Int, username: String): FtpSyncClient =
        FtpSyncClient(
            allowPlaintextLan = ftpPlaintextStore.isConfirmed(host, port, username)
        )

    /** 保存用户对局域网 FTP 明文连接的明确确认（有效期内同 host:port+账号 放行）。 */
    fun confirmFtpPlaintext(host: String, port: Int, username: String) {
        ftpPlaintextStore.confirm(host, port, username)
    }

    /** 撤销局域网 FTP 明文确认；之后同 host:port+账号 需重新确认。 */
    fun revokeFtpPlaintext(host: String, port: Int, username: String) {
        ftpPlaintextStore.revoke(host, port, username)
    }

    /** 未到期的 FTP 明文确认条目，供连接编辑页显示撤销入口。 */
    fun ftpPlaintextConfirmations() = ftpPlaintextStore.confirmations()

    private val activeEngines = ConcurrentHashMap<String, SyncEngine>()
    private val connectionLock = Any()
    private val connectionAttempts = mutableMapOf<String, Any>()
    private val activeEngineIds = MutableStateFlow<Set<String>>(emptySet())

    /** 各挂载的实时连接健康度，由 SyncEngine.connectionState 回写。 */
    private val mountStates = MutableStateFlow<Map<String, SyncConnectionState>>(emptyMap())
    private val stateJobs = ConcurrentHashMap<String, Job>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
    /** 每个挂载的自动连接重试协程，切换工作区/手动断开时取消。 */
    private val autoConnectJobs = ConcurrentHashMap<String, Job>()

    /** 每个挂载的本地文件变更订阅协程，断开挂载时取消。 */
    private val watchJobs = ConcurrentHashMap<String, Job>()

    init {
        // 跟随当前工作区：App 启动（工作区就绪）与切换工作区时，自动断开非当前工作区的挂载、
        // 连接当前工作区里勾了「应用启动时自动连接」的挂载（失败退避重试直到成功）。
        scope.launch {
            workspaceRepository.current.collect { workspace ->
                syncMountsToWorkspace(workspace?.path)
            }
        }
    }

    /** 把激活挂载集合对齐到当前工作区。 */
    private suspend fun syncMountsToWorkspace(workspacePath: String?) {
        val mounts = dao.getAllMountsOnce()
        // 1. 断开不属于当前工作区的激活挂载（含手动连接的，保证切换后只同步当前工作区）
        val trackedIds = synchronized(connectionLock) {
            activeEngineIds.value + autoConnectJobs.keys + connectionAttempts.keys
        }
        trackedIds
            .filter { activeId ->
                workspacePath == null || mounts.firstOrNull { it.id == activeId }?.let { !belongsTo(it, workspacePath) } ?: true
            }
            .forEach { disconnectMount(it) }
        // 2. 自动连接当前工作区里勾了 autoConnect 的挂载
        if (workspacePath == null || workspaceRepository.current.value?.path != workspacePath) return
        mounts.filter { it.autoConnect && belongsTo(it, workspacePath) && it.id !in activeEngineIds.value }
            .forEach { connectMountWithRetry(it.id, workspacePath) }
    }

    private fun belongsTo(mount: RemoteMountEntity, workspacePath: String): Boolean =
        mount.localMountPath == workspacePath || mount.localMountPath.startsWith("$workspacePath/")

    /** 带退避重试的自动连接：直到成功，或挂载不再属于当前工作区/被手动断开。 */
    private fun connectMountWithRetry(mountId: String, workspacePath: String) {
        autoConnectJobs[mountId]?.cancel()
        autoConnectJobs[mountId] = scope.launch {
            var backoffMs = 30_000L
            while (isActive) {
                val mount = dao.getMountById(mountId) ?: break
                if (workspaceRepository.current.value?.path != workspacePath || !belongsTo(mount, workspacePath)) break
                if (mountId in activeEngineIds.value) break
                val result = connectMount(mountId)
                if (result.isSuccess) break
                FileLogger.w(TAG, "自动连接挂载 ${mount.localMountPath} 失败: ${result.exceptionOrNull()?.message}，${backoffMs / 1000}s 后重试")
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(5 * 60_000L)
            }
        }
    }

    private companion object {
        const val TAG = "RemoteRepository"
    }

    fun getConnections(): Flow<List<RemoteConnection>> = dao.getAllConnections().map { list ->
        list.map { it.toDomainModel() }
    }.flowOn(Dispatchers.IO)
    
    fun getMounts(): Flow<List<RemoteMount>> = combine(
        dao.getAllMounts(),
        activeEngineIds,
        mountStates
    ) { list, activeIds, states ->
        list.map { mountEntity ->
            val connEntity = dao.getConnectionById(mountEntity.connectionId)
            mountEntity.toDomainModel(connEntity?.toDomainModel()).copy(
                isActive = activeIds.contains(mountEntity.id),
                connectionState = states[mountEntity.id]
            )
        }
    }.flowOn(Dispatchers.IO)

    suspend fun addConnection(conn: RemoteConnection, auth: RemoteAuth) = withContext(Dispatchers.IO) {
        val authType = when (auth) {
            is RemoteAuth.Password -> "PASSWORD"
            is RemoteAuth.PrivateKey -> "PRIVATE_KEY"
            is RemoteAuth.None -> "NONE"
        }
        val authData = when (auth) {
            is RemoteAuth.Password -> auth.password
            is RemoteAuth.PrivateKey -> auth.privateKeyPath
            is RemoteAuth.None -> auth.token
        }
        val passphrase = if (auth is RemoteAuth.PrivateKey) auth.passphrase else null
        // 编辑（updateConnection 复用本方法）时保留原创建时间与排序位置，避免刷新列表顺序
        val existing = dao.getConnectionById(conn.id)
        // FTP 连接改址/改端口/改账号/改协议时撤销旧明文确认，
        // 避免旧确认被新目标/新账号复用。
        if (existing != null && existing.protocol == RemoteProtocol.FTP &&
            (existing.host != conn.host || existing.port != conn.port ||
                existing.username != conn.username ||
                conn.protocol != RemoteProtocol.FTP)
        ) {
            ftpPlaintextStore.revoke(existing.host, existing.port, existing.username)
        }
        val entity = RemoteConnectionEntity(
            id = conn.id,
            name = conn.name,
            protocol = conn.protocol,
            host = conn.host,
            port = conn.port,
            username = conn.username,
            authType = authType,
            authData = if (authType == "PASSWORD" || authType == "NONE") KeystoreCipher.encryptString(authData) else authData,
            // 口令以密钥条目为准。这里只在密钥口令有值时镜像到连接；密钥未设置口令时保留连接上的
            // 存量口令（升级前用户在连接里填的），避免编辑连接把它抹掉。
            passphrase = passphrase?.let { KeystoreCipher.encryptString(it) }
                ?: existing?.takeIf { authType == "PRIVATE_KEY" }?.passphrase,
            createdAt = existing?.createdAt ?: System.currentTimeMillis(),
            // 排序值以数据库当前值为准（重排异步落库，UI 传入的快照可能陈旧）；新建取最大排序 +1。
            sortOrder = existing?.sortOrder ?: (dao.getMaxSortOrder() + 1)
        )
        dao.insertConnection(entity)
    }

    /**
     * 按传入顺序重排连接配置。只写 id + sort_order 两列，
     * 避免整行 REPLACE 覆盖并发修改的其它字段（如 authData/passphrase）。
     */
    suspend fun reorderConnections(connections: List<RemoteConnection>) {
        FileLogger.d(TAG, "重排连接配置 共 ${connections.size} 个")
        agentDatabase.withTransaction {
            connections.forEachIndexed { index, conn -> dao.updateSortOrder(conn.id, index) }
        }
    }

    suspend fun updateConnection(conn: RemoteConnection, auth: RemoteAuth) {
        // Will overwrite existing connection ID
        addConnection(conn, auth)
    }

    suspend fun deleteConnection(id: String) {
        val entity = dao.getConnectionById(id)
        if (entity != null) {
            // 关联挂载在 DB 里会级联删除，但需先断开内存中的同步引擎；只断该连接下的挂载，
            // 不能遍历所有 activeEngines（那会连带断开其它连接，且在遍历时修改 map）。
            dao.getMountsByConnectionId(id).first().forEach { disconnectMount(it.id) }
            // 删除 FTP 连接即撤销其明文确认（编辑页另有显式撤销入口）。
            if (entity.protocol == RemoteProtocol.FTP) {
                ftpPlaintextStore.revoke(entity.host, entity.port, entity.username)
            }
            dao.deleteConnection(entity)
        }
    }

    suspend fun addMount(mount: RemoteMount) {
        dao.insertMount(RemoteMountEntity(
            id = mount.id,
            connectionId = mount.connectionId,
            remotePath = mount.remotePath,
            localMountPath = mount.localMountPath,
            autoConnect = mount.autoConnect,
            createdAt = System.currentTimeMillis()
        ))
    }
    
    suspend fun updateMount(mount: RemoteMount) {
        dao.updateMount(RemoteMountEntity(
            id = mount.id,
            connectionId = mount.connectionId,
            remotePath = mount.remotePath,
            localMountPath = mount.localMountPath,
            autoConnect = mount.autoConnect
        ))
        // 本地挂载路径可能变化，旧索引的 key 不再对应，清掉让下次上传重新建立
        syncIndexStore.clear(mount.id)
    }
    
    suspend fun deleteMount(mountId: String) {
        disconnectMount(mountId)
        val entity = dao.getMountById(mountId)
        if (entity != null) {
            dao.deleteMount(entity)
        }
    }

    suspend fun connectMount(mountId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val attempt = Any()
        val workspacePath = workspaceRepository.current.value?.path
        var client: RemoteSyncClient? = null
        var published = false
        val previous = synchronized(connectionLock) {
            connectionAttempts[mountId] = attempt
            watchJobs.remove(mountId)?.cancel()
            activeEngineIds.update { it - mountId }
            stopStateWatch(mountId)
            activeEngines.remove(mountId)
        }
        try {
            previous?.shutdown()

            val mountEntity = dao.getMountById(mountId) ?: return@withContext Result.failure(Exception("Mount not found"))
            val connEntity = dao.getConnectionById(mountEntity.connectionId) ?: return@withContext Result.failure(Exception("Connection not found"))
            if (workspacePath == null || !belongsTo(mountEntity, workspacePath)) {
                throw CancellationException("Mount is outside the current workspace")
            }

            val conn = connEntity.toDomainModel()
            val mount = mountEntity.toDomainModel(conn)

            val connectingClient = when (conn.protocol) {
                RemoteProtocol.SSH, RemoteProtocol.SFTP -> SftpSyncClient(hostKeyVerifier, privateKeyStore)
                RemoteProtocol.FTP -> ftpClientFor(conn.host, conn.port, conn.username)
            }

            client = connectingClient
            val auth = resolveAuth(connEntity)

            synchronized(connectionLock) {
                if (connectionAttempts[mountId] !== attempt || workspaceRepository.current.value?.path != workspacePath) {
                    throw CancellationException("Mount connection is no longer current")
                }
            }
            connectingClient.connect(conn.host, conn.port, conn.username, auth)
            currentCoroutineContext().ensureActive()
            
            synchronized(connectionLock) {
                if (connectionAttempts[mountId] !== attempt || workspaceRepository.current.value?.path != workspacePath) {
                    throw CancellationException("Mount connection is no longer current")
                }
                val engine = SyncEngine(
                    mount = mount,
                    connection = conn,
                    syncClient = connectingClient,
                    auth = auth,
                    ignoredPatternsStr = syncSettings.ignoredPatterns.value,
                    useGitIgnore = syncSettings.useGitIgnore.value,
                    maxSyncBatchSize = syncSettings.maxSyncBatchSize.value,
                    indexStore = syncIndexStore
                )

                activeEngines[mountId] = engine
                activeEngineIds.update { it + mountId }
                startLocalWatching(mountId, mount, engine)
                startStateWatch(mountId, engine)
                published = true
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 挂载连接不弹确认：提示用户先去连接配置页测试连通性完成确认
            val pending = hostKeyVerifier.consumePending()
            if (pending != null) {
                Result.failure(Exception("主机密钥未确认，请先在「连接配置」页测试连通性完成确认"))
            } else if (e is FtpPlaintextConfirmationRequiredException) {
                Result.failure(
                    Exception("FTP 服务器不支持 FTPS 加密且明文连接未确认，请先在「连接配置」页测试连通性并确认明文连接", e)
                )
            } else {
                Result.failure(Exception(friendlySshError(e), e))
            }
        } finally {
            synchronized(connectionLock) {
                if (connectionAttempts[mountId] === attempt) connectionAttempts.remove(mountId)
            }
            if (!published) {
                withContext(NonCancellable) {
                    runCatching { client?.disconnect() }
                        .onFailure { FileLogger.w(TAG, "关闭未启用的挂载连接失败", it) }
                }
            }
        }
    }

    /**
     * 本地文件变更由中心服务统一监听（含剪枝与合并批量），这里只把事件投进该挂载的同步队列；
     * 订阅随挂载断开而取消，无人订阅时中心服务不持有任何句柄。
     */
    private fun startLocalWatching(mountId: String, mount: RemoteMount, engine: SyncEngine) {
        watchJobs.remove(mountId)?.cancel()
        watchJobs[mountId] = scope.launch {
            fileChangeHub.watchHostDir(
                hostDir = File(mount.localMountPath),
                recursive = true,
                filter = WatchFilter(
                    ignoredNames = syncSettings.ignoredPatterns.value
                        .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
                    followGitignore = syncSettings.useGitIgnore.value
                ),
                fallbackPoll = false
            ).collect { batch ->
                FileLogger.d(TAG, "同步监听收到变更: mount=$mountId count=${batch.changes.size} truncated=${batch.truncated}")
                for (change in batch.changes) engine.enqueueLocalChange(change.hostPath)
            }
        }
    }

    suspend fun disconnectMount(mountId: String) {
        val engine = synchronized(connectionLock) {
            connectionAttempts.remove(mountId)
            autoConnectJobs.remove(mountId)?.cancel()
            watchJobs.remove(mountId)?.cancel()
            stopStateWatch(mountId)
            activeEngineIds.update { it - mountId }
            activeEngines.remove(mountId)
        }
        engine?.shutdown()
    }

    /** 订阅某挂载的实时连接健康度并回写到 [mountStates]。 */
    private fun startStateWatch(mountId: String, engine: SyncEngine) {
        mountStates.update { it + (mountId to engine.connectionState.value) }
        stateJobs[mountId]?.cancel()
        stateJobs[mountId] = scope.launch {
            engine.connectionState.collect { state ->
                mountStates.update { it + (mountId to state) }
            }
        }
    }

    private fun stopStateWatch(mountId: String) {
        stateJobs.remove(mountId)?.cancel()
        mountStates.update { it - mountId }
    }

    suspend fun forceUploadMount(mountId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val engine = activeEngines[mountId] ?: return@withContext Result.failure(Exception("请先连接该挂载点"))
            engine.uploadWorkspace()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 强制全量上传：忽略本地索引，把全部文件重传一遍（远端被外部清空等恢复场景）。 */
    suspend fun forceUploadMountFull(mountId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val engine = activeEngines[mountId] ?: return@withContext Result.failure(Exception("请先连接该挂载点"))
            engine.uploadWorkspace(force = true)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 清除某挂载的同步指纹索引；下次上传将视为全部未同步（全量）。 */
    suspend fun clearSyncIndex(mountId: String) = withContext(Dispatchers.IO) {
        syncIndexStore.clear(mountId)
    }

    suspend fun forceDownloadMount(mountId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val engine = activeEngines[mountId] ?: return@withContext Result.failure(Exception("请先连接该挂载点"))
            engine.downloadWorkspace()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 保存用户确认过的主机指纹，之后同主机连接直接放行。 */
    fun confirmHostKey(host: String, port: Int, fingerprint: String) {
        hostKeyStore.save(host, port, fingerprint)
    }

    /** 测试连通性：待确认（首次/指纹变化）时抛 [HostKeyConfirmationRequiredException]，供 UI 弹出确认。 */
    suspend fun testConnection(
        host: String,
        port: Int,
        username: String,
        auth: RemoteAuth,
        protocol: RemoteProtocol
    ): Result<Unit> = withContext(Dispatchers.IO) {
        var client: com.hulicode.feature.workspace.domain.remote.RemoteSyncClient? = null
        try {
            val created = when (protocol) {
                RemoteProtocol.SSH, RemoteProtocol.SFTP -> SftpSyncClient(hostKeyVerifier, privateKeyStore)
                RemoteProtocol.FTP -> ftpClientFor(host, port, username)
            }
            client = created
            created.connect(host, port, username, auth)
            Result.success(Unit)
        } catch (e: FtpPlaintextConfirmationRequiredException) {
            // 局域网明文降级待确认：抛给 UI 弹确认框，用户同意后重试。
            throw e
        } catch (e: Exception) {
            val pending = hostKeyVerifier.consumePending()
            if (pending != null) {
                throw HostKeyConfirmationRequiredException(
                    pending.host, pending.port, pending.keyType, pending.fingerprint, pending.changed
                )
            }
            Result.failure(Exception(friendlySshError(e), e))
        } finally {
            runCatching { client?.disconnect() }
        }
    }

    suspend fun listRemoteDirectories(connectionId: String, path: String): Result<List<String>> = withContext(Dispatchers.IO) {
        var client: com.hulicode.feature.workspace.domain.remote.RemoteSyncClient? = null
        try {
            val connEntity = dao.getConnectionById(connectionId) ?: return@withContext Result.failure(Exception("Connection not found"))
            val conn = connEntity.toDomainModel()
            
            val created = when (conn.protocol) {
                RemoteProtocol.SSH, RemoteProtocol.SFTP -> SftpSyncClient(hostKeyVerifier, privateKeyStore)
                RemoteProtocol.FTP -> ftpClientFor(conn.host, conn.port, conn.username)
            }
            client = created
            val auth = resolveAuth(connEntity)
            
            created.connect(conn.host, conn.port, conn.username, auth)
            val files = created.listFiles(path).filter { it.isDirectory }.map { it.name }
            Result.success(files)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            runCatching { client?.disconnect() }
        }
    }

    /** 解析连接的认证方式：密钥口令优先取密钥条目上的设置，回退到连接自身的存量口令。 */
    private fun resolveAuth(connEntity: RemoteConnectionEntity): RemoteAuth = when (connEntity.authType.uppercase()) {
        "PASSWORD" -> RemoteAuth.Password(KeystoreCipher.decryptString(connEntity.authData))
        "NONE" -> RemoteAuth.None(KeystoreCipher.decryptString(connEntity.authData))
        else -> {
            val passphrase = loginKeyStore.entries().firstOrNull { it.path == connEntity.authData }?.passphrase
                ?: connEntity.passphrase?.let { KeystoreCipher.decryptString(it) }
            RemoteAuth.PrivateKey(connEntity.authData, passphrase)
        }
    }

    private fun RemoteConnectionEntity.toDomainModel() = RemoteConnection(
        id = id,
        name = name,
        protocol = protocol,
        host = host,
        port = port,
        username = username,
        password = if (authType == "PASSWORD" || authType == "NONE") KeystoreCipher.decryptString(authData) else "",
        authType = when (authType.uppercase()) {
            "PRIVATE_KEY" -> "key"
            "NONE" -> "none"
            else -> "password"
        },
        authData = authData,
        sortOrder = sortOrder
    )

    private fun RemoteMountEntity.toDomainModel(conn: RemoteConnection?) = RemoteMount(
        id = id,
        connectionId = connectionId,
        remotePath = remotePath,
        localMountPath = localMountPath,
        isActive = isActive,
        autoConnect = autoConnect,
        connection = conn
    )
}

/** 主机密钥待确认（首次连接或指纹变化），由测试连通性抛出供 UI 确认。 */
class HostKeyConfirmationRequiredException(
    val host: String,
    val port: Int,
    val keyType: String,
    val fingerprint: String,
    val changed: Boolean
) : Exception("SSH 主机密钥需要确认: $host:$port")
