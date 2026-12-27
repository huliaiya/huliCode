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

    fun isTrusted(server: McpServerConfig, trustedFingerprints: Set<String>): Boolean =
        fingerprint(server) in trustedFingerprints
}
