package com.hulicode.feature.agent.domain.mcp

/**
 * 内置 MCP 预设：点选后预填编辑页，用户确认作用域并完成授权/保存后才生效，
 * 不会未经确认直接写入配置或连接。
 */
object McpPresets {
    /**
     * GitHub 官方 MCP Server（https://github.com/github/github-mcp-server）的远程托管端点。
     * Streamable HTTP，默认走 OAuth；也可在编辑页改用请求头
     * `Authorization: Bearer <PAT>` 并关闭 OAuth。
     */
    val github: McpServerConfig = McpServerConfig(
        name = "github",
        url = "https://api.githubcopilot.com/mcp/",
        type = McpTransportType.STREAMABLE_HTTP,
        auth = McpAuthConfig(type = McpAuthConfig.TYPE_OAUTH)
    )
}
