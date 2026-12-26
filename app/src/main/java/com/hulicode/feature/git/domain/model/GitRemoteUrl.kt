package com.hulicode.feature.git.domain.model

import java.net.URLEncoder

/**
 * 解析后的 Git 远程地址：平台、主机、端口、所有者路径与仓库名。
 * 兼容 HTTPS / HTTP / SSH（`ssh://` 与 `git@host:path` 两种）/ git 协议，带端口、末尾带或不带 `.git`。
 */
data class GitRemoteRef(
    val raw: String,
    val platform: GitPlatform,
    val host: String,
    val port: Int?,
    /** 原始传输协议：https / http / ssh / git。 */
    val scheme: String,
    /** SSH 登录用户名（如 git）；HTTPS 内嵌的凭据不保留。 */
    val sshUser: String?,
    /** 完整路径（GitLab 子组形如 group/sub/repo）。 */
    val path: String,
    val owner: String,
    val repoName: String
) {
    /** 主机键：host（非默认端口带 :port），用于凭证匹配。 */
    val hostKey: String
        get() = if (port != null && !isDefaultPort(scheme, port)) "$host:$port" else host

    /** 网页访问基地址：保留 http(s) 的端口，SSH 地址使用 https 且不带 SSH 端口。 */
    val webBaseUrl: String
        get() {
            val useHttp = scheme == "http"
            val keepPort = (scheme == "https" || scheme == "http") && port != null &&
                !isDefaultPort(scheme, port)
            return buildString {
                append(if (useHttp) "http" else "https")
                append("://")
                append(host)
                if (keepPort) append(":").append(port)
            }
        }

    val repositoryUrl: String
        get() = "$webBaseUrl/$path"

    val httpsUrl: String
        get() = "$repositoryUrl.git"

    val sshUrl: String
        get() = "git@$host:$path.git"

    val displayName: String get() = if (repoName.isNotBlank()) repoName else path.ifBlank { host }

    /** 提交详情网页地址；平台未定义规则时返回 null。 */
    fun commitUrl(hash: String): String? {
        if (hash.isBlank()) return null
        return when (platform) {
            GitPlatform.GITHUB, GitPlatform.GITEE, GitPlatform.GITEA ->
                "$repositoryUrl/commit/${enc(hash)}"
            GitPlatform.GITLAB, GitPlatform.GITCODE ->
                "$repositoryUrl/-/commit/${enc(hash)}"
            GitPlatform.BITBUCKET ->
                "$repositoryUrl/commits/${enc(hash)}"
            GitPlatform.CODING, GitPlatform.GENERIC -> null
        }
    }

    /** 分支网页地址；平台未定义规则时返回 null。 */
    fun branchUrl(branch: String): String? {
        if (branch.isBlank()) return null
        return when (platform) {
            GitPlatform.GITHUB, GitPlatform.GITEE ->
                "$repositoryUrl/tree/${enc(branch)}"
            GitPlatform.GITLAB, GitPlatform.GITCODE ->
                "$repositoryUrl/-/tree/${enc(branch)}"
            GitPlatform.BITBUCKET ->
                "$repositoryUrl/src/${enc(branch)}"
            GitPlatform.GITEA ->
                "$repositoryUrl/src/branch/${enc(branch)}"
            GitPlatform.CODING, GitPlatform.GENERIC -> null
        }
    }

    /** 创建合并请求的跳转地址（GitHub Pull Request / Gitee、GitLab Merge Request）；不支持返回 null。 */
    fun mergeRequestUrl(sourceBranch: String, targetBranch: String): String? {
        if (sourceBranch.isBlank() || targetBranch.isBlank()) return null
        return when (platform) {
            GitPlatform.GITHUB, GitPlatform.GITEE, GitPlatform.GITEA ->
                "$repositoryUrl/compare/${enc(targetBranch)}...${enc(sourceBranch)}"
            GitPlatform.GITLAB, GitPlatform.GITCODE ->
                "$repositoryUrl/-/merge_requests/new?merge_request%5Bsource_branch%5D=${enc(sourceBranch)}" +
                    "&merge_request%5Btarget_branch%5D=${enc(targetBranch)}"
            GitPlatform.BITBUCKET ->
                "$repositoryUrl/pull-requests/new?source=${enc(sourceBranch)}&dest=${enc(targetBranch)}"
            GitPlatform.CODING, GitPlatform.GENERIC -> null
        }
    }

    /** 令牌创建页地址；平台没有入口或主机为空时返回 null。 */
    fun tokenCreateUrl(): String? {
        val path = platform.tokenCreatePath ?: return null
        if (host.isBlank()) return null
        return "$webBaseUrl$path"
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun isDefaultPort(scheme: String, port: Int): Boolean =
        (scheme == "https" && port == 443) ||
            (scheme == "http" && port == 80) ||
            (scheme == "ssh" && port == 22)
}

object GitRemoteUrlParser {
    /**
     * 解析任意 Git 远程地址。识别不了平台时返回 [GitPlatform.GENERIC]（不报错、不拒绝克隆），
     * 只有连主机与仓库路径都解析不出来时才返回 null。
     *
     * @param platformOverride 用户手动选择的平台（自建 Gitea、GitLab 私有部署等），优先于自动识别。
     */
    fun parse(raw: String, platformOverride: GitPlatform? = null): GitRemoteRef? {
        val text = raw.trim()
        if (text.isBlank()) return null
        val scp = Regex("^([^@/\\s]+)@([^:/\\s]+):(.+)$").matchEntire(text)
        if (scp != null) {
            val sshUser = scp.groupValues[1]
            val host = scp.groupValues[2].lowercase()
            val path = normalizePath(scp.groupValues[3]) ?: return null
            return buildRef(text, host, null, "ssh", sshUser, path, platformOverride)
        }
        val url = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*)://(?:([^@/\\s]+)@)?([^:/\\s]+)(?::(\\d+))?(/.*)?$").matchEntire(text)
        if (url == null) {
            // 无协议头的 `host/owner/repo`：按 HTTPS 兜底尝试。
            val slash = text.indexOf('/')
            if (slash <= 0) return null
            val hostPart = text.substring(0, slash).lowercase()
            val path = normalizePath(text.substring(slash + 1)) ?: return null
            return buildRef(text, hostPart, null, "https", null, path, platformOverride)
        }
        val scheme = url.groupValues[1].lowercase()
        val userInfo = url.groupValues[2].takeIf { it.isNotBlank() }
        val host = url.groupValues[3].lowercase()
        val port = url.groupValues[4].toIntOrNull()
        val path = normalizePath(url.groupValues[5]) ?: return null
        val sshUser = if (scheme.startsWith("ssh")) userInfo?.substringBefore(':') else null
        return buildRef(text, host, port, scheme, sshUser, path, platformOverride)
    }

    private fun normalizePath(raw: String): String? {
        var path = raw.trim().substringBefore('?').substringBefore('#')
        path = path.trim('/')
        if (path.endsWith(".git")) path = path.removeSuffix(".git")
        path = path.trim('/')
        if (path.isBlank() || !path.contains('/')) return null
        return path
    }

    private fun buildRef(
        raw: String,
        host: String,
        port: Int?,
        scheme: String,
        sshUser: String?,
        path: String,
        platformOverride: GitPlatform?
    ): GitRemoteRef? {
        if (host.isBlank()) return null
        val cleanHost = host.removePrefix("www.")
        val platform = platformOverride ?: GitPlatform.detect(cleanHost) ?: GitPlatform.GENERIC
        val segments = path.split('/').filter { it.isNotBlank() }
        if (segments.size < 2) return null
        val owner = segments.dropLast(1).joinToString("/")
        val repo = segments.last()
        return GitRemoteRef(
            raw = raw,
            platform = platform,
            host = cleanHost,
            port = port,
            scheme = scheme,
            sshUser = sshUser,
            path = path,
            owner = owner,
            repoName = repo
        )
    }

    /** 根据平台、主机、所有者/仓库名拼出标准 HTTPS 地址（添加远程时按平台填写用）。 */
    fun buildHttpsUrl(platform: GitPlatform, host: String, port: Int?, owner: String, repo: String): String? {
        val cleanHost = host.trim().lowercase().removePrefix("https://").removePrefix("http://").trimEnd('/')
        if (cleanHost.isBlank()) return null
        val cleanOwner = owner.trim().trim('/')
        val cleanRepo = repo.trim().trimEnd('/').removeSuffix(".git")
        if (cleanOwner.isBlank() || cleanRepo.isBlank()) return null
        val fullHost = if (port != null && port != 443 && port != 80) "$cleanHost:$port" else cleanHost
        return "https://$fullHost/$cleanOwner/$cleanRepo.git"
    }
}
