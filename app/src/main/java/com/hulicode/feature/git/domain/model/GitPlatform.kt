package com.hulicode.feature.git.domain.model

/**
 * 预置代码托管平台。平台差异（默认分支、网页链接、令牌申请入口）集中在这里，
 * 其余业务只按 [GitPlatform] 取值，不再散落判断域名。
 */
enum class GitPlatform(
    val id: String,
    val displayName: String,
    val defaultHost: String,
    val defaultBranch: String,
    /** 令牌创建页面路径（相对 `https://host`）；null 表示平台没有稳定入口，UI 隐藏按钮。 */
    val tokenCreatePath: String?,
    /** 一句话说明：去哪勾哪些权限。 */
    val tokenScopeHint: String,
    val supportsDeviceFlow: Boolean = false
) {
    GITHUB(
        id = "github",
        displayName = "GitHub",
        defaultHost = "github.com",
        defaultBranch = "main",
        tokenCreatePath = "/settings/tokens/new?scopes=repo,workflow,read:org&description=HuliCode",
        tokenScopeHint = "在 GitHub 创建 Personal access token（classic），勾选 repo 与 workflow 权限",
        supportsDeviceFlow = true
    ),
    GITEE(
        id = "gitee",
        displayName = "Gitee（码云）",
        defaultHost = "gitee.com",
        defaultBranch = "master",
        tokenCreatePath = "/profile/personal_access_tokens",
        tokenScopeHint = "在 Gitee 设置 → 私人令牌中新建令牌，勾选 projects、pull_requests、user_info 权限"
    ),
    GITLAB(
        id = "gitlab",
        displayName = "GitLab",
        defaultHost = "gitlab.com",
        defaultBranch = "main",
        tokenCreatePath = "/-/user_settings/personal_access_tokens",
        tokenScopeHint = "在 GitLab 创建 Personal access token，勾选 api、read_repository、write_repository 权限"
    ),
    GITCODE(
        id = "gitcode",
        displayName = "GitCode",
        defaultHost = "gitcode.com",
        defaultBranch = "main",
        tokenCreatePath = "/-/user_settings/personal_access_tokens",
        tokenScopeHint = "在 GitCode 创建个人访问令牌，勾选 api、read_repository、write_repository 权限"
    ),
    BITBUCKET(
        id = "bitbucket",
        displayName = "Bitbucket",
        defaultHost = "bitbucket.org",
        defaultBranch = "main",
        tokenCreatePath = "/account/settings/app-passwords/",
        tokenScopeHint = "在 Bitbucket 创建 App password，勾选 repositories:read、repositories:write 权限"
    ),
    CODING(
        id = "coding",
        displayName = "Coding",
        defaultHost = "e.coding.net",
        defaultBranch = "master",
        tokenCreatePath = null,
        tokenScopeHint = "在 Coding 个人设置 → 访问令牌中创建令牌，勾选项目读取与代码推送权限"
    ),
    GITEA(
        id = "gitea",
        displayName = "自建 Gitea / Forgejo",
        defaultHost = "",
        defaultBranch = "main",
        tokenCreatePath = "/user-settings/applications",
        tokenScopeHint = "在 Gitea / Forgejo 个人设置 → 应用 → 生成令牌，勾选 repository 全部权限"
    ),
    GENERIC(
        id = "generic",
        displayName = "通用 Git 仓库",
        defaultHost = "",
        defaultBranch = "main",
        tokenCreatePath = null,
        tokenScopeHint = "使用托管平台提供的访问令牌或密码，按平台要求勾选仓库读写权限"
    );

    /** 该平台可用于识别 URL 的主机名（统一小写）。自建与通用平台不参与自动识别。 */
    fun knownHosts(): List<String> = when (this) {
        GITHUB -> listOf("github.com", "www.github.com")
        GITEE -> listOf("gitee.com", "www.gitee.com")
        GITLAB -> listOf("gitlab.com", "www.gitlab.com")
        GITCODE -> listOf("gitcode.com", "gitcode.net", "www.gitcode.com")
        BITBUCKET -> listOf("bitbucket.org", "www.bitbucket.org")
        CODING -> listOf("coding.net", "e.coding.net", "devops.coding.net")
        GITEA, GENERIC -> emptyList()
    }

    /** 该平台是否提供令牌创建页面（自建平台需用户先填写域名）。 */
    val hasTokenCreatePage: Boolean get() = tokenCreatePath != null

    companion object {
        fun fromId(id: String?): GitPlatform =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: GENERIC

        /** 按主机名识别平台；无法识别的返回 null（调用方显示为通用 Git 仓库，不报错）。 */
        fun detect(host: String): GitPlatform? {
            val clean = host.trim().lowercase().substringBefore(':')
            if (clean.isBlank()) return null
            entries.forEach { platform ->
                if (clean in platform.knownHosts()) return platform
            }
            if (clean.contains("gitea") || clean.contains("forgejo")) return GITEA
            return null
        }
    }
}
