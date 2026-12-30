package com.hulicode.feature.workspace.domain.remote

import com.hulicode.core.util.AppCoroutineExceptionHandler

import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.GitIgnoreMatcher
import com.hulicode.feature.workspace.domain.model.SyncConnectionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Files
import com.hulicode.feature.execution.domain.RemoteAuth

class SyncEngine(
    private val mount: com.hulicode.feature.workspace.domain.model.RemoteMount,
    private val connection: com.hulicode.feature.workspace.domain.model.RemoteConnection,
    private val syncClient: RemoteSyncClient,
    private val auth: RemoteAuth,
    private val ignoredPatternsStr: String,
    private val useGitIgnore: Boolean,
    private val maxSyncBatchSize: Int,
    /** 同步指纹索引：未变文件据此跳过重传（见 [SyncDecision]）。 */
    private val indexStore: SyncIndexStore
) {
    companion object {
        private const val TAG = "SyncEngine"
        private const val PING_INTERVAL_MS = 15_000L

        /** 空闲超过该窗口后探活降频；窗口内有同步活动维持 [PING_INTERVAL_MS]。 */
        private const val PING_ACTIVE_WINDOW_MS = 60_000L
        private const val PING_IDLE_INTERVAL_MS = 90_000L
        private const val RECONNECT_BASE_MS = 5_000L
        private const val RECONNECT_MAX_MS = 60_000L
        private const val FILE_SYNC_DELAY_MS = 50L

        /** 待同步路径队列上限；超出时丢弃最旧项，防止大量改动时内存无界增长。 */
        private const val MAX_PENDING_SYNC = 4096

        private val HEX = "0123456789abcdef".toCharArray()
    }

    private val customIgnores = ignoredPatternsStr.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    private var gitIgnorePatterns = emptyList<String>()

    private fun isIgnored(path: String): Boolean {
        // 统一转为「相对挂载根」的路径段再匹配：GitIgnoreMatcher 契约是相对路径段，
        // 直接传宿主/远程绝对路径会让前缀段参与匹配，可能误命中（如 gitignore 写了 `data` 而
        // 宿主路径恰好有 /data 前缀）。本地路径剥 localMountPath，远程路径剥 remotePath。
        val relative = (relUnder(path, mount.localMountPath) ?: relUnder(path, mount.remotePath) ?: path)
            .trimStart('/', File.separatorChar)
        val parts = relative.split(File.separatorChar, '/').filter { it.isNotEmpty() }

        // 1. 检查自定义忽略规则 (主要针对目录名和文件名)
        if (parts.any { it in customIgnores }) return true

        // 2. 检查 .gitignore 规则
        if (useGitIgnore && gitIgnorePatterns.isNotEmpty()) {
            if (GitIgnoreMatcher.isIgnored(gitIgnorePatterns, parts)) {
                return true
            }
        }
        return false
    }

    /** 相对挂载根的路径，作为索引 key（挂载本地路径改动后仍可复用）。 */
    private fun relativeKey(absolutePath: String): String =
        relUnder(absolutePath, mount.localMountPath) ?: absolutePath.substringAfterLast('/')

    /** 计算文件内容 SHA-256（十六进制小写）；读盘失败返回 null（调用方据此保守上传）。 */
    private fun sha256Of(file: File): String? = runCatching {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) digest.update(buf, 0, n)
            }
        }
        val hex = StringBuilder(64)
        for (b in digest.digest()) hex.append(HEX[(b.toInt() ushr 4) and 0xF]).append(HEX[b.toInt() and 0xF])
        hex.toString()
    }.getOrNull()

    /** 判定某文件是否需要上传；命中跳过时顺带刷新 mtime，避免下次重复算哈希。 */
    private fun shouldUpload(rel: String, file: File): Boolean {
        val action = SyncDecision.decide(fingerprints[rel], file.length(), file.lastModified()) { sha256Of(file) }
        if (action == SyncDecision.Action.SKIP_UNCHANGED) {
            fingerprints[rel]?.let { stored ->
                if (stored.mtimeMs != file.lastModified()) {
                    fingerprints[rel] = stored.copy(mtimeMs = file.lastModified())
                }
            }
            return false
        }
        return true
    }

    // 上传前抓取快照指纹：若上传期间文件又被修改，记录的是“已上传的那一版”，
    // 后续变更事件才能发现差异并重传（上传后再取指纹会把新指纹标成已同步导致永久漏传）。
    // 每次都算 hash：增量判定靠 hash 识别同尺寸同 mtime 的改写，首传不算则永远无从比对。
    private fun snapshotFingerprint(rel: String, file: File): FileFingerprint =
        FileFingerprint(file.length(), file.lastModified(), sha256Of(file))

    private fun saveIndex() { indexStore.save(mount.id, HashMap(fingerprints)) }
    private fun relUnder(path: String, root: String): String? {
        val r = root.trimEnd('/')
        return when { path == r -> ""; path.startsWith("$r/") -> path.removePrefix("$r/"); else -> null }
    }
    private fun validName(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." && !name.contains('/') && !name.contains('\\') && !name.contains('\u0000')

    /**
     * 本地路径 canonical 后是否仍在挂载根内。增量同步此前只查文件本身
     * 是否 symlink，父目录是预埋 symlink 时词法在挂载内、真实文件在
     * 工作区外，会把外部文件上传到远程；删除同理会删远程对应路径。
     * 文件已删除时 canonical 解析父链同样能识别父目录链接。
     */
    private fun isCanonicallyInsideMount(file: File): Boolean = runCatching {
        val root = File(mount.localMountPath).canonicalPath
        val canonical = file.canonicalPath
        canonical == root || canonical.startsWith(root + File.separator)
    }.getOrDefault(false)

    /** 全量同步失败汇总：部分失败必须抛错，绝不提示成功。 */
    private fun throwIfSyncFailures(direction: String, failures: List<String>) {
        if (failures.isNotEmpty()) {
            throw java.io.IOException(
                "$direction 部分失败（${failures.size} 个文件）：${failures.take(5).joinToString("、")}" +
                    if (failures.size > 5) " 等" else ""
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
    private val retryCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** 相对挂载根路径 → 上次成功同步的指纹；用于跳过未变文件。 */
    private val fingerprints = java.util.concurrent.ConcurrentHashMap<String, FileFingerprint>()

    /**
     * 最近一次同步活动时刻（文件变更投递、增量批次、全量同步）；探活据此分档：
     * 60 秒内有活动每 15 秒探活，空闲后拉长到 90 秒。初值取构造时刻，
     * 新挂载首分钟维持高频探活。做成 StateFlow 是为了空闲等待能被新活动立即唤醒。
     */
    private val lastSyncActivityAtMs = MutableStateFlow(System.currentTimeMillis())

    private fun markSyncActivity() {
        lastSyncActivityAtMs.value = System.currentTimeMillis()
    }

    private val _connectionState = MutableStateFlow(SyncConnectionState.CONNECTED)
    /** 连接健康度：探活失败进 RECONNECTING，重连成功回 CONNECTED，供 UI 展示。 */
    val connectionState: StateFlow<SyncConnectionState> = _connectionState.asStateFlow()
    
    // 使用 Channel 做缓冲和防抖（上限内堆积，满则丢弃最旧项）
    private val syncChannel = Channel<String>(
        capacity = MAX_PENDING_SYNC,
        onBufferOverflow = BufferOverflow.SUSPEND
    )

    init {
        fingerprints.putAll(indexStore.load(mount.id))
        if (useGitIgnore) {
            val gitignore = File(mount.localMountPath, ".gitignore")
            if (gitignore.exists()) {
                gitIgnorePatterns = gitignore.readLines()
                    .filter { it.isNotBlank() && !it.startsWith("#") }
                    .map { it.trim().removeSuffix("/") }
            }
        }

        scope.launch {
            while (isActive) {
                // 等待队列中的第一个事件
                val firstItem = syncChannel.receive()
                val batch = mutableSetOf(firstItem) // 使用 Set 去重，避免极短时间内同一文件多次触发上传

                // 尝试收集更多就绪的事件，但不超过最大批处理数量
                while (batch.size < maxSyncBatchSize) {
                    val next = syncChannel.tryReceive().getOrNull() ?: break
                    batch.add(next)
                }

                // 按顺序处理批次
                markSyncActivity()
                for (localPath in batch) {
                    handleLocalChange(localPath)
                }
                markSyncActivity()
                saveIndex()

                // 如果达到批次上限，说明可能正处于大量修改阶段，短暂延迟让服务器缓冲一下
                if (batch.size >= maxSyncBatchSize) {
                    delay(300)
                }
            }
        }

        // 断线自动重连 supervisor：定期探活，断开则按退避重连。
        // 探活是网络往返：活跃期 15 秒一探，空闲超 60 秒降到 90 秒一探，
        // 空闲等待中出现同步活动立即唤醒、恢复活跃档（下一轮 15 秒后探活）。
        scope.launch {
            var backoffMs = RECONNECT_BASE_MS
            while (isActive) {
                val activityBaseline = lastSyncActivityAtMs.value
                if (System.currentTimeMillis() - activityBaseline < PING_ACTIVE_WINDOW_MS) {
                    delay(PING_INTERVAL_MS)
                } else {
                    withTimeoutOrNull(PING_IDLE_INTERVAL_MS) {
                        lastSyncActivityAtMs.first { it != activityBaseline }
                    }
                    // 被新活动唤醒：不立即探活（活动本身即在用连接），回循环走活跃档间隔。
                    if (lastSyncActivityAtMs.value != activityBaseline) continue
                }
                if (!syncClient.ping()) {
                    FileLogger.w(TAG, "Sync: 连接已断开（${connection.name}），开始自动重连")
                    _connectionState.value = SyncConnectionState.RECONNECTING
                    while (isActive && !syncClient.ping()) {
                        delay(backoffMs)
                        try {
                            syncClient.reconnect(connection.host, connection.port, connection.username, auth)
                            backoffMs = RECONNECT_BASE_MS
                            _connectionState.value = SyncConnectionState.CONNECTED
                            FileLogger.i(TAG, "Sync: 自动重连成功（${connection.name}）")
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            FileLogger.e(TAG, "Sync: 自动重连失败（${connection.name}），${backoffMs / 1000}s 后重试: ${e.message}")
                            backoffMs = (backoffMs * 2).coerceAtMost(RECONNECT_MAX_MS)
                        }
                    }
                }
            }
        }
    }

    /**
     * 全量拉取远程工作区到本地
     */
    suspend fun downloadWorkspace() = runFullSync {
        if (!syncClient.isConnected()) {
            throw IllegalStateException("Client not connected")
        }
        val localRoot = File(mount.localMountPath)
        if (!localRoot.exists()) {
            localRoot.mkdirs()
        }
        
        val failures = mutableListOf<String>()
        val budget = SyncBudget()
        // 简单递归下载实现（深度/条数/字节上限见 SyncLimits，超限抛错中止）
        suspend fun pull(remoteDir: String, localDir: File, depth: Int) {
            val files = syncClient.listFiles(remoteDir)
            requireListingWithinCap(files.size, remoteDir)
            for (file in files) {
                currentCoroutineContext().ensureActive()
                if (!validName(file.name) || file.isSymlink) { FileLogger.w(TAG, "Sync: skip unsafe remote entry ${file.name}"); continue }
                if (isIgnored("$remoteDir/${file.name}")) continue
                budget.chargeEntry(depth, file.name)
                val rPath = "$remoteDir/${file.name}"
                val lFile = File(localDir, file.name)
                if (!lFile.canonicalPath.startsWith(File(mount.localMountPath).canonicalPath + File.separator)) continue
                if (Files.isSymbolicLink(lFile.toPath())) { FileLogger.w(TAG, "Sync: skip local symlink $lFile"); continue }
                if (file.isDirectory) {
                    if (!lFile.exists() && !lFile.mkdirs()) throw java.io.IOException("mkdir failed: $lFile")
                    pull(rPath, lFile, depth + 1)
                } else {
                    // 声明大小只预检；实际额度封顶下载流，成功后按实际记账。
                    val allowance = budget.downloadAllowance(file.size, rPath)
                    try {
                        // 冲突副本：本地文件与上次同步指纹不一致（同尺寸改写
                        // 也算，此前只比 size，同尺寸修改被远程直接覆盖丢失）
                        // 或无指纹记录时，先留冲突副本再覆盖。
                        if (lFile.isFile) {
                            val stored = fingerprints[relativeKey(lFile.absolutePath)]
                            val localHash = sha256Of(lFile)
                            val locallyModified = stored == null ||
                                stored.size != lFile.length() ||
                                (stored.sha256 != null && localHash != null && stored.sha256 != localHash) ||
                                (stored.sha256 == null && stored.mtimeMs != lFile.lastModified())
                            if (locallyModified) {
                                lFile.copyTo(
                                    File(lFile.parentFile, lFile.name + ".conflict-" + System.currentTimeMillis()),
                                    overwrite = false
                                )
                            }
                        }
                        val actualBytes = syncClient.downloadFile(rPath, lFile.absolutePath, allowance)
                        budget.chargeActualBytes(actualBytes, rPath)
                        fingerprints[relativeKey(lFile.absolutePath)] =
                            FileFingerprint(lFile.length(), lFile.lastModified(), sha256Of(lFile))
                        delay(FILE_SYNC_DELAY_MS)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        // 超限（报小吐大等）中止整次同步，绝不继续下载填盘。
                        if (e is SyncLimitExceededException) throw e
                        FileLogger.e(TAG, "Download Error for $rPath: ${e.message}")
                        failures += rPath
                        if (e !is RemoteFileRejectedException) forceReconnect()
                    }
                }
            }
        }
        pull(mount.remotePath, localRoot, 1)
        saveIndex()
        throwIfSyncFailures("全量下载", failures)
    }

    /**
     * 全量推送本地工作区到远程
     */
    suspend fun uploadWorkspace(force: Boolean = false) = runFullSync {
        if (!syncClient.isConnected()) {
            throw IllegalStateException("Client not connected")
        }
        val localRoot = File(mount.localMountPath)
        if (!localRoot.exists()) return@runFullSync

        val failures = mutableListOf<String>()
        val budget = SyncBudget()
        suspend fun push(localDir: File, remoteDir: String, depth: Int) {
            val files = localDir.listFiles() ?: return
            requireListingWithinCap(files.size, localDir.absolutePath)
            for (file in files) {
                currentCoroutineContext().ensureActive()
                if (Files.isSymbolicLink(file.toPath())) continue
                if (!isCanonicallyInsideMount(file)) continue
                if (isIgnored(file.absolutePath)) continue
                budget.chargeEntry(depth, file.name)
                val rPath = "$remoteDir/${file.name}"
                if (file.isDirectory) {
                    // 远程目录可能已由先前同步创建，已存在时报错可忽略。
                    try { syncClient.createDirectory(rPath) } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        FileLogger.w(TAG, "Sync: 远程目录创建失败 $rPath: ${e.message}")
                    }
                    push(file, rPath, depth + 1)
                } else {
                    val rel = relativeKey(file.absolutePath)
                    if (!force && !shouldUpload(rel, file)) {
                        FileLogger.d(TAG, "Sync: 未变化，跳过上传 $rPath")
                        continue
                    }
                    budget.chargeFile(file.length(), rPath)
                    try {
                        val snapshot = snapshotFingerprint(rel, file)
                        syncClient.uploadFile(file.absolutePath, rPath)
                        fingerprints[rel] = snapshot
                        delay(FILE_SYNC_DELAY_MS)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        FileLogger.e(TAG, "Upload Error for $rPath: ${e.message}")
                        failures += rPath
                        if (e is RemoteFileRejectedException) continue
                        forceReconnect()
                        // 全量同步失败的也放入增量队列兜底重传
                        scope.launch {
                            delay(1000)
                            syncChannel.send(file.absolutePath)
                        }
                    }
                }
            }
        }
        push(localRoot, mount.remotePath, 1)
        saveIndex()
        throwIfSyncFailures("全量上传", failures)
    }

    /**
     * 外部（[com.hulicode.feature.workspace.domain.repository.RemoteRepository] 的中心服务订阅）发现
     * 本地变更后投递进来；与失败重试共用同一队列，保持原有批处理与节流语义。
     */
    fun enqueueLocalChange(localPath: String) {
        if (relUnder(localPath, mount.localMountPath) == null) return
        markSyncActivity()
        if (syncChannel.trySend(localPath).isFailure) {
            // Queue full: do not silently drop; schedule a full upload for reconciliation.
            scope.launch { runCatching { uploadWorkspace() } }
        }
    }

    private suspend fun handleLocalChange(localPath: String) {
        if (isIgnored(localPath)) return
        val file = File(localPath)
        // 计算对应的远程路径
        val relativePath = relUnder(localPath, mount.localMountPath) ?: return
        if (relativePath.split('/').any { it == ".." }) return
        if (relativePath.split('/').size > SyncLimits.MAX_DEPTH) {
            FileLogger.w(TAG, "Sync: 路径深度超过 ${SyncLimits.MAX_DEPTH} 层上限，跳过 $localPath"); return
        }
        val remotePath = "${mount.remotePath}/$relativePath"

        try {
            if (Files.isSymbolicLink(file.toPath()) || !isCanonicallyInsideMount(file)) {
                // 父目录 symlink 同样拦截：词法在挂载内、canonical 在
                // 工作区外时上传会泄漏外部文件，删除会误删远程路径。
                FileLogger.w(TAG, "Sync: skip symlink/outside-mount $localPath"); return
            } else if (file.exists()) {
                if (file.isDirectory) {
                    syncClient.createDirectory(remotePath)
                    FileLogger.i(TAG, "Sync: Created remote directory $remotePath")
                } else if (file.length() > SyncLimits.MAX_FILE_BYTES) {
                    FileLogger.w(TAG, "Sync: 文件超过单文件上限 ${SyncLimits.MAX_FILE_BYTES} 字节，跳过上传 $remotePath")
                } else if (!shouldUpload(relativePath, file)) {
                    FileLogger.d(TAG, "Sync: 未变化，跳过上传 $remotePath")
                } else {
                    val snapshot = snapshotFingerprint(relativePath, file)
                    syncClient.uploadFile(localPath, remotePath)
                    fingerprints[relativePath] = snapshot
                    FileLogger.i(TAG, "Sync: Uploaded to $remotePath")
                    delay(FILE_SYNC_DELAY_MS)
                }
            } else {
                syncClient.delete(remotePath)
                fingerprints.remove(relativePath)
                FileLogger.i(TAG, "Sync: Deleted $remotePath")
                delay(FILE_SYNC_DELAY_MS)
            }
            retryCounts.remove(localPath) // 成功后清除重试计数
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            FileLogger.e(TAG, "Sync Error for $localPath: ${e.message}", e)
            if (e is RemoteFileRejectedException) {
                retryCounts.remove(localPath)
                FileLogger.w(TAG, "Sync: 服务器拒绝该路径，跳过重连和重试: $remotePath")
                return
            }
            forceReconnect()
            val count = retryCounts.getOrDefault(localPath, 0)
            if (count < 3) {
                retryCounts[localPath] = count + 1
                FileLogger.i(TAG, "Sync: Retry ${count + 1}/3 for $localPath")
                // 将失败的文件重新放入队列
                scope.launch {
                    delay(1000)
                    syncChannel.send(localPath)
                }
            } else {
                FileLogger.e(TAG, "Sync: Max retries reached for $localPath. Giving up.")
                retryCounts.remove(localPath)
            }
        }
    }

    private suspend fun runFullSync(block: suspend () -> Unit) {
        markSyncActivity()
        val operation = scope.async { block() }
        try {
            operation.await()
        } finally {
            markSyncActivity()
            operation.cancel()
        }
    }

    suspend fun shutdown() {
        _connectionState.value = SyncConnectionState.DISCONNECTED
        scope.cancel()
        withContext(NonCancellable) {
            scope.coroutineContext[Job]?.join()
            runCatching { syncClient.disconnect() }
                .onFailure { FileLogger.w(TAG, "关闭同步连接失败", it) }
        }
    }

    private suspend fun forceReconnect() {
        currentCoroutineContext().ensureActive()
        try {
            // 断开与重连必须原子完成，否则其它协程可能插入到半连接状态上操作。
            syncClient.reconnect(connection.host, connection.port, connection.username, auth)
            _connectionState.value = SyncConnectionState.CONNECTED
            FileLogger.i(TAG, "Sync: Force reconnected to server successfully.")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            FileLogger.e(TAG, "Sync: Failed to force reconnect: ${e.message}")
        }
    }
}
