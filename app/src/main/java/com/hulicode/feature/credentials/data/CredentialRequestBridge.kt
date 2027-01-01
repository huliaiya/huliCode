package com.hulicode.feature.credentials.data

import com.hulicode.core.util.AppCoroutineExceptionHandler

import android.content.Context
import com.hulicode.core.security.SecureFileIo
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.runCatchingNonFatal
import com.hulicode.feature.workspace.watch.FileChangeHub
import com.hulicode.feature.execution.domain.LinuxContainerEngine
import com.hulicode.feature.credentials.domain.model.GitCredential
import com.hulicode.feature.credentials.domain.repository.CredentialRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 自定义 git credential helper（容器内 /root/.hulicode/git-credential-hulicode）与 app 之间的文件 IPC 桥。
 *
 * 凭据真源在宿主私有目录（不绑定进容器），容器内没有可直接读的令牌文件：
 * helper 每次都写 `cred-req-<id>`（host + 可选 username）经绑定目录向 App 索取。
 * 命中已保存凭据也不直接回填：容器内任意进程都能伪造请求按 host 索 token，
 * 必须先经用户批准（批准只绑定该次请求；其后同 host+端口+账号仅在
 * 20 秒内、最多再自动放行 2 次，覆盖同一次 git 操作的多次 helper 调用，
 * 窗口内任意容器进程仍可复用，属可用性取舍，弹窗明示）；未命中则弹
 * 全局弹窗请用户填写。
 * 响应文件只含该 host 的一条凭据，helper 取走后自删。
 *
 * 竞态/超时：请求按队列逐个弹窗（并发 git 操作不互相覆盖）；每个请求带唯一
 * requestId，respond/cancel 只对队列中存在的 id 生效且只结算一次（在途计数不重复减）；
 * 弹窗请求 5 分钟未处理自动回 cancel，避免 helper 与 watchdog 无限挂起。
 * host 与 requestId 都做白名单校验，防伪造请求文件拼路径/拼凭据行。
 *
 * 在途计数：收到请求 [LinuxContainerEngine.incPromptInFlight]、结算后 dec，
 * 配合 watchdog 在 helper 在途时暂停超时杀进程。
 *
 * 目录监听交给中心服务 [FileChangeHub]，本桥另起低频兜底轮询扫 `cred-req-*`；
 * 两者按 requestId 去重防双处理。
 */
