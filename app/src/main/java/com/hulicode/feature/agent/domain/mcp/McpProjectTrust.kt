package com.hulicode.feature.agent.domain.mcp

import java.security.MessageDigest

/**
 * 项目级 MCP 配置（`.hulicode/mcp.json`）的信任指纹。
 *
 * 项目配置随仓库走：打开一个不可信仓库不等于同意执行其中声明的 stdio command，
 * 也不等于同意把请求发往其中声明的 HTTP 端点（可能带 headers/env 凭据）。
 * 因此项目级 server 默认不自动连接，用户在设置页审阅并信任后才连接；
 * 信任按「工作区路径 + 本指纹」记录，配置任一执行相关字段被改动后指纹变化、自动失效，
 * 需要重新确认。全局配置与插件贡献是用户自己安装/填写的，不走此门控。
 */
object McpProjectTrust {

    /** 执行相关字段的规范化指纹：字段以长度前缀拼接，避免拼接歧义（如 args 边界挪移）。 */
    fun fingerprint(server: McpServerConfig): String {
        val canonical = StringBuilder()
        fun field(value: String?) {
            val v = value.orEmpty()
            canonical.append(v.length).append(':').append(v).append('\n')
        }
        fun mapField(map: Map<String, String>) {
            field(map.size.toString())
            map.toSortedMap().forEach { (k, v) -> field(k); field(v) }
        }
        field(server.name)
        field(server.url)
        field(server.type.name)
        mapField(server.headers)
        field(server.command)
        field(server.args.size.toString())
        server.args.forEach { field(it) }
        mapField(server.env)
        field(server.disabledTools.size.toString())
        server.disabledTools.sorted().forEach { field(it) }
        field(server.auth?.type)
        field(server.auth?.clientId)
        field(server.auth?.authServer)
        field(server.auth?.scopes?.size?.toString())
        server.auth?.scopes?.forEach { field(it) }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * HTTP 端点风险警告（审批/信任展示共用口径）：明文 http 会把 headers/
     * OAuth 令牌与工具参数明文外发；私网/回环/链路本地端点等于让宿主
     * 请求内网服务（SSRF 面），必须在批准前明示，不能只报一个 URL。
     */
    fun httpUrlWarnings(url: String): List<String> {
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return emptyList()
        val warnings = mutableListOf<String>()
        if (uri.scheme?.lowercase() == "http") {
            warnings += "plaintext http:// endpoint: headers, OAuth tokens and tool arguments are sent unencrypted"
        }
        val host = uri.host?.lowercase().orEmpty()
        if (host.isNotEmpty() && isPrivateOrLocalHost(host)) {
            warnings += "endpoint host is private/loopback/link-local: the app will connect to a local-network service"
        }
        if (!uri.rawUserInfo.isNullOrEmpty()) {
            warnings += "url contains userinfo credentials (hidden in this display)"
        }
        if (!uri.rawQuery.isNullOrEmpty()) {
            warnings += "url contains a query string (hidden in this display, may carry a token)"
        }
        return warnings
    }

    private fun isPrivateOrLocalHost(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") ||
            host.endsWith(".internal") || host.endsWith(".lan") || host.endsWith(".home") ||
            host == "metadata.google.internal" || host == "::1" || host == "::" ||
            host.startsWith("fe80:") || (host.startsWith("fc") && host.contains(':')) ||
            (host.startsWith("fd") && host.contains(':'))
        ) {
            return true
        }
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val (a, b) = octets[0] to octets[1]
        return a == 0 || a == 10 || a == 127 || (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) || (a == 169 && b == 254) ||
            (a == 100 && b in 64..127) || a >= 224
    }
    /**
     * 审批/信任展示转义：双引号包裹，控制字符 / bidi 覆盖 / 零宽 / 行分隔符
     * 一律写成 \uXXXX，杜绝伪造行、视觉欺骗与 args 边界混淆。
     */
    fun quoteForApproval(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when {
                ch == '"' -> append("\\\"")
                ch == '\\' -> append("\\\\")
                ch.isISOControl() || ch in '\u202A'..'\u202E' ||
                    ch in '\u2066'..'\u2069' || ch in '\u200B'..'\u200F' ||
                    ch == '\uFEFF' || ch == '\u2028' || ch == '\u2029' ->
                    append("\\u%04x".format(ch.code))
                else -> append(ch)
            }
        }
        append('"')
    }

    fun isTrusted(server: McpServerConfig, trustedFingerprints: Set<String>): Boolean =
        fingerprint(server) in trustedFingerprints
}
