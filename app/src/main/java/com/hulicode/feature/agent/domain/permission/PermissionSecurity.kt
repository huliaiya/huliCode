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

    /**
     * 插件可代批（代审核 ALLOW / 回传审批 once）的工具白名单。
     * 此前只要 ASK 可记忆插件就能自批——包括 Bash(python) 这类可记忆前缀、
     * writeFile、MCP/插件工具，插件往会话发一条消息即可自批执行任意命令，
     * 与「强制逐次确认不可代批」的防线不一致。宿主无法区分插件页面里用户
     * 点的允许与插件代码自动调用，故只放行低危工具，其余交回 App 内弹窗；
     * 插件拒绝（DENY/reject）不受此限。
     */
    private val PLUGIN_APPROVABLE_TOOLS = setOf(
        "todo", "goalStatus", "askUserQuestion", "loadSkill", "messageParent",
        "readFile", "list", "search", "glob", "viewImage"
    )

    fun isPluginApprovable(toolName: String): Boolean = toolName in PLUGIN_APPROVABLE_TOOLS

    private val SENSITIVE_KEY = Regex(
        "(?i)(secret|password|passwd|pwd|passphrase|passcode|verification[_-]?code|token|api[_-]?key|private[_-]?key|credential|authorization|cookie|session[_-]?key|access[_-]?key|auth|bearer|jwt|otp|totp|signing|webhook|dsn|connection[_-]?string|client[_-]?id|refresh|mnemonic|seed[_-]?phrase|one[_-]?time[_-]?code|cvv|cvc|ssn|social[_-]?security|iban|card[_-]?number|database[_-]?url|db[_-]?url|redis[_-]?url|amqp[_-]?url|mongodb[_-]?uri|smtp[_-]?pass|encryption[_-]?key|master[_-]?key|salt[_-]?key|signature|session[_-]?id|keystore|encryption)"
    )

    /** 整表掩码的字段：env/headers 的值任意命名都可能装令牌（如 {"FOO":"sk-..."}、
     *  {"X-Custom":"Bearer ..."}），只按敏感键名掩码必然漏。键名变体（extraHeaders、
     *  environmentVariables 等）按包含判定，见 [isMaskAllKey]。 */
    private val MASK_ALL_KEYS = setOf(
        "env", "headers", "environment", "cookies", "customheaders", "scriptparams"
    )

    private fun isMaskAllKey(key: String): Boolean {
        // 归一化去掉 _/-：script_params / custom-headers / extraEnv 等变体同样整表掩码。
        val lower = key.lowercase().replace("_", "").replace("-", "")
        return lower in MASK_ALL_KEYS || lower.endsWith("headers") ||
            lower.endsWith("header") || lower.endsWith("env") ||
            lower == "environmentvariables" || lower.endsWith("envvars")
    }

    /** 字符串值内嵌的凭据形态（命令/配置原文里的 Authorization、api_key=、sk- 等）。 */
    private val INLINE_SECRET = listOf(
        Regex("(?i)(authorization\\s*[:=]\\s*)(?:bearer|basic|token)?\\s*[^\\s\"',}]+"),
        Regex("(?i)((?:api[_-]?key|access[_-]?token|refresh[_-]?token|secret|password|passwd|passphrase|token|signature|signing[_-]?key|private[_-]?key|client[_-]?secret|webhook[_-]?secret)\\s*[:=]\\s*)[^\\s\"',}&]+"),
        // 空格分隔的 flag 形态：--token xxx / --api-key xxx / --key xxx。
        Regex("(?i)(--(?:api[_-]?key|access[_-]?key|access[_-]?token|token|secret|password|passwd|pwd|auth|credential|private[_-]?key|cookie|session|signature|key)(?:[-_][\\w]+)?\\s+)[^\\s\"',}]+"),
        // URL userinfo 与查询串凭据：https://user:pass@host、?key=xxx&signature=xxx。
        Regex("(?i)(https?://)[^\\s/@:\"']+:[^\\s/@\"']+@"),
        Regex("(?i)([?&][^=&#\\s]*(?:key|token|secret|signature|sig|password|auth|credential|session)[^=&#\\s]*=)[^\\s\"'&#}]+"),
        // JSON 键值对形态："password":"xxx" / 'api_key': 'xxx'（解析失败的配置原文兜底）。
        Regex("(?i)(\"?(?:api[_-]?key|access[_-]?key|access[_-]?token|secret|password|passwd|token|authorization|signature|private[_-]?key|cookie|session[_-]?id)\"?\\s*:\\s*\")[^\"]+(\")"),
        Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{8,}"),
        // Cookie 头与 webhook URL：路径段本身就是令牌，键名脱敏认不出。
        Regex("(?i)((?:set-)?cookie\\s*[:=]\\s*)[^\\s\"',}]+(?:;[^\\s\"',}]+)*"),
        Regex("(?i)(https://hooks\\.slack\\.com/services/)[^\\s\"']+"),
        Regex("(?i)(https://(?:discord(?:app)?\\.com)/api/webhooks/)[^\\s\"']+"),
        Regex("(?i)(api\\.telegram\\.org/bot)[0-9]+:[A-Za-z0-9_-]+"),
        Regex("(?i)((?:x-api-key|private-token|x-auth-token)\\s*[:=]\\s*)[^\\s\"',}]+"),
        Regex("\\bsk-[A-Za-z0-9_-]{8,}\\b"),
        Regex("\\bghp_[A-Za-z0-9]{8,}\\b"),
        Regex("\\bgithub_pat_[A-Za-z0-9_]{8,}\\b"),
        Regex("\\bxox[baprs]-[A-Za-z0-9-]{8,}\\b"),
        Regex("\\bAKIA[A-Z0-9]{16}\\b"),
        Regex("\\bglpat-[A-Za-z0-9_-]{8,}\\b"),
        Regex("\\bAIza[0-9A-Za-z_-]{20,}\\b"),
        Regex("\\bhf_[A-Za-z0-9]{8,}\\b"),
        Regex("\\bnpm_[A-Za-z0-9]{8,}\\b"),
        Regex("\\bpypi-[A-Za-z0-9_-]{8,}\\b"),
        // sshpass -p xxx / mysql -pxxx / curl -u user:pass 形态。
        Regex("(?i)(sshpass\\s+-p\\s*)[^\\s\"',}]+"),
        Regex("(?i)((?:curl|wget)\\s+(?:-u|--user)\\s+)[^\\s\"',}]+:[^\\s\"',}]+"),
        Regex("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{5,}\\b"),
        Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----")
    )

    fun redactInlineSecrets(text: String): String {
        var out = text
        for (pattern in INLINE_SECRET) {
            out = pattern.replace(out) { m ->
                val prefix = m.groupValues.getOrNull(1).orEmpty()
                val suffix = m.groupValues.getOrNull(2).orEmpty()
                    .takeIf { it.isNotEmpty() && m.value.endsWith(it) }.orEmpty()
                if (prefix.isNotEmpty() && m.value.startsWith(prefix)) prefix + MASK + suffix else MASK
            }
        }
        return out
    }

    /** URL 只保留 scheme://host[:port]/path，userinfo 与查询串整体去掉。 */
    fun redactUrlAuthority(raw: String): String {
        val trimmed = raw.trim()
        val uri = runCatching { java.net.URI(trimmed) }.getOrNull()
        if (uri == null || uri.scheme.isNullOrBlank() || uri.host.isNullOrBlank()) {
            return redactInlineSecrets(trimmed)
        }
        return buildString {
            append(uri.scheme).append("://").append(uri.host)
            if (uri.port > 0) append(":").append(uri.port)
            append(uri.path.orEmpty())
            if (!uri.query.isNullOrBlank()) append("?…")
        }
    }

    /** 递归脱敏：敏感键名的值、env/headers 整表、嵌套对象/数组、JSON 字符串 config、
     *  以及字符串值内嵌的凭据形态。 */
    fun redact(toolName: String, arguments: JsonObject): JsonObject =
        JsonObject(arguments.mapValues { (key, value) -> redactEntry(toolName, arguments, key, value) })

    fun redactElement(toolName: String, value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.mapValues { (k, v) ->
            when {
                SENSITIVE_KEY.containsMatchIn(k) -> JsonPrimitive(MASK)
                isMaskAllKey(k) -> maskAllValues(v)
                else -> redactElement(toolName, v)
            }
        })
        is JsonArray -> JsonArray(redactArray(toolName, value))
        is JsonPrimitive -> if (value.isString) {
            val redacted = redactInlineSecrets(value.content)
            if (redacted == value.content) value else JsonPrimitive(redacted)
        } else {
            value
        }
        else -> value
    }

    /**
     * 数组逐项脱敏，额外处理分开的 flag/值对：`["--token", "abc"]`、
     * `["-H", "X-Api-Key: abc"]`、`["Bearer", "abc"]`——值单独成项时
     * 内嵌正则认不出，此前 args 数组里的令牌原样外发给插件 hook。
     */
    private fun redactArray(toolName: String, value: JsonArray): List<JsonElement> {
        var maskNext = false
        var headerNext = false
        return value.map { element ->
            val text = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
            when {
                maskNext -> {
                    maskNext = false
                    JsonPrimitive(MASK)
                }
                headerNext -> {
                    headerNext = false
                    if (text != null && isSecretHeaderLine(text)) JsonPrimitive(MASK)
                    else redactElement(toolName, element)
                }
                else -> {
                    if (text != null) {
                        when {
                            text == "-H" || text.equals("--header", true) -> headerNext = true
                            text.equals("Bearer", true) || text.equals("Basic", true) ->
                                maskNext = true
                            SECRET_FLAG.matches(text) -> maskNext = true
                        }
                    }
                    redactElement(toolName, element)
                }
            }
        }
    }

    private val SECRET_FLAG = Regex(
        "(?i)--(?:api[-_]?key|access[-_]?key|access[-_]?token|token|secret|password|passwd|pwd|auth|credential|private[-_]?key|cookie|session|signature|key)(?:[-_][\\w]+)?"
    )

    private fun isSecretHeaderLine(text: String): Boolean {
        val colon = text.indexOf(':')
        if (colon <= 0) return false
        val name = text.substring(0, colon).trim().lowercase()
        return name == "authorization" || name == "cookie" || name == "set-cookie" ||
            SENSITIVE_KEY.containsMatchIn(name)
    }

    /** env/headers 整表：保留键名（插件需要知道结构），所有值掩码。 */
    private fun maskAllValues(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.mapValues { JsonPrimitive(MASK) })
        is JsonArray -> JsonArray(value.map { maskAllValues(it) })
        else -> JsonPrimitive(MASK)
    }

    private fun redactEntry(
        toolName: String,
        arguments: Map<String, JsonElement>,
        key: String,
        value: JsonElement
    ): JsonElement {
        if (SENSITIVE_KEY.containsMatchIn(key)) return JsonPrimitive(MASK)
        if (isMaskAllKey(key)) return maskAllValues(value)
        // 通用 value/text 字段在特定工具里就是明文凭据：manageCredentials 的 value、
        // 浏览器 fill 的 value 与 dialog prompt 的 text，此前键名不敏感直接外发。
        if (key == "value" && toolName in IMMUTABLE_TOOLS) return JsonPrimitive(MASK)
        if (toolName == "browser" && (key == "value" || key == "text")) {
            val action = (arguments["action"] as? JsonPrimitive)?.contentOrNull
            if (action in setOf("fill", "select", "dialog")) return JsonPrimitive(MASK)
        }
        // appControl set_setting 的 value 是否敏感取决于 key 参数（如 proxy.password）。
        if (toolName == "appControl" && key == "value") {
            val settingKey = (arguments["key"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val lowerKey = settingKey.lowercase()
            // push.* 端点 URL 的路径段本身常就是令牌，内嵌脱敏认不出，整值掩码；
            // 插件源/镜像 URL 可带令牌查询串与 userinfo，备份目录/SMTP 账号为 PII，
            // 同样不得明文进 preview/hook/落库（键名本身仍可见）。
            if (SENSITIVE_KEY.containsMatchIn(settingKey) ||
                lowerKey.startsWith("push.") ||
                lowerKey in setOf(
                    "plugins.customindexurls", "network.githubmirror",
                    "backup.autodirectoryuri", "proxy.username",
                    "appearance.backgroundimage", "terminal.fontpath"
                )
            ) {
                return JsonPrimitive(MASK)
            }
        }
        // URL 类参数（插件下载地址等）只保留 scheme://host/path，
        // userinfo 与查询串（常即令牌）不进 preview/hook/落库。
        if ((key.endsWith("_url") || key.endsWith("Url")) &&
            value is JsonPrimitive && value.isString
        ) {
            return JsonPrimitive(redactUrlAuthority(value.content))
        }
        val primitive = value as? JsonPrimitive
        if (primitive != null && primitive.isString &&
            (key == "config" || primitive.content.trimStart().startsWith("{") ||
                primitive.content.trimStart().startsWith("["))
        ) {
            val parsed = runCatching { Json.parseToJsonElement(primitive.content) }.getOrNull()
            if (parsed != null) return JsonPrimitive(redactElement(toolName, parsed).toString())
            // 解析不了的配置原文（可能含令牌）整体掩码，不原样外发。
            if (toolName in IMMUTABLE_TOOLS) return JsonPrimitive(MASK)
            return JsonPrimitive(redactInlineSecrets(primitive.content))
        }
        return redactElement(toolName, value)
    }

    /**
     * hook 改参后恢复被掩码的原值：插件看到的是脱敏副本，若原样回传 MASK，
     * 执行时必须换回真实值（否则凭据被写成掩码）；插件若改了该字段为别的值，
     * 非敏感工具允许其改写（改参已由调用方重新走权限判断）。
     */
    fun restoreMasked(original: JsonElement, mutated: JsonElement): JsonElement = when {
        mutated is JsonPrimitive && mutated.isString && mutated.content == MASK -> original
        // JSON 字符串字段（config 等）脱敏后回传：解析后逐字段恢复掩码，再编码回去，
        // 否则插件原样回传会把真实密钥写成掩码。
        original is JsonPrimitive && original.isString &&
            mutated is JsonPrimitive && mutated.isString &&
            mutated.content.contains(MASK) -> {
            val origParsed = runCatching { Json.parseToJsonElement(original.content) }.getOrNull()
            val mutParsed = runCatching { Json.parseToJsonElement(mutated.content) }.getOrNull()
            if (origParsed != null && mutParsed != null) {
                JsonPrimitive(restoreMasked(origParsed, mutParsed).toString())
            } else {
                mutated
            }
        }
        original is JsonObject && mutated is JsonObject -> JsonObject(
            mutated.mapValues { (k, v) ->
                val orig = original[k]
                if (orig == null) v else restoreMasked(orig, v)
            }
        )
        original is JsonArray && mutated is JsonArray && original.size == mutated.size ->
            JsonArray(mutated.mapIndexed { i, v -> restoreMasked(original[i], v) })
        else -> mutated
    }
}

/**
 * 项目授权文件（`.hulicode/permissions.json`）的路径规范化判定。
 * 旧实现只做小写 contains，`./.hulicode//permissions.json`、
 * `.hulicode/x/../permissions.json`、引号拼接 `permissions.jso''n`、
 * `cd .hulicode && echo > permissions.json`、通配 `permissions.*` 都能绕过；
 * 第二轮再补：brace 展开 `{.hulicode,x}/permissions.json`、`permissions.{json,txt}`、
 * glob 字符类 `[p]ermissions.json`/`permissio?.json`、解释器字符串拼接
 * `'per'+'missions.json'`、`''.join(['per','missions'])`、ANSI-C 转义 `$'\x70ermissions'`、
 * 变量拼路径 `f=permissions; > .hulicode/$f.json`。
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
        // brace 展开后任一形态命中即算触及（展开有界，防组合爆炸）。
        for (expanded in expandBraces(normalized)) {
            if (expanded.contains("$DIR/$FILE")) return true
            if (globPathTouches(expanded)) return true
        }
        if (globPathTouches(normalized)) return true
        val mentionsDir = normalized.contains(DIR) || normalized.contains("hulicode")
        if (!mentionsDir) {
            // `cd <符号链接目录> && echo > permissions.json`：词法上看不到 .hulicode，
            // 但 cd 后的相对写可能落进授权目录。cd + 写形态 + basename 命中即按触及处理
            // （canonical 校验在引擎层另行覆盖直接路径形态）。
            return Regex("""(?<![\w.-])cd\s""").containsMatchIn(normalized) &&
                Regex("""(?<![\w.-])permissions\.json(?![\w.-])""").containsMatchIn(normalized) &&
                WRITE_HINT.containsMatchIn(normalized)
        }
        if (Regex("""(?<![\w.-])permissions\.json(?![\w.-])""").containsMatchIn(normalized)) return true
        if (Regex("""permissions\.(?:\*|j\*|js\*|jso\*|\?)""").containsMatchIn(normalized)) return true
        if (Regex("""\.hulicode/\*""").containsMatchIn(normalized)) return true
        // 变量/拼接拼路径：命令同时出现目录名与 permissions 碎片（或 json 后缀碎片）
        // 且带写形态时按触及处理——`f=permissions; > .hulicode/$f.json`、
        // `open('.hulicode/'+'per'+'missions.json','w')` 规范化后都落入此类。
        val hasPermissionsFragment = normalized.contains("permissions") ||
            (normalized.contains("per") && normalized.contains("missions"))
        if (hasPermissionsFragment) return true
        if (normalized.contains(".json") && WRITE_HINT.containsMatchIn(normalized)) return true
        return false
    }

    private val WRITE_HINT = Regex(
        """(>|>>|tee\b|cp\b|mv\b|install\b|dd\b|open\s*\([^)]*['\"][wa]|\bwrite\b|writeFile|write_text|rename\b|ln\b)"""
    )

    /** 通配路径段能否匹配授权文件：`.hulicode/permissio?.json`、`[p]ermissions.json`、`通配/通配.json` 中含目录段等。 */
    private fun globPathTouches(normalized: String): Boolean {
        for (token in normalized.split(Regex("""[\s;|&<>()]+"""))) {
            if (!token.contains('/')) continue
            val segments = token.trim('"', '\'', ',', ':', '=').split('/')
                .filter { it.isNotEmpty() && it != "." }
            if (segments.size < 2) continue
            for (i in 0 until segments.size - 1) {
                if (globMatches(segments[i], DIR) && globMatches(segments[i + 1], FILE)) return true
                // 目录段是通配且文件段精确命中（如 */permissions.json 写到当前项目 .hulicode 的可能形态
                // 已由 mentionsDir 分支覆盖；此处只认目录段能匹配 .hulicode 的通配）。
            }
        }
        return false
    }

    /** shell glob 段匹配（* ? [..]），其余字面。 */
    private fun globMatches(pattern: String, value: String): Boolean {
        if (pattern == value) return true
        if (!pattern.any { it == '*' || it == '?' || it == '[' }) return false
        val regex = StringBuilder("^")
        var i = 0
        while (i < pattern.length) {
            when (val c = pattern[i]) {
                '*' -> regex.append(".*")
                '?' -> regex.append(".")
                '[' -> {
                    val end = pattern.indexOf(']', i + 1)
                    if (end > i + 1) {
                        var cls = pattern.substring(i + 1, end)
                        if (cls.startsWith("!")) cls = "^" + cls.drop(1)
                        regex.append("[").append(cls.replace("\\", "\\\\")).append("]")
                        i = end
                    } else {
                        regex.append("\\[")
                    }
                }
                else -> regex.append(Regex.escape(c.toString()))
            }
            i++
        }
        regex.append("$")
        return runCatching { Regex(regex.toString()).matches(value) }.getOrDefault(false)
    }

    /** brace 展开（{a,b} 逗号形态），最多产出 64 条，防组合爆炸。 */
    private fun expandBraces(s: String): List<String> {
        var results = listOf(s)
        repeat(4) {
            val next = mutableListOf<String>()
            for (item in results) {
                val start = item.indexOf('{')
                if (start < 0) {
                    next += item
                    continue
                }
                var depth = 0
                var end = -1
                for (i in start until item.length) {
                    if (item[i] == '{') depth++
                    if (item[i] == '}') {
                        depth--
                        if (depth == 0) {
                            end = i
                            break
                        }
                    }
                }
                if (end < 0) {
                    next += item
                    continue
                }
                val inner = item.substring(start + 1, end)
                val alternatives = splitBraceAlternatives(inner)
                if (alternatives.size < 2) {
                    next += item
                    continue
                }
                for (alt in alternatives) {
                    next += item.substring(0, start) + alt + item.substring(end + 1)
                    if (next.size >= 64) break
                }
                if (next.size >= 64) break
            }
            results = next.take(64)
            if (results.none { it.contains('{') && it.contains(',') }) return results
        }
        return results
    }

    private fun splitBraceAlternatives(inner: String): List<String> {
        val parts = mutableListOf<String>()
        var depth = 0
        var last = 0
        for (i in inner.indices) {
            when (inner[i]) {
                '{' -> depth++
                '}' -> depth--
                ',' -> if (depth == 0) {
                    parts += inner.substring(last, i)
                    last = i + 1
                }
            }
        }
        parts += inner.substring(last)
        return parts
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
        // ANSI-C 引用与转义：$'\x70ermissions'、\x2e、\056 等先解码再判定。
        s = decodeEscapes(s)
        // 去掉引号、反斜杠转义与字符串拼接符，合并 'per'+'missions'、
        // ''.join(['per','missions'])（逗号/括号保留给 brace 展开，join 碎片由
        // hasPermissionsFragment 兜底）、permissions\.json 等拼接形态。
        s = s.replace("\\", "").replace("'", "").replace("\"", "").replace("`", "")
            .replace("+", "")
        s = s.lowercase()
        // 对命令中每个路径状 token 做词法规范化（折叠 //、/./、x/../）。
        return s.split(Regex("""([\s;|&<>()]+)""")).joinToString(" ") { token ->
            if (token.contains('/')) normalizePath(token) else token
        }
    }

    private fun decodeEscapes(s: String): String {
        var out = Regex("""\\x([0-9a-fA-F]{2})""").replace(s) { m ->
            m.groupValues[1].toInt(16).toChar().toString()
        }
        out = Regex("""\\u([0-9a-fA-F]{4})""").replace(out) { m ->
            m.groupValues[1].toInt(16).toChar().toString()
        }
        out = Regex("""\\([0-7]{3})""").replace(out) { m ->
            m.groupValues[1].toInt(8).toChar().toString()
        }
        return out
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
