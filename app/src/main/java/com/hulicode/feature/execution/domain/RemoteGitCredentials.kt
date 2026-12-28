package com.hulicode.feature.execution.domain
import com.hulicode.core.security.GitCommandGuard
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.shellQuote
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// 与 RemoteSshConnection 共用日志标签，便于按连接统一过滤
private const val TAG = "RemoteSshConnection"

/**
 * 远程 Git 凭据注入：把 App 保存的凭据写到远程 `~/.hulicode/`（store 文件、helper 脚本与 credential 配置），
 * 并生成命令执行时要附加的 `GIT_CONFIG_*` 环境前缀（见 [RemoteSshEngine]）。
 *
 * 已注入的工作区根集合由 [connection] 持有，随连接断开一起清空。
 */
internal class RemoteGitCredentials(
    private val connection: RemoteSshConnection,
    private val containerInstaller: ContainerInstaller,
    private val fileWriter: RemoteFileWriter,
    private val credentialSource: SshCredentialSource
) {
    private val credentialSyncMutex = Mutex()

    /** 注入凭据（列表取自 [SshCredentialSource]，可按当前仓库平台/主机过滤）；语义与参数见 [RemoteSshConnection.uploadGitCredentialConfig]。 */
    suspend fun upload(workspaceRoot: String, platformId: String? = null, host: String? = null): Boolean =
        credentialSyncMutex.withLock {
            if (connection.execClient == null) return@withLock false
            val home = connection.remoteHome ?: return@withLock false
            val hulicodeDir = home.trimEnd('/') + "/.hulicode"
            val wsRoot = workspaceRoot.trimEnd('/').ifEmpty { return@withLock false }
            // 无明确 host 范围不触碰远程文件：禁止整库上传/空列表覆盖清空。
            val targetHost = host?.trim()?.lowercase().orEmpty()
            if (targetHost.isBlank()) return@withLock false
            val credentials = credentialSource.gitCredentialsFor(platformId, host)
            withContext(Dispatchers.IO) {
                try {
                    val newLines = credentials.map { c ->
                        "https://${enc(c.username)}:${enc(c.token)}@${c.host}"
                    }

                    // 上传 credential helper 脚本（本地由 ContainerInstaller 提取），配置为唯一 helper；
                    // 服务器上没有 App，用 HULICODE_CRED_NO_PROMPT 让未命中时直接空退出而非等待弹窗。
                    containerInstaller.extractCredentialHelper()
                    val helperScript = com.hulicode.core.security.HostPrivateDir.privateFile(containerInstaller.hulicodeDir, "git-credential-hulicode").readText()
                    check(helperScript.isNotBlank()) { "Git credential helper is empty" }
                    val remoteHelperScript = helperScript.replaceFirst(
                        "#!/bin/sh\n",
                        "#!/bin/sh\nexport HULICODE_CRED_NO_PROMPT=1\n"
                    )

                    connection.withSftpChannel { sftp ->
                        sftp.mkdirs(hulicodeDir)
                        fileWriter.write(sftp, "$hulicodeDir/git-credential-hulicode", remoteHelperScript.toByteArray(Charsets.UTF_8), executable = true)
                        // 按 host 合并：只替换目标 host 的行，保留其他 host；
                        // 目标无匹配凭据时只移除该 host 行，不清空整个文件。
                        val existing = readRemoteCreds(sftp, "$hulicodeDir/git-credentials")
                        val kept = existing.lineSequence()
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .filter { lineHost(it) != targetHost }
                            .toList()
                        val merged = (kept + newLines).joinToString("\n")
                            .let { if (it.isNotEmpty()) "$it\n" else "" }
                        fileWriter.write(sftp, "$hulicodeDir/git-credentials", encodeCreds(merged).toByteArray(Charsets.UTF_8))

                        val credentialConfig = buildString {
                            append("[credential]\n")
                            append("    helper = !HULICODE_CRED_NO_PROMPT=1 $hulicodeDir/git-credential-hulicode\n")
                        }
                        fileWriter.write(sftp, "$hulicodeDir/gitconfig.credential", credentialConfig.toByteArray(Charsets.UTF_8))
                    }
                    connection.gitCredentialWorkspaceRoots = connection.gitCredentialWorkspaceRoots + wsRoot
                    FileLogger.i(TAG, "已注入 ${credentials.size} 条 git 凭据到远程 $hulicodeDir（限定 $wsRoot/，平台=$platformId 主机=$host）")
                    true
                } catch (e: Exception) {
                    FileLogger.w(TAG, "注入 git 凭据到远程失败", e)
                    false
                }
            }
        }

    /** 撤销注入；语义见 [RemoteSshConnection.removeGitCredentialConfig]。 */
    suspend fun remove(): Boolean = credentialSyncMutex.withLock {
        // 先停用当前进程的环境注入；远程文件删除失败也不能继续使用旧凭据。
        connection.gitCredentialWorkspaceRoots = emptySet()
        val home = connection.remoteHome ?: return@withLock false
        if (connection.execClient == null) return@withLock false
        val hulicodeDir = home.trimEnd('/') + "/.hulicode"
        withContext(Dispatchers.IO) {
            try {
                connection.withSftpChannel { sftp ->
                    listOf("gitconfig.credential", "git-credentials", "git-credential-hulicode").forEach { name ->
                        val path = "$hulicodeDir/$name"
                        if (sftp.statExistence(path) != null) {
                            // 先覆写再删：直接 rm 后内容仍可能留在服务器
                            // 文件系统空闲块里被恢复，凭据文件尤其如此。
                            runCatching {
                                fileWriter.write(sftp, path, ByteArray(0))
                            }
                            sftp.rm(path)
                        }
                    }
                }
                FileLogger.i(TAG, "已撤销远程 git 凭据注入")
                true
            } catch (e: Exception) {
                FileLogger.w(TAG, "撤销远程 git 凭据注入失败", e)
                false
            }
        }
    }

    /**
     * 生成命令环境前缀；语义见 [RemoteSshConnection.gitCredentialEnvironmentPrefix]。
     *
     * 安全钉死（[GitCommandGuard.agentEnvConfigOverrides]，与容器共用
     * 同一份清单）无条件注入：即使未注入凭据，agent 自动放行的
     * git log 也不能被远程仓库 config 的 log.showSignature/
     * gpg.*.program 等单值执行键触发无审批执行，GIT_PAGER=cat 覆盖
     * pager.<cmd> 通配族。credential.helper 重置 + includeIf 只在
     * 已注入凭据的工作区内追加，不清掉服务器用户自己的 helper。
     */
    fun environmentPrefix(workspacePath: String? = null): String {
        val roots = connection.gitCredentialWorkspaceRoots
        val selected = if (workspacePath == null) {
            roots.sorted()
        } else {
            val target = workspacePath.trimEnd('/')
            roots.filter { target == it || target.startsWith("$it/") }.sorted()
        }
        val home = connection.remoteHome?.trimEnd('/')
        val withCredential = selected.isNotEmpty() && home != null
        // 凭据链保持原机制：先空值重置，再经 includeIf 文件挂自己的
        // helper（不在 env 里重复挂，避免 helper 被调用两次）。
        val fixed = (if (withCredential) listOf("credential.helper" to "") else emptyList()) +
            GitCommandGuard.agentEnvConfigOverrides(null)
        val includeIf = if (withCredential) {
            selected.map { wsRoot ->
                "includeIf.gitdir:$wsRoot/.path" to "$home/.hulicode/gitconfig.credential"
            }
        } else {
            emptyList()
        }
        val pairs = fixed + includeIf
        // 不无条件覆盖用户已有的 GIT_CONFIG_*：服务器用户自己导出的
        // 配置对（代理/署名等）保留，本前缀的键追加在其后（同键后者
        // 胜出，安全钉死仍盖过用户同键）。已有 COUNT 须先消毒再进
        // 算术展开：非纯数字/过长一律按 0 处理，防 bash 算术注入
        // （如 a[$(cmd)]）与超大计数。临时变量用后 unset。
        return buildString {
            append("__hulicode_git_config_base=0; ")
            append("case \"\${GIT_CONFIG_COUNT:-}\" in ''|*[!0-9]*|?????*) ;; ")
            append("*) __hulicode_git_config_base=\$GIT_CONFIG_COUNT;; esac; ")
            append("export GIT_PAGER=cat; ")
            append("export GIT_CONFIG_COUNT=\$((__hulicode_git_config_base + ${pairs.size})); ")
            pairs.forEachIndexed { index, (key, value) ->
                append("export GIT_CONFIG_KEY_\$((__hulicode_git_config_base + $index))=")
                append(shellQuote(key))
                append("; export GIT_CONFIG_VALUE_\$((__hulicode_git_config_base + $index))=")
                append(shellQuote(value))
                append("; ")
            }
            append("unset __hulicode_git_config_base; ")
        }
    }

    /** URLEncoder 把空格编成 +，helper 的 URL 解码不还原 +；改编 %20。 */
    private fun enc(part: String): String =
        java.net.URLEncoder.encode(part, "UTF-8").replace("+", "%20")

    private fun lineHost(line: String): String =
        line.substringAfterLast('@', "").trim().lowercase()

    /** 读回远程已有凭据（混淆编码逆过程）；不存在/损坏返回空。 */
    private fun readRemoteCreds(sftp: net.schmizz.sshj.sftp.SFTPClient, path: String): String {
        if (sftp.statExistence(path) == null) return ""
        val size = sftp.size(path)
        if (size <= 0 || size > 256 * 1024) return ""
        val bytes = ByteArray(size.toInt())
        sftp.open(path).use { file ->
            var offset = 0
            while (offset < bytes.size) {
                val read = file.read(offset.toLong(), bytes, offset, bytes.size - offset)
                if (read <= 0) break
                offset += read
            }
        }
        val encoded = String(bytes, Charsets.UTF_8).trim()
        if (encoded.isEmpty()) return ""
        return runCatching {
            String(
                android.util.Base64.decode(encoded.reversed(), android.util.Base64.NO_WRAP),
                Charsets.UTF_8
            )
        }.getOrDefault("")
    }

    /** 与 app 侧一致的编码：base64 后整体反转（属混淆，非加密）。 */
    private fun encodeCreds(plain: String): String =
        android.util.Base64.encodeToString(plain.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP).reversed()
}
