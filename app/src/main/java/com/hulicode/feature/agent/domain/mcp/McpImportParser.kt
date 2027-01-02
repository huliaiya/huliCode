package com.hulicode.feature.agent.domain.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * 粘贴文本导入解析：用户把别处给的 MCP 配置 / 提示词整段发过来时，
 * 自动识别远程 HTTP 与本地 stdio，不把远程地址桥接成本地命令。
 *
 * 支持：标准 `{"mcpServers": {...}}`、单 server 对象、名称到配置的映射、
 * 代码围栏或说明文字中夹带的 JSON、纯 URL（可带 Authorization 行）、
 * 本地命令一行（如 `npx -y pkg`、`/root/.btmcp/bin/btmcp serve`）。
 */
object McpImportParser {
    private val JSON = Json { ignoreUnknownKeys = true; isLenient = true }
    private val HTTP_URL = Regex("https?://[^\\s\"'<>`]+", RegexOption.IGNORE_CASE)
    private val WRAPPERS = listOf("mcp-remote", "mcp-proxy", "supergateway", "mcp-server-proxy")
    private val COMMAND_HEADS = setOf(
        "npx", "uvx", "node", "python", "python3", "bunx", "pnpm", "yarn", "deno", "docker", "java"
    )

    fun parseText(raw: String, defaultName: String? = null): List<McpServerConfig> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()
        // GitHub 官方端点补默认 OAuth 开关：其授权服务器不支持动态注册，
        // 连接靠复用凭证页一键授权令牌，没有 auth 开关只会 401。
        parseJsonCandidates(text, defaultName).takeIf { it.isNotEmpty() }
            ?.let { return it.map(McpPresets::withDefaultGitHubAuth) }
        return parsePlainText(text, defaultName).map(McpPresets::withDefaultGitHubAuth)
    }

    private fun parseJsonCandidates(text: String, defaultName: String?): List<McpServerConfig> {
        for (candidate in jsonCandidates(text)) {
            val root = runCatching { JSON.parseToJsonElement(candidate) }.getOrNull() ?: continue
            val servers = when (root) {
                is JsonObject -> serversFromObject(root, defaultName)
                is JsonArray -> root.flatMap { item ->
                    (item as? JsonObject)?.let { serversFromObject(it, defaultName) } ?: emptyList()
                }
                else -> emptyList()
            }
            if (servers.isNotEmpty()) return servers.map(::unwrapRemoteWrapper)
        }
        return emptyList()
    }

    /** 依次尝试：整段、代码围栏内容、说明文字中平衡括号截出的 JSON 对象。 */
    private fun jsonCandidates(text: String): List<String> {
        val out = mutableListOf(text)
        Regex("```(?:json)?\\s*([\\s\\S]*?)```").findAll(text).forEach { out += it.groupValues[1].trim() }
        var i = 0
        while (i < text.length) {
            if (text[i] == '{') {
                balancedEnd(text, i)?.let { end -> out += text.substring(i, end + 1); i = end }
            }
            i++
        }
        return out.distinct()
    }

    private fun balancedEnd(text: String, start: Int): Int? {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            when {
                escaped -> escaped = false
                c == '\\' && inString -> escaped = true
                c == '"' -> inString = !inString
                inString -> Unit
                c == '{' -> depth++
                c == '}' -> if (--depth == 0) return i
            }
        }
        return null
    }

    private fun serversFromObject(root: JsonObject, defaultName: String?): List<McpServerConfig> {
        // 标准 mcpServers / servers 包裹
        for (key in listOf("mcpServers", "servers")) {
            val inner = root[key] as? JsonObject ?: continue
            val parsed = McpConfigParser.parse("""{"mcpServers":$inner}""", "McpImport")
            if (parsed.isNotEmpty()) return parsed
        }
        // 单 server：{"name":"bt-panel","url":...} 或 {"url":...} / {"command":...}
        if (root["url"] != null || root["command"] != null) {
            val name = (root["name"] as? JsonPrimitive)?.contentOrNull ?: defaultName ?: deriveName(root)
            val wrapped = JsonObject(mapOf(sanitizeName(name) to root))
            return McpConfigParser.parse("""{"mcpServers":$wrapped}""", "McpImport")
        }
        // 名称到配置的映射：{"bt-panel":{"url":...}}
        val entries = root.entries.filter { (_, v) ->
            v is JsonObject && (v["url"] != null || v["command"] != null)
        }
        if (entries.isNotEmpty()) {
            val wrapped = JsonObject(entries.associate { (k, v) -> sanitizeName(k) to v })
            return McpConfigParser.parse("""{"mcpServers":$wrapped}""", "McpImport")
        }
        return emptyList()
    }

    private fun deriveName(obj: JsonObject): String {
        val url = (obj["url"] as? JsonPrimitive)?.contentOrNull
        if (!url.isNullOrBlank()) return nameFromUrl(url)
        val command = (obj["command"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return command.substringAfterLast('/').ifBlank { "mcp-server" }
    }

    /** npx mcp-remote <url> 这类本地桥接还原为原生远程 HTTP，并提取 --header。 */
    private fun unwrapRemoteWrapper(server: McpServerConfig): McpServerConfig {
        if (!server.isStdio) return server
        val joined = (listOf(server.command.orEmpty()) + server.args).joinToString(" ")
        if (WRAPPERS.none { joined.contains(it, ignoreCase = true) }) return server
        val url = HTTP_URL.find(joined)?.value ?: return server
        val headers = server.headers.toMutableMap()
        server.args.forEachIndexed { index, arg ->
            val value = when {
                arg == "--header" || arg == "-H" -> server.args.getOrNull(index + 1)
                arg.startsWith("--header=") -> arg.removePrefix("--header=")
                else -> null
            }
            val sep = value?.indexOf(':') ?: -1
            if (value != null && sep > 0) {
                headers[value.substring(0, sep).trim()] = value.substring(sep + 1).trim()
            }
        }
        return McpServerConfig(
            name = server.name,
            url = url,
            type = if (joined.contains("sse", ignoreCase = true) &&
                !joined.contains("streamable", ignoreCase = true)
            ) McpTransportType.SSE else McpTransportType.STREAMABLE_HTTP,
            headers = headers,
            enabled = server.enabled,
            disabledTools = server.disabledTools
        )
    }


    /**
     * 选路候选提取：同一段配置/文档里同时出现远程地址、局域网地址与
     * 本地命令时，把全部候选交出来由 McpRouteSelector 排名探测
     * （远程 → 局域网 → 本地），不再只取第一个出现的形态。
     */
    fun extractHttpUrls(raw: String): List<String> =
        HTTP_URL.findAll(raw)
            .map { it.value.trimEnd('.', ',', '。', '，', ')', '）', ']', '】') }
            .distinct()
            .toList()

    /** 文本中的本地命令候选（桥接包装不算本地，远程地址已单独成候选）。 */
    fun extractLocalCandidate(raw: String, name: String): McpServerConfig? {
        val server = localCommandFromText(raw.trim(), name) ?: return null
        return if (unwrapRemoteWrapper(server).isStdio) server else null
    }

    private fun parsePlainText(text: String, defaultName: String?): List<McpServerConfig> {
        // 纯远程地址：说明文字里带 http(s) URL 就按远程处理，绝不桥接本地。
        HTTP_URL.find(text)?.value?.let { url ->
            val headers = mutableMapOf<String, String>()
            Regex("(?im)^\\s*Authorization\\s*:\\s*(.+)$").find(text)?.let {
                headers["Authorization"] = it.groupValues[1].trim()
            }
            return listOf(
                McpServerConfig(
                    name = sanitizeName(defaultName ?: nameFromUrl(url)),
                    url = url.trimEnd('.', ',', '。', '，'),
                    type = if (url.contains("/sse", ignoreCase = true)) {
                        McpTransportType.SSE
                    } else {
                        McpTransportType.STREAMABLE_HTTP
                    },
                    headers = headers
                )
            )
        }
        val local = localCommandFromText(text, defaultName) ?: return emptyList()
        return listOf(unwrapRemoteWrapper(local))
    }

    /** 本地命令一行：可选 KEY=value 环境变量前缀 + 命令 + 参数。 */
    private fun localCommandFromText(text: String, defaultName: String?): McpServerConfig? {
        val line = text.lineSequence().map { it.trim().removePrefix("$").trim() }
            .firstOrNull { candidate ->
                val tokens = tokenize(candidate)
                val head = tokens.firstOrNull { !it.contains('=') || it.startsWith("/") } ?: return@firstOrNull false
                head in COMMAND_HEADS || head.startsWith("/") || head.startsWith("./")
            } ?: return null
        val tokens = tokenize(line).toMutableList()
        val env = mutableMapOf<String, String>()
        while (tokens.isNotEmpty() && Regex("[A-Za-z_][A-Za-z0-9_]*=.*").matches(tokens.first())) {
            val (k, v) = tokens.removeAt(0).split("=", limit = 2)
            env[k] = v
        }
        if (tokens.isEmpty()) return null
        val command = tokens.removeAt(0)
        return McpServerConfig(
            name = sanitizeName(defaultName ?: command.substringAfterLast('/').ifBlank { "mcp-server" }),
            command = command,
            args = tokens,
            env = env
        )
    }

    private fun tokenize(line: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        for (c in line) {
            when {
                quote != null -> if (c == quote) quote = null else current.append(c)
                c == '"' || c == '\'' -> quote = c
                c.isWhitespace() -> if (current.isNotEmpty()) {
                    tokens += current.toString(); current.clear()
                }
                else -> current.append(c)
            }
        }
        if (current.isNotEmpty()) tokens += current.toString()
        return tokens
    }

    private fun nameFromUrl(url: String): String {
        val host = url.substringAfter("://").substringBefore('/').substringBefore(':')
        return host.substringBefore('.').ifBlank { "mcp-server" }
    }

    fun sanitizeName(name: String): String {
        val cleaned = name.trim().replace(Regex("[^A-Za-z0-9_-]+"), "-").trim('-', '_')
        return cleaned.ifBlank { "mcp-server" }
    }
}
