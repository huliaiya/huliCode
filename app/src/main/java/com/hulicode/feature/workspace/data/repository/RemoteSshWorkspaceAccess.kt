package com.hulicode.feature.workspace.data.repository

import com.hulicode.core.util.FileLogger
import com.hulicode.feature.execution.domain.ConnectionState
import com.hulicode.feature.execution.domain.ExecutionBackend
import com.hulicode.feature.execution.domain.ExecutionBackendRegistry
import com.hulicode.feature.execution.domain.RemoteSshConnection
import com.hulicode.feature.execution.domain.PathHomeResolver
import com.hulicode.feature.workspace.domain.CredentialInjectSettings
import com.hulicode.core.workspace.model.Workspace
import com.hulicode.core.workspace.model.WorkspaceType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/** 远程 SSH 后端的工作区访问：目录位于 `remoteWorkspacePath` 下，通过 exec 操作。 */
internal class RemoteSshWorkspaceAccess(
    private val executionBackendRegistry: ExecutionBackendRegistry,
    private val remoteSshConnection: RemoteSshConnection,
    private val pathHomeResolver: PathHomeResolver,
    private val credentialInjectSettings: CredentialInjectSettings
) : WorkspaceAccess {

    /** 等待 SSH 连接进入 CONNECTED 或 FAILED；后端实例在等待期间变化时抛取消异常。 */
    suspend fun waitForConnection(
        backend: ExecutionBackend,
        instanceId: String,
        checkCurrent: suspend () -> Unit
    ) {
        val state = withTimeoutOrNull(5_000) {
            combine(remoteSshConnection.connectionState, executionBackendRegistry.activeBackend) { state, active ->
                if (active !== backend || active.instanceId != instanceId) {
                    throw CancellationException("Workspace backend changed")
                }
                state
            }.first { it == ConnectionState.CONNECTED || it == ConnectionState.FAILED }
        }
        checkCurrent()
        if (state == ConnectionState.FAILED) {
            FileLogger.w(WORKSPACE_TAG, "SSH 连接失败，工作区保持空")
        }
    }

    /** 远程模式：确保 remoteWorkspacePath 存在（用户填写的路径可能尚不存在），不存在则 mkdir -p 创建。
     *  @return 是否成功；连接不可用时不提示直接返回 false。 */
    suspend fun ensureWorkspaceRoot(
        checkCurrent: suspend () -> Unit,
        onCreateFailed: suspend () -> Unit
    ): Boolean {
        val cfg = remoteSshConnection.config ?: return false
        if (!remoteSshConnection.isConnected()) return false
        val wsRoot = pathHomeResolver.expandHome(cfg.remoteWorkspacePath.trimEnd('/'))
        if (wsRoot.isEmpty()) return false
        // 连接刚建立时 exec 通道可能尚未就绪（网关/InstaBox 常见），
        // 一次 mkdir 失败就弹「目录创建失败」是误报（rc.16 截图 SSH
        // 还在连接中就弹了）。重试三轮，每轮 mkdir 后以 test -d 验活：
        // 目录已存在即成功，不看 mkdir 退出码；中途断开不弹提示，
        // 等重连后的初始化再确保。
        repeat(3) { attempt ->
            if (!remoteSshConnection.isConnected()) return false
            val exit = execRemoteExit("mkdir -p ${shellQuote(wsRoot)}")
            checkCurrent()
            if (exit == 0 || execRemoteExit("test -d ${shellQuote(wsRoot)}") == 0) {
                return true
            }
            FileLogger.w(
                WORKSPACE_TAG,
                "创建远程工作区根目录未就绪: $wsRoot (exit=$exit, attempt=${attempt + 1}/3)"
            )
            if (attempt < 2) delay(1_500L * (attempt + 1))
        }
        checkCurrent()
        if (!remoteSshConnection.isConnected()) return false
        FileLogger.w(WORKSPACE_TAG, "创建远程工作区根目录失败: $wsRoot")
        onCreateFailed()
        return false
    }

    /** 按 SSH 配置把凭证注入配置上传到工作区目录（凭据列表由 execution 侧的凭据来源提供）。 */
    suspend fun syncCredentials(workspacePath: String, checkCurrent: suspend () -> Unit) {
        val config = remoteSshConnection.config ?: return
        val key = credentialInjectSettings.serverKey(config.host, config.port, config.username)
        if (!credentialInjectSettings.isAutoInjectEnabled(key)) return
        checkCurrent()
        remoteSshConnection.uploadGitCredentialConfig(workspacePath)
    }

    /** exec 列出 remoteWorkspacePath 下的子目录作为工作区（不用 SFTP，避免 sshj Buffer bug）。 */
    override suspend fun listWorkspaces(backend: ExecutionBackend): List<Workspace> {
        val cfg = remoteSshConnection.config ?: return emptyList()
        if (!remoteSshConnection.isConnected()) return emptyList()
        val wsRoot = pathHomeResolver.expandHome(cfg.remoteWorkspacePath.trimEnd('/'))
        return runCatching {
            // 目录名可含空格，不能交给 xargs/basename 按空白分词（会把 "new api" 拆成两条），
            // 用 glob 逐项原样输出目录名。
            val output = execRemote(
                "cd ${shellQuote(wsRoot)} 2>/dev/null || exit 0; " +
                    "for d in */; do [ -d \"\$d\" ] && printf '%s\\0' \"\${d%/}\"; done"
            )
            if (output.isEmpty()) emptyList()
            else output.split('\u0000').filter { it.isNotEmpty() }
                .sortedBy { it.lowercase() }
                .map {
                    Workspace(
                        name = it,
                        path = "$wsRoot/$it",
                        type = WorkspaceType.REMOTE,
                        backendId = ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID
                    )
                }
        }.getOrElse {
            FileLogger.w(WORKSPACE_TAG, "远程工作区列表失败: $wsRoot", it)
            emptyList()
        }
    }

    override suspend fun createWorkspace(
        backend: ExecutionBackend,
        name: String,
        existingNames: Set<String>,
        checkCurrent: suspend () -> Unit
    ): Workspace? {
        val cfg = remoteSshConnection.config ?: return null
        if (!remoteSshConnection.isConnected()) return null
        val wsRoot = pathHomeResolver.expandHome(cfg.remoteWorkspacePath.trimEnd('/'))
        val remotePath = "$wsRoot/$name"
        checkCurrent()
        if (execRemoteExit("test -d ${shellQuote(remotePath)}") == 0) {
            FileLogger.w(WORKSPACE_TAG, "新建工作区失败：已存在 '$name'")
            return null
        }
        checkCurrent()
        val mkdirExit = execRemoteExit("mkdir -p ${shellQuote(remotePath)}")
        if (mkdirExit != 0 && execRemoteExit("test -d ${shellQuote(remotePath)}") != 0) return null
        return Workspace(
            name = name,
            path = remotePath,
            type = WorkspaceType.REMOTE,
            backendId = ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID
        )
    }

    override suspend fun deleteWorkspace(
        backend: ExecutionBackend,
        target: Workspace,
        checkCurrent: suspend () -> Unit
    ): Boolean {
        val cfg = remoteSshConnection.config ?: return false
        val root = pathHomeResolver.expandHome(cfg.remoteWorkspacePath).trimEnd('/')
        if (target.path.substringBeforeLast('/') != root || target.path.substringAfterLast('/') in setOf("", ".", "..")) {
            return false
        }
        checkCurrent()
        return execRemoteExit("rm -rf -- ${shellQuote(target.path)}") == 0
    }

    override fun fallbackPath(): String? =
        remoteSshConnection.config?.remoteWorkspacePath
            ?.let { pathHomeResolver.expandHome(it) }
            ?.takeIf { it.isNotBlank() }

    /** 同步执行远程命令并返回 stdout（供工作区列表用）。 */
    private suspend fun execRemote(command: String): String =
        withContext(Dispatchers.IO) {
            val session = remoteSshConnection.startExecSession(command)
            try {
                val output = java.io.BufferedReader(java.io.InputStreamReader(session.inputStream)).readText()
                runCatching { session.close() }
                output
            } catch (e: Exception) {
                runCatching { session.close() }
                throw e
            }
        }

    /** 同步执行远程命令并返回退出码。
     *
     * 不依赖 channel EOF 后立即读取 exitStatus：部分网关（如 InstaBox）的 exit-status
     * 可能晚于 EOF 到达，关闭 session 过早会拿到 null。这里追加退出码标记并等待命令
     * 结束，优先使用标记值，兼容没有转发 exit-status 的 SSH 服务端。
     */
    private suspend fun execRemoteExit(command: String): Int =
        withContext(Dispatchers.IO) {
            val marker = "__HULICODE_EXIT__"
            val wrapped = "$command; __hulicode_rc=\$?; printf '\\n${marker}%s\\n' \"\$__hulicode_rc\""
            val session = try {
                remoteSshConnection.startExecSession(wrapped)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withContext -1
            }
            try {
                val stdout = StringBuffer()
                val stderr = StringBuffer()
                val stdoutReader = Thread {
                    runCatching {
                        session.inputStream.bufferedReader().use { stdout.append(it.readText()) }
                    }
                }.apply { isDaemon = true; start() }
                val stderrReader = Thread {
                    runCatching {
                        session.errorStream.bufferedReader().use { stderr.append(it.readText()) }
                    }
                }.apply { isDaemon = true; start() }
                runCatching { session.join(10_000, TimeUnit.MILLISECONDS) }
                stdoutReader.join(2_000)
                stderrReader.join(2_000)
                val output = stdout.toString()
                val markedExit = Regex("${Regex.escape(marker)}(\\d+)")
                    .findAll(output)
                    .lastOrNull()
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.toIntOrNull()
                markedExit ?: session.exitStatus ?: -1
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                -1
            } finally {
                runCatching { session.close() }
            }
        }

    /** 单引号转义，保证 shell 命令安全。 */
    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
