package com.hulicode.core.util

/**
 * 统一密钥脱敏：日志落盘、logcat 镜像、AI 会话日志、日志分享与工具参数
 * 预览共用同一套规则，避免各处自写正则漏掉某种凭据形态。
 *
 * 覆盖：Authorization/Bearer/Basic、键值与 JSON 键值形态的
 * token/secret/password/api-key 等、空格分隔 flag、URL userinfo 与
 * 查询串凭据、Cookie、常见 webhook/机器人令牌 URL、已知令牌前缀
 * （sk-、ghp_、github_pat_、xox、AKIA、glpat-、AIza、hf_、npm_、
 * pypi-、ibssh_）、JWT、私钥 PEM 块、shell 环境赋值与
 * HULICODE_CRED 注入变量、sshpass/curl -u 形态。媒体 base64 另由
 * [MediaRedactor] 处理，[redact] 会一并套用。
 */
object LogRedactor {

    const val MASK = "••••"

    private val PATTERNS: List<Regex> = listOf(
        Regex("(?i)(authorization\\s*[:=]\\s*)(?:bearer|basic|token)?\\s*[^\\s\"',}]+"),
        Regex("(?i)((?:api[_-]?key|access[_-]?token|refresh[_-]?token|secret|password|passwd|passphrase|token|signature|signing[_-]?key|private[_-]?key|client[_-]?secret|webhook[_-]?secret|proxy[_-]?password|smtp[_-]?password)\\s*[:=]\\s*)[^\\s\"',}&]+"),
        Regex("(?i)(--(?:api[_-]?key|access[_-]?key|access[_-]?token|token|secret|password|passwd|pwd|auth|credential|private[_-]?key|cookie|session|signature|key)(?:[-_][\\w]+)?\\s+)[^\\s\"',}]+"),
        Regex("(?i)(https?://)[^\\s/@:\\\"']+:[^\\s/@\\\"']+@"),
        // 无密码 userinfo：https://<token>@host 同样是凭据形态。
        Regex("(?i)(https?://)[^\\s/@:\\\"']{8,}@"),
        Regex("(?i)([?&][^=&#\\s]*(?:key|token|secret|signature|sig|password|auth|credential|session)[^=&#\\s]*=)[^\\s\"'&#}]+"),
        Regex("(?i)(\"(?:api[_-]?key|access[_-]?key|access[_-]?token|secret|password|passwd|token|authorization|signature|private[_-]?key|cookie|session[_-]?id|webhook[_-]?url)\"\\s*:\\s*\")[^\"]+(\")"),
        Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{8,}"),
        Regex("(?i)((?:set-)?cookie\\s*[:=]\\s*)[^\\s\"',}]+(?:;[^\\s\"',}]+)*"),
        Regex("(?i)(https://hooks\\.slack\\.com/services/)[^\\s\"']+"),
        Regex("(?i)(https://(?:discord(?:app)?\\.com)/api/webhooks/)[^\\s\"']+"),
        Regex("(?i)(api\\.telegram\\.org/bot)[0-9]+:[A-Za-z0-9_-]+"),
        Regex("(?i)((?:x-api-key|private-token|x-auth-token)\\s*[:=]\\s*)[^\\s\"',}]+"),
        // shell 环境赋值：export FOO_TOKEN=值、HULICODE_CRED_XXX=值（值可带引号）。
        Regex("(?i)((?:export\\s+)?[A-Z][A-Z0-9_]*(?:TOKEN|SECRET|PASSWORD|PASSWD|API[_-]?KEY|CREDENTIAL|AUTH)[A-Z0-9_]*\\s*=\\s*)('[^']*'|\"[^\"]*\"|[^\\s\"',}]+)"),
        Regex("(HULICODE_CRED_[A-Z0-9_]+\\s*=\\s*)('[^']*'|\"[^\"]*\"|[^\\s\"',}]+)"),
        Regex("\\bsk-[A-Za-z0-9_-]{8,}\\b"),
        Regex("\\bsk-ant-[A-Za-z0-9_-]{8,}\\b"),
        Regex("\\bgsk_[A-Za-z0-9]{8,}\\b"),
        Regex("\\bxai-[A-Za-z0-9]{8,}\\b"),
        Regex("\\bASIA[A-Z0-9]{16}\\b"),
        Regex("\\br8_[A-Za-z0-9]{8,}\\b"),
        Regex("\\bgh[pousr]_[A-Za-z0-9]{8,}\\b"),
        Regex("\\bgithub_pat_[A-Za-z0-9_]{8,}\\b"),
        Regex("\\bxox[baprs]-[A-Za-z0-9-]{8,}\\b"),
        Regex("\\bAKIA[A-Z0-9]{16}\\b"),
        Regex("\\bglpat-[A-Za-z0-9_-]{8,}\\b"),
        Regex("\\bAIza[0-9A-Za-z_-]{20,}\\b"),
        Regex("\\bhf_[A-Za-z0-9]{8,}\\b"),
        Regex("\\bnpm_[A-Za-z0-9]{8,}\\b"),
        Regex("\\bpypi-[A-Za-z0-9_-]{8,}\\b"),
        Regex("\\bibssh_[A-Za-z0-9]{6,}\\b"),
        Regex("(?i)(sshpass\\s+-p\\s*)[^\\s\"',}]+"),
        Regex("(?i)((?:curl|wget)\\s+(?:-u|--user)\\s+)[^\\s\"',}]+:[^\\s\"',}]+"),
        Regex("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{5,}\\b"),
        Regex("\\bhuli_[A-Za-z0-9_-]{16,}\\b"),
        // 裸高熵令牌（无键名无前缀）：大小写+数字混合的长串。git SHA 等
        // 纯小写 hex 不命中，普通标识符长度不足不命中。
        Regex("(?<![A-Za-z0-9_-])(?=[A-Za-z0-9_-]{32,}(?![A-Za-z0-9_-]))(?=[A-Za-z0-9_-]*[a-z])(?=[A-Za-z0-9_-]*[A-Z])(?=[A-Za-z0-9_-]*[0-9])[A-Za-z0-9_-]{32,}(?![A-Za-z0-9_-])"),
        // 引号包裹的带空格密码：password="my pass phrase"
        Regex("(?i)((?:password|passwd|passphrase|secret|token)\\s*[:=]\\s*\")[^\"]+(\")"),
        Regex("(?i)((?:password|passwd|passphrase|secret|token)\\s*[:=]\\s*')[^']+(')"),
        // 通用 webhook 路径令牌：https://host/webhook/<token>、/hooks/<token>
        Regex("(?i)(https?://[^\\s\"'/]+/(?:webhook|webhooks|hooks)/)[A-Za-z0-9._~+/=-]{8,}"),
        // 纯小写 hex 不掩码：与 git SHA 不可区分，误伤日志可读性（已知残留）。
        // 裸令牌放宽到 24+ 大小写数字混合
        Regex("(?<![A-Za-z0-9_-])(?=[A-Za-z0-9_-]{24,}(?![A-Za-z0-9_-]))(?=[A-Za-z0-9_-]*[a-z])(?=[A-Za-z0-9_-]*[A-Z])(?=[A-Za-z0-9_-]*[0-9])[A-Za-z0-9_-]{24,}(?![A-Za-z0-9_-])"),
        Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----")
    )

    /** 只做内嵌密钥脱敏（不含媒体 base64），供工具参数预览等结构化场景。 */
    fun redactInlineSecrets(text: String): String {
        var out = text
        for (pattern in PATTERNS) {
            out = pattern.replace(out) { m ->
                val prefix = m.groupValues.getOrNull(1).orEmpty()
                val suffix = m.groupValues.getOrNull(2).orEmpty()
                    .takeIf { it.isNotEmpty() && it != MASK && m.value.endsWith(it) &&
                        !prefix.endsWith("=") && !prefix.trimEnd().endsWith("=") }
                    .orEmpty()
                if (prefix.isNotEmpty() && m.value.startsWith(prefix)) {
                    prefix + MASK + suffix
                } else {
                    MASK
                }
            }
        }
        return out
    }

    /** 日志全量脱敏：内嵌密钥 + 媒体 base64。 */
    fun redact(text: String): String = MediaRedactor.redact(redactInlineSecrets(text))
}
