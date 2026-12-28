package com.hulicode.feature.agent.domain.mcp

import java.net.URI

/**
 * 内置 MCP 预设：点选后预填编辑页，用户确认作用域并完成授权/保存后才生效，
 * 不会未经确认直接写入配置或连接。
 */
object McpPresets {
    /** GitHub 官方远程 MCP 的主机：凭据复用只认这个精确主机，防令牌发往仿冒端点。 */
    const val GITHUB_MCP_HOST = "api.githubcopilot.com"

    /**
     * GitHub 官方 MCP Server（https://github.com/github/github-mcp-server）的远程托管端点。
     * Streamable HTTP，默认开启 OAuth 开关。
     *
     * 注意 GitHub 授权服务器（github.com/login/oauth）不支持动态客户端注册（DCR），
     * 通用 MCP OAuth 流程在这里必然失败（「不支持动态注册，请填写 client_id」）。
     * 因此本预设不走浏览器 OAuth：连接时复用「凭证」页 GitHub 一键授权
     * （hulicode-app 设备码流）的令牌，见 McpManager 的凭据复用逻辑；
     * 用户只需先在凭证页完成一键授权并安装 hulicode-app。
     * 也可在编辑页改用请求头 `Authorization: Bearer <PAT>` 并关闭 OAuth，
     * 或在高级认证选项填自己注册的 GitHub App / OAuth App 的 client_id 走浏览器授权。
     */
    val github: McpServerConfig = McpServerConfig(
        name = "github",
        url = "https://api.githubcopilot.com/mcp/",
        type = McpTransportType.STREAMABLE_HTTP,
        auth = McpAuthConfig(type = McpAuthConfig.TYPE_OAUTH)
    )

    /**
     * 是否 GitHub 官方远程 MCP 端点（含 /mcp/readonly、/mcp/x/<toolset> 等官方变体路径）。
     * 只认 https + 精确主机 + 默认端口 + 无 userinfo：凭据令牌只发往 GitHub 官方主机，
     * 仿冒域名、明文 http、带账号信息的 URL 一律不算。
     */
    fun isGitHubOfficialEndpoint(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.userInfo != null) return false
        if (!uri.host.equals(GITHUB_MCP_HOST, ignoreCase = true)) return false
        if (uri.port != -1 && uri.port != 443) return false
        val path = uri.rawPath.orEmpty().trimEnd('/')
        return path == "/mcp" || path.startsWith("/mcp/")
    }

    /**
     * 该配置是否走「复用凭证页 GitHub 一键授权令牌」：
     * 官方端点 + OAuth 开关开启（auth 非空）+ 未填自有 client_id（填了走浏览器 OAuth）
     * + 未显式配 Authorization 请求头（配了以请求头为准）。
     */
    fun usesGitHubCredentialReuse(cfg: McpServerConfig): Boolean =
        !cfg.isStdio &&
            cfg.auth != null &&
            cfg.auth.clientId.isNullOrBlank() &&
            cfg.headers.keys.none { it.equals("Authorization", ignoreCase = true) } &&
            isGitHubOfficialEndpoint(cfg.url)

    /**
     * 导入 / AI 添加时给 GitHub 官方端点补默认 OAuth 开关：
     * 没有它连接只会 401 且编辑页还要用户手动开；补上后凭据复用直接生效。
     * 已有 auth 或已配 Authorization 请求头时原样返回，不覆盖用户选择。
     */
    fun withDefaultGitHubAuth(cfg: McpServerConfig): McpServerConfig =
        if (!cfg.isStdio && cfg.auth == null &&
            cfg.headers.keys.none { it.equals("Authorization", ignoreCase = true) } &&
            isGitHubOfficialEndpoint(cfg.url)
        ) {
            cfg.copy(auth = McpAuthConfig(type = McpAuthConfig.TYPE_OAUTH))
        } else {
            cfg
        }
}
