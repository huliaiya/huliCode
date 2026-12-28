package com.hulicode.feature.agent.domain.provider

import java.util.concurrent.ConcurrentHashMap

/**
 * 跨轮学习「某渠道下某模型不接受非零重复惩罚参数」。
 *
 * 此前惩罚参数纠正只活在单次 [com.hulicode.feature.agent.domain.workflow.LlmRequestPipeline]
 * 调用内：工具循环每一轮、每个新会话都要先撞一次 400 才关参数，非流式旁路
 * （压缩摘要、辅助判定、标题生成）更是没有纠正、直接失败。这里按
 * `providerId + baseUrl + model` 进程内缓存：同一供应商改地址、或同一
 * Key 条目换中转 baseUrl 后，旧端点的学习不能带到新端点误关参数；
 * 同一模型换渠道可能接受惩罚参数，不能跨渠道误关。进程重启后重新学
 * 一次，不落盘（渠道侧修复后重启即可恢复，不会被永久钉死）。
 */
object PenaltyLearning {

    private val disabled = ConcurrentHashMap.newKeySet<String>()

    /** 该渠道下该模型是否已学到「惩罚参数只许 0 / 不支持」，后续请求整组不下发。 */
    fun shouldDisable(providerId: String, baseUrl: String, model: String): Boolean {
        val key = key(providerId, baseUrl, model) ?: return false
        return key in disabled
    }

    /**
     * 记录一次失败：确为惩罚参数不支持时记住并返回 true，其余错误不学习。
     * 调用方据返回值决定是否纠正重发；重试次数为 0 时也应先学习再抛错，
     * 这样用户手动重试整轮时首发就不再带惩罚参数。
     */
    fun observe(providerId: String, baseUrl: String, model: String, error: Throwable?): Boolean {
        if (error == null || !error.isUnsupportedPenaltyError()) return false
        val key = key(providerId, baseUrl, model) ?: return false
        if (disabled.size >= MAX_ENTRIES && key !in disabled) {
            // 上限防无界增长（模型名可由插件/远程目录任意注入）：满时淘汰任意旧条目，
            // 被淘汰的模型下次撞 400 会重新学，不影响正确性。
            disabled.firstOrNull()?.let { disabled.remove(it) }
        }
        disabled += key
        return true
    }

    /** 测试用：清掉全部学习结果。 */
    fun clear() {
        disabled.clear()
    }

    private fun key(providerId: String, baseUrl: String, model: String): String? {
        val owner = providerId.trim()
        // baseUrl 归一：去尾斜杠、scheme/host 小写（路径大小写保留），
        // 同一端点的等价写法命中同一条学习，不同端点互不污染。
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