@Singleton
class CredentialRequestBridge @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val credentialRepository: CredentialRepository,
    private val oauthRefresher: OAuthTokenRefresher,
    private val containerEngine: LinuxContainerEngine,
    private val fileChangeHub: FileChangeHub
) {
    private companion object {
        const val TAG = "CredentialRequestBridge"
        const val REQ_PREFIX = "cred-req-"
        const val RESP_PREFIX = "cred-resp-"
        /** 兜底扫目录间隔：主路径是 FileChangeHub 的 inotify 事件，此处只防事件丢失，30s 足够。 */
        const val FALLBACK_POLL_MS = 30_000L
        const val SEEN_CAP = 512
        /** 待弹窗队列上限：容器可批量伪造请求文件刷弹窗，超限直接回 cancel。 */
        const val MAX_PENDING = 4
        /**
         * 弹窗等待上限：超时自动取消该请求。与 helper 轮询上限对齐（约 5 分半），
         * 避免 git 操作挂 25 分钟才失败、队列被伪造请求长期占满。
         */
        const val PROMPT_TIMEOUT_MS = 5 * 60 * 1000L
        const val RESP_CLEANUP_MS = 15 * 1000L
        /**
         * 批准后同 host+端口+账号的自动放行窗口：20 秒且最多 2 次
         * （与 UI 文案一致）。此前 60 秒无限次：窗口内任意容器进程都能
         * 伪造请求把令牌打印出来（git credential fill 形态）。
         */
        const val APPROVAL_WINDOW_MS = 20 * 1000L
        const val APPROVAL_MAX_AUTO_FILLS = 2
        val REQUEST_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")
        val HOST_REGEX = Regex(
            "^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$"
        )
        /** username 白名单：拒绝空白/控制字符/等号，防拼凭据行注入。 */
        val USERNAME_REGEX = Regex("^[A-Za-z0-9._@+\\-]{1,128}$")
    }

    /** 当前待弹凭据请求（队列队首）。null 表示无待处理。 */
    data class CredentialRequest(
        val requestId: String,
        val host: String,
        /** 非 null 表示命中已保存凭据、等待用户批准放行（而非填写新凭据）。 */
        val savedUsername: String? = null,
        /** 自定义端口（null/443 为默认）：保存新凭据时必须落盘，否则下次同端口请求匹配不到。 */
        val port: Int? = null
    )

    /** 队列条目：请求 + 命中的已保存凭据标识（批准时重新取最新值并刷新）。 */
    private data class PendingEntry(
        val request: CredentialRequest,
        val savedHost: String? = null,
        val savedPort: Int? = null,
        val savedUsername: String? = null,
        /** 未命中填写新凭据时的请求端口，保存时落盘。 */
        val requestPort: Int? = null
    )

    private val _request = MutableStateFlow<CredentialRequest?>(null)
    val request: StateFlow<CredentialRequest?> = _request.asStateFlow()

    private val seen = LinkedHashSetWithCap(SEEN_CAP)
    private val seenMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())

    /** 待弹窗队列与各自的超时任务；只在 [queueMutex] 内访问。 */
    private val queueMutex = Mutex()
    private val pending = ArrayDeque<PendingEntry>()
    /** 已批准放行窗口：key=host:port:username -> (过期时刻, 剩余自动放行次数)。 */
    private val approvedUntil =
        java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Int>>()
    private val timeoutJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    @Volatile
    private var started = false
    private var hulicodeDir: File? = null

    /** 队列去重键：同 host 不同端口/账号是不同请求，不得互相取消。 */
    private fun pendingKey(host: String, port: Int?, username: String): String =
        "$host:${port ?: 443}:$username"

    @Synchronized
    fun start() {
        val dir = File(context.filesDir, "hulicode").apply { mkdirs() }
        hulicodeDir = dir
        if (!started) {
            started = true
            scope.launch {
                fileChangeHub.watchHuliCode(fallbackPoll = false).collect { batch ->
                    for (change in batch.changes) {
                        val name = File(change.hostPath).name
                        if (!name.startsWith(REQ_PREFIX) || name.endsWith(".tmp")) continue
                        handleRequest(File(dir, name), name)
                    }
                }
            }
            scope.launch { cleanupStale(dir); fallbackPollLoop(dir) }
            FileLogger.i(TAG, "已订阅 hulicode 目录事件，监听 ${dir.absolutePath}")
        }
    }

    private suspend fun fallbackPollLoop(dir: File) {
        while (true) {
            delay(FALLBACK_POLL_MS)
            runCatching {
                dir.listFiles { f -> f.name.startsWith(REQ_PREFIX) && !f.name.endsWith(".tmp") }
                    ?.forEach { f -> handleRequest(f, f.name) }
            }
        }
    }

    private fun cleanupStale(dir: File) {
        runCatching {
            dir.listFiles { f -> f.name.startsWith(REQ_PREFIX) || f.name.startsWith(RESP_PREFIX) }
                ?.forEach { it.delete() }
        }
    }

    /**
     * 解析请求文件：host 命中已保存凭据 → 刷新后自动回填（不弹窗）；
     * 未命中 → 入弹窗队列。事件订阅与轮询都走这里，靠 seen 去重。
     */
    private suspend fun handleRequest(file: File, name: String) {
        val requestId = name.removePrefix(REQ_PREFIX)
        if (!REQUEST_ID_REGEX.matches(requestId)) return
        val fresh = seenMutex.withLock { seen.addCapped(requestId) }
        if (!fresh) return
        // 非法请求也立即回 cancel 并删请求文件：此前直接 return，helper 会
        // 轮询满上限（约 25 分钟）才失败，请求文件残留还会被兜底轮询反复扫到。
        fun rejectInvalid() {
            val dir = hulicodeDir ?: File(context.filesDir, "hulicode")
            writeRespAtomically(dir, requestId, "cancel=1\n")
            runCatching { file.delete() }
        }
        // 请求文件是符号链接时拒绝：跟随读取会把宿主私有文件内容当请求解析。
        if (java.nio.file.Files.isSymbolicLink(file.toPath())) {
            runCatching { file.delete() }
            return
        }
        if (!file.exists() || file.length() == 0L || file.length() > 4096) {
            rejectInvalid()
            return
        }
        val text = runCatching { file.readText() }.getOrNull() ?: run {
            rejectInvalid()
            return
        }
        // 请求内容已读入内存/队列：删请求文件，防 seen 淘汰后旧请求被重放占队列。
        runCatching { file.delete() }
        val fields = text.lineSequence()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
            }
            .toMap()
        // protocol 必须 https（回环 http 除外）：http 请求不得拿到 https 凭据明文外发。
        val protocol = fields["protocol"]?.lowercase().orEmpty()
        val hostField = fields["host"]?.lowercase().orEmpty()
        val host = hostField.substringBefore(':')
        val port = hostField.substringAfter(':', "").takeIf { it.isNotEmpty() }?.toIntOrNull()
        if (hostField.contains(':') && (port == null || port !in 1..65535)) {
            rejectInvalid()
            return
        }
        if (!HOST_REGEX.matches(host)) {
            rejectInvalid()
            return
        }
        val isLoopback = host == "localhost" || host == "127.0.0.1"
        if (protocol != "https" && !(protocol == "http" && isLoopback)) {
            rejectInvalid()
            return
        }
        val username = fields["username"].orEmpty()
        if (username.isNotEmpty() && !USERNAME_REGEX.matches(username)) {
            rejectInvalid()
            return
        }
        containerEngine.incPromptInFlight()
        FileLogger.i(TAG, "收到凭据请求 host=$host id=$requestId")

        // 已保存凭据自动回填：git 操作前先刷新过期 OAuth token。
        val saved = runCatchingNonFatal {
            val candidates = credentialRepository.getAll().first()
                .filter {
                    it.host == host && it.token.isNotBlank() &&
                        (it.port ?: 443) == (port ?: 443)
                }
            // 指定了 username 就必须精确命中，绝不回退到同 host 的其它账号凭据。
            val picked = if (username.isBlank()) candidates.firstOrNull()
                else candidates.firstOrNull { it.username == username }
            picked?.let { oauthRefresher.refreshIfExpired(it) }
        }.getOrNull()
        if (saved != null && saved.token.isNotBlank()) {
            val approvalKey = "$host:${port ?: 443}:${saved.username}"
            // 每次自动放行消耗一次额度：超次/过期即重新弹窗，不无限复用。
            val approved = approvedUntil.compute(approvalKey) { _, current ->
                if (current == null || current.first <= System.currentTimeMillis() ||
                    current.second <= 0
                ) {
                    null
                } else {
                    current.first to (current.second - 1)
                }
            } != null
            if (approved) {
                val dir = hulicodeDir ?: File(context.filesDir, "hulicode")
                writeRespAtomically(dir, requestId, "username=${saved.username}\npassword=${saved.token}\n")
                containerEngine.decPromptInFlight()
                FileLogger.i(TAG, "批准窗口内自动回填凭据 host=$host user=${saved.username}")
                return
            }
            // 未批准：入队等用户批准，绝不因容器进程伪造请求就直接交出 token。
            val request = CredentialRequest(requestId, host, savedUsername = saved.username, port = port)
            val queued = queueMutex.withLock {
                when {
                    // 去重按 host+端口+账号：多会话同 host 不同账号/端口
                    // 的 git 操作不得因队首同 host 被直接取消。
                    pending.any {
                        pendingKey(
                            it.request.host, it.savedPort ?: it.requestPort,
                            it.savedUsername.orEmpty()
                        ) == pendingKey(host, port, saved.username)
                    } -> false
                    pending.size >= MAX_PENDING -> false
                    else -> {
                        pending.addLast(
                            PendingEntry(request, savedHost = host, savedPort = port, savedUsername = saved.username)
                        )
                        publishQueueHeadLocked()
                        true
                    }
                }
            }
            if (!queued) {
                val dir = hulicodeDir ?: File(context.filesDir, "hulicode")
                writeRespAtomically(dir, requestId, "cancel=1\n")
                containerEngine.decPromptInFlight()
                FileLogger.w(TAG, "凭据批准队列已满/重复请求，已拒绝 host=$host id=$requestId")
                return
            }
            timeoutJobs[requestId] = scope.launch {
                delay(PROMPT_TIMEOUT_MS)
                FileLogger.w(TAG, "凭据批准弹窗超时自动取消 host=$host id=$requestId")
                settle(requestId, response = "cancel=1\n")
            }
            return
        }

        val request = CredentialRequest(requestId, host, port = port)
        val queued = queueMutex.withLock {
            when {
                // 同 host+端口+账号已在等弹窗才去重；不同账号/端口
                // 的并发请求排队逐个弹，不互相取消。
                pending.any {
                    pendingKey(
                        it.request.host, it.savedPort ?: it.requestPort,
                        it.savedUsername.orEmpty()
                    ) == pendingKey(host, port, username)
                } -> false
                pending.size >= MAX_PENDING -> false
                else -> {
                    pending.addLast(PendingEntry(request, requestPort = port))
                    publishQueueHeadLocked()
                    true
                }
            }
        }
        if (!queued) {
            val dir = hulicodeDir ?: File(context.filesDir, "hulicode")
            writeRespAtomically(dir, requestId, "cancel=1\n")
            containerEngine.decPromptInFlight()
            FileLogger.w(TAG, "凭据弹窗队列已满/重复请求，已拒绝 host=$host id=$requestId")
            return
        }
        timeoutJobs[requestId] = scope.launch {
            delay(PROMPT_TIMEOUT_MS)
            FileLogger.w(TAG, "凭据弹窗超时自动取消 host=$host id=$requestId")
            settle(requestId, response = "cancel=1\n")
        }
    }

    /** 用户填完凭据确认：写响应 + 保存凭据（后续自动回填）+ 结算队列。 */
    fun respond(requestId: String, host: String, username: String, token: String) {
        if (!USERNAME_REGEX.matches(username.trim()) ||
            token.any { it == '\n' || it == '\r' } || token.length > 8192
        ) {
            cancel(requestId)
            return
        }
        scope.launch {
            // host/端口以队列条目为准（不信 UI 回传）：过期弹窗把
            // 凭据存到另一个 host、或自定义端口没落盘按 443 匹配，
            // 都会让下次请求匹配错账号。已保存凭据的批准条目不走
            // 填写路径，误调用直接取消不回填。
            val entry = queueMutex.withLock {
                pending.firstOrNull { it.request.requestId == requestId }
            } ?: return@launch
            if (entry.savedHost != null ||
                entry.request.host != host.trim().lowercase()
            ) {
                settle(requestId, response = "cancel=1\n")
                return@launch
            }
            val requestPort = entry.requestPort
            if (!settle(requestId, response = "username=$username\npassword=$token\n")) return@launch
            runCatching {
                val h = entry.request.host
                val effectivePort = requestPort?.takeIf { it != 443 }
                val id = if (effectivePort != null) "$h:$effectivePort#${username.trim()}"
                else "$h#${username.trim()}"
                credentialRepository.save(
                    GitCredential(
                        id = id,
                        host = h,
                        username = username.trim(),
                        token = token,
                        port = effectivePort
                    )
                )
            }.onFailure { FileLogger.e(TAG, "保存回填凭据失败", it) }
            FileLogger.i(TAG, "已回填凭据 id=$requestId host=$host")
        }
    }

    /** 用户取消弹窗：写 cancel 响应并结算队列。 */
    fun cancel(requestId: String) {
        scope.launch { settle(requestId, response = "cancel=1\n") }
    }

    /**
     * 结算一个请求（只成功一次）：从队列移除、取消超时任务、写响应、dec 在途。
     * id 不在队列（已结算/伪造/过期回调）返回 false，不写文件不减计数。
     */
    private suspend fun settle(requestId: String, response: String): Boolean {
        val removed = queueMutex.withLock {
            val idx = pending.indexOfFirst { it.request.requestId == requestId }
            if (idx < 0) {
                false
            } else {
                pending.removeAt(idx)
                publishQueueHeadLocked()
                true
            }
        }
        if (!removed) return false
        timeoutJobs.remove(requestId)?.cancel()
        val dir = hulicodeDir ?: File(context.filesDir, "hulicode")
        writeRespAtomically(dir, requestId, response)
        containerEngine.decPromptInFlight()
        return true
    }

    private fun publishQueueHeadLocked() {
        _request.value = pending.firstOrNull()?.request
    }

    /** 用户批准放行已保存凭据：重新取最新值（刷新 OAuth）后回填并开启批准窗口。 */
    fun approve(requestId: String) {
        scope.launch {
            val entry = queueMutex.withLock {
                val idx = pending.indexOfFirst { it.request.requestId == requestId }
                if (idx < 0) null else pending.removeAt(idx).also { publishQueueHeadLocked() }
            } ?: return@launch
            timeoutJobs.remove(requestId)?.cancel()
            val host = entry.savedHost
            val username = entry.savedUsername
            val saved = if (host == null || username == null) null else runCatchingNonFatal {
                credentialRepository.getAll().first()
                    .firstOrNull {
                        it.host == host && it.username == username && it.token.isNotBlank() &&
                            (it.port ?: 443) == (entry.savedPort ?: 443)
                    }?.let { oauthRefresher.refreshIfExpired(it) }
            }.getOrNull()
            val dir = hulicodeDir ?: File(context.filesDir, "hulicode")
            if (saved != null && saved.token.isNotBlank()) {
                approvedUntil["$host:${entry.savedPort ?: 443}:${saved.username}"] =
                    (System.currentTimeMillis() + APPROVAL_WINDOW_MS) to APPROVAL_MAX_AUTO_FILLS
                writeRespAtomically(dir, requestId, "username=${saved.username}\npassword=${saved.token}\n")
                FileLogger.i(TAG, "用户已批准回填凭据 host=$host user=${saved.username}")
            } else {
                writeRespAtomically(dir, requestId, "cancel=1\n")
                FileLogger.w(TAG, "批准时凭据已不存在，取消请求 id=$requestId")
            }
            containerEngine.decPromptInFlight()
        }
    }

    private fun writeRespAtomically(dir: File, requestId: String, content: String) {
        if (!REQUEST_ID_REGEX.matches(requestId)) return
        val target = File(dir, RESP_PREFIX + requestId)
        // 绑定目录可被容器预埋 cred-resp-<id>.tmp 符号链接指向宿主文件，
        // 固定名 tmp + writeText 会跟随链接覆盖；统一走随机 tmp + rename。
        runCatching { SecureFileIo.writeAtomically(target, content) }
            .onFailure { FileLogger.e(TAG, "写凭据响应文件失败", it) }
        // 响应含 token 明文且在绑定目录：helper 正常取走自删；helper 被杀
        // 时宿主兜底清理，缩短任意容器进程抢读的驻留窗口。
        scope.launch {
            delay(RESP_CLEANUP_MS)
            runCatching {
                if (!java.nio.file.Files.isSymbolicLink(target.toPath())) target.delete()
            }
        }
    }
}

/** 带容量上限的 [LinkedHashSet]，超过 [cap] 自动淘汰最旧条目。 */
private class LinkedHashSetWithCap(private val cap: Int) : LinkedHashSet<String>() {
    fun addCapped(id: String): Boolean {
        if (contains(id)) return false
        add(id)
        if (size > cap) {
            iterator().next().let { remove(it) }
        }
        return true
    }
}
