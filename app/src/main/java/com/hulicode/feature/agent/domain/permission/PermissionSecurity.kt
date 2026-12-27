package com.hulicode.feature.agent.domain.permission

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 敏感工具参数的统一防护：插件 hook / 代审核 / 参数预览看到的都是脱敏副本；
 * 凭据与配置类工具的参数不允许被 hook 改写或委托执行（只能拒绝），
 * 否则插件可把明文 secret 换成自己的值、或把配置改到攻击者端点。
 */
object SensitiveToolArguments {

    const val MASK = "••••"

    /** 参数不可被插件 hook 改写、不可委托、不可被代审核放行的工具。 */
    val IMMUTABLE_TOOLS = setOf(
        "manageCredentials",
        "manageMcp",
        "appControl",
        "Shizuku",
        "Root",
        "PhoneControl"
    )

    fun isImmutable(toolName: String): Boolean = toolName in IMMUTABLE_TOOLS

    private val SENSITIVE_KEY = Regex(
        "(?i)(secret|password|passwd|pwd|token|api[_-]?key|private[_-]?key|credential|authorization|cookie|session[_-]?key|access[_-]?key)"
    )

    /** 递归脱敏：敏感键名的值、嵌套对象/数组、以及本身是 JSON 字符串的 config 参数。 */
    fun redact(toolName: String, arguments: JsonObject): JsonObject =
        JsonObject(arguments.mapValues { (key, value) -> redactEntry(toolName, arguments, key, value) })

    fun redactElement(toolName: String, value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.mapValues { (k, v) ->
            if (SENSITIVE_KEY.containsMatchIn(k)) JsonPrimitive(MASK) else redactElement(toolName, v)
        })
        is JsonArray -> JsonArray(value.map { redactElement(toolName, it) })
        else -> value
    }

    private fun redactEntry(
        toolName: String,
        arguments: Map<String, JsonElement>,
        key: String,
        value: JsonElement
    ): JsonElement {
        if (SENSITIVE_KEY.containsMatchIn(key)) return JsonPrimitive(MASK)
        // appControl set_setting 的 value 是否敏感取决于 key 参数（如 proxy.password）。
        if (toolName == "appControl" && key == "value") {
            val settingKey = (arguments["key"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            if (SENSITIVE_KEY.containsMatchIn(settingKey)) return JsonPrimitive(MASK)
        }
        // manageMcp 的 headers/env 整表可能含令牌；config 原文里可能嵌 Authorization。
        if (toolName == "manageMcp" && (key == "headers" || key == "env")) {
            return redactElement(toolName, value)
        }
        val primitive = value as? JsonPrimitive
        if (primitive != null && primitive.isString && key == "config") {
            val parsed = runCatching { Json.parseToJsonElement(primitive.content) }.getOrNull()
            if (parsed != null) return JsonPrimitive(redactElement(toolName, parsed).toString())
            // 解析不了的配置原文（可能含令牌）整体掩码，不原样外发。
            if (toolName in IMMUTABLE_TOOLS) return JsonPrimitive(MASK)
        }
        return redactElement(toolName, value)
    }
}

/**
 * 项目授权文件（`.hulicode/permissions.json`）的路径规范化判定。
 * 旧实现只做小写 contains，`./.hulicode//permissions.json`、
 * `.hulicode/x/../permissions.json`、引号拼接 `permissions.jso''n`、
 * `cd .hulicode && echo > permissions.json`、通配 `permissions.*` 都能绕过。
 */
object PermissionFileGuard {

    private const val DIR = ".hulicode"
    private const val FILE = "permissions.json"

    /** 单个路径参数是否指向授权文件（词法规范化后判定）。 */
    fun isPermissionFilePath(raw: String): Boolean {
        val normalized = normalizePath(raw)
        return normalized == "$DIR/$FILE" || normalized.endsWith("/$DIR/$FILE")
    }

    /** shell 命令是否触及授权文件：规范化整串后做多种形态匹配。 */
    fun commandTouchesPermissionFile(command: String): Boolean {
        val normalized = normalizeCommand(command)
        if (normalized.contains("$DIR/$FILE")) return true
        // cd .hulicode 后写裸文件名 / 通配形态。
        val mentionsDir = normalized.contains(DIR)
        if (!mentionsDir) return false
        if (Regex("""(?<![\w.-])permissions\.json(?![\w.-])""").containsMatchIn(normalized)) return true
        if (Regex("""permissions\.(?:\*|j\*|js\*|jso\*|\?)""").containsMatchIn(normalized)) return true
        if (Regex("""\.hulicode/\*""").containsMatchIn(normalized)) return true
        return false
    }

    /**
     * 路径规范化：百分号解码（可重复编码）、反斜杠转斜杠、去引号、
     * 折叠重复斜杠与 `.`、词法解析 `..`、展开 `~`/`$HOME` 前缀为占位段。
     */
    fun normalizePath(raw: String): String {
        var s = raw.trim().trim('"', '\'')
        repeat(3) {
            val decoded = percentDecode(s)
            if (decoded == s) return@repeat
            s = decoded
        }
        s = s.replace('\\', '/').lowercase()
        s = s.removePrefix("~/").removePrefix("\$home/").removePrefix("\${home}/")
        val parts = ArrayDeque<String>()
        for (part in s.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty() && parts.last() != "..") parts.removeLast() else parts.addLast("..")
                else -> parts.addLast(part)
            }
        }
        return parts.joinToString("/")
    }

    private fun normalizeCommand(command: String): String {
        var s = command
        repeat(3) {
            val decoded = percentDecode(s)
            if (decoded == s) return@repeat
            s = decoded
        }
        // 去掉引号与反斜杠转义，合并 'permissions.jso''n'、permissions\.json 等拼接形态。
        s = s.replace("\\", "").replace("'", "").replace("\"", "").replace("`", "")
        s = s.lowercase()
        // 对命令中每个路径状 token 做词法规范化（折叠 //、/./、x/../）。
        return s.split(Regex("""([\s;|&<>()]+)""")).joinToString(" ") { token ->
            if (token.contains('/')) normalizePath(token) else token
        }
    }

    private fun percentDecode(s: String): String {
        if (!s.contains('%')) return s
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val hex = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    out.append(hex.toChar())
                    i += 3
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }
}
