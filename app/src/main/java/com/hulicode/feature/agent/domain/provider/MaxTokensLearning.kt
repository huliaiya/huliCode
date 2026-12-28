package com.hulicode.feature.agent.domain.provider

import java.util.concurrent.ConcurrentHashMap

/**
 * 跨轮学习「某渠道下某模型实际接受的输出上限与字段名」。
 *
 * 模型元数据的 outputTokens 常大于部署实际上限（如标 128k、端点只收
 * 65536），字段名按主机猜测也可能猜错（新模型只认 max_completion_tokens、
 * 第三方端点只认 max_tokens）。此前纠正只活在单次流式管线调用内：
 * 工具循环每一轮、每个新会话都要先撞一次 400，非流式旁路（压缩摘要、
 * 辅助判定、标题生成）更是直接失败。这里按
 * `providerId + baseUrl + model` 进程内缓存学到的上限（取最小）与
 * 字段偏好；同一模型换渠道互不污染，进程重启后重新学一次，不落盘
 * （渠道侧修复后重启即可恢复，不会被永久钉死）。
 */
object MaxTokensLearning {

    private val limits = ConcurrentHashMap<String, Int>()
    private val useCompletionTokens = ConcurrentHashMap<String, Boolean>()

    /** 已学到的输出上限（无记录返回 null）。 */
    fun learnedLimit(providerId: String, baseUrl: String, model: String): Int? {
        val key = key(providerId, baseUrl, model) ?: return null
        return limits[key]
    }

    /** 把请求输出上限压到已学上限以内；未学到或请求未设上限时原样返回。 */
    fun cap(providerId: String, baseUrl: String, model: String, requested: Int?): Int? {
        val limit = learnedLimit(providerId, baseUrl, model) ?: return requested
        return requested?.takeIf { it > 0 }?.coerceAtMost(limit) ?: requested
    }

    /** 已学到的字段偏好：true 用 max_completion_tokens，false 用 max_tokens，null 未学到。 */
    fun learnedUseCompletionTokens(providerId: String, baseUrl: String, model: String): Boolean? {
        val key = key(providerId, baseUrl, model) ?: return null
        return useCompletionTokens[key]
    }

    /**
     * 记录一次失败：解析到输出上限或被拒字段名时记住并返回 true，
     * 其余错误不学习。调用方据返回值决定是否纠正重发；重试次数为 0
     * 时也应先学习再抛错，用户手动重试整轮时首发即纠正。
     */
    fun observe(providerId: String, baseUrl: String, model: String, error: Throwable?): Boolean {
        if (error == null) return false
        val key = key(providerId, baseUrl, model) ?: return false
        var learned = false
        error.maxOutputTokensLimitFromError()?.let { limit ->
            limits.merge(key, limit) { old, new -> minOf(old, new) }
            learned = true
        }
        when (error.unsupportedMaxTokensField()) {
            "max_tokens" -> {
                useCompletionTokens[key] = true
                learned = true
            }
            "max_completion_tokens" -> {
                useCompletionTokens[key] = false
                learned = true
            }
        }
        if (learned) trim()
        return learned
    }

    /** 测试用：清掉全部学习结果。 */
    fun clear() {
        limits.clear()
        useCompletionTokens.clear()
    }

    private fun trim() {
        // 上限防无界增长（模型名可由插件/远程目录任意注入）：满时淘汰任意旧条目，
        // 被淘汰的模型下次撞 400 会重新学，不影响正确性。
        while (limits.size > MAX_ENTRIES) {
            val victim = limits.keys.firstOrNull() ?: break
            limits.remove(victim)
        }
        while (useCompletionTokens.size > MAX_ENTRIES) {
            val victim = useCompletionTokens.keys.firstOrNull() ?: break
            useCompletionTokens.remove(victim)
        }
    }

    private fun key(providerId: String, baseUrl: String, model: String): String? {
        val owner = providerId.trim()
        // baseUrl 归一与 PenaltyLearning 一致：去尾斜杠、scheme/host 小写。
        val endpoint = normalizeBaseUrl(baseUrl)
        val name = model.trim()
        if ((owner.isBlank() && endpoint.isBlank()) || name.isBlank()) return null
        return "$owner\n$endpoint\n$name"
    }

    private fun normalizeBaseUrl(baseUrl: String): String {
        val raw = baseUrl.trim().trimEnd('/')
        val schemeEnd = raw.indexOf("://")
        if (schemeEnd < 0) return raw
        val rest = raw.substring(schemeEnd + 3)
        val pathStart = rest.indexOf('/')
        val host = if (pathStart < 0) rest else rest.substring(0, pathStart)
        val path = if (pathStart < 0) "" else rest.substring(pathStart)
        return raw.substring(0, schemeEnd).lowercase() + "://" + host.lowercase() + path
    }

    private const val MAX_ENTRIES = 256
}
