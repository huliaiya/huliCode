package com.hulicode.core.net

import java.io.IOException
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient

/**
 * 本地策略确定性拒绝（明文公网、跨源重定向带 body 等）：原样重试必然
 * 同样失败，重试层据此类型直接抛错，不按用户次数反复重试烧时间。
 */
open class LocalPolicyException(message: String) : IOException(message)

// 明文 HTTP 策略：局域网/私有地址允许 http（自建模型服务、NAS、本地中继
// 普遍只有 http，如 http://192.168.1.24:3000），公网地址只允许 https。
//
// 为什么不在 network_security_config.xml 里做：domain-config 只认精确
// 主机名、不支持网段通配，192.168.0.0/16 这类私有段无法枚举；而
// base-config 禁明文会连局域网一起拦（OkHttp 同样受平台策略约束，
// 模型测试报 CLEARTEXT not permitted 即此因）。故平台层放开明文，
// 公网明文改由本拦截器在应用层拒绝：挂为 network interceptor，
// 初始请求与每一跳重定向都经过，https 降级到公网 http 同样被拦。
//
// 判定只看主机名字面量、不做 DNS 解析：域名解析到私网不算局域网
// （防 DNS rebinding 借明文打内网），局域网请用私有 IP 或内网域名后缀。
//
// 域名后缀只认有标准依据的两个：.local（mDNS，RFC 6762）与
// .home.arpa（家庭网络，RFC 8375），外加 localhost（RFC 6761）。
// .corp/.internal/.intranet/.lan 等只是常见内网命名习惯、无保留依据，
// 公网 DNS 完全可能解析（.internal 虽已被 ICANN 保留给私有用途，但
// 解析结果仍由本地 DNS 决定、无法字面确认指向内网），故不放行明文：
// 这类主机请改用私有 IP、.local/.home.arpa 名称，或上 https。

/** 主机名是否为本机/局域网/私有地址（字面判定，不解析 DNS）。 */
internal fun isPrivateOrLoopbackHost(host: String): Boolean {
    val h = host.lowercase().trim().trimEnd('.').removeSurrounding("[", "]")
    if (h.isEmpty()) return false
    if (h == "localhost" || h.endsWith(".localhost") ||
        h.endsWith(".local") || h.endsWith(".home.arpa")
    ) return true
    parseIpv4(h)?.let { return isPrivateIpv4(it) }
    if (h.contains(':')) return isPrivateIpv6(h)
    return false
}

/** URL 是否允许走明文：https 一律允许；http/ws 仅限私有地址。 */
internal fun isCleartextAllowed(url: HttpUrl): Boolean =
    url.scheme == "https" || url.scheme == "wss" || isPrivateOrLoopbackHost(url.host)

private fun parseIpv4(host: String): IntArray? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val octets = IntArray(4)
    for ((i, part) in parts.withIndex()) {
        if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return null
        // 前导零有八进制歧义（010.0.0.1），不按私有地址放行。
        if (part.length > 1 && part.startsWith("0")) return null
        val value = part.toInt()
        if (value > 255) return null
        octets[i] = value
    }
    return octets
}

private fun isPrivateIpv4(o: IntArray): Boolean = when {
    o[0] == 10 -> true // 10.0.0.0/8
    o[0] == 172 && o[1] in 16..31 -> true // 172.16.0.0/12
    o[0] == 192 && o[1] == 168 -> true // 192.168.0.0/16
    o[0] == 127 -> true // 回环 127.0.0.0/8
    o[0] == 169 && o[1] == 254 -> true // 链路本地
    // CGNAT 100.64.0.0/10 是共享地址空间（RFC 6598），严格说不是私有段：
    // 运营商 CGNAT 下同段地址可能是其他用户的主机。保留放行是因为
    // Tailscale 等组网工具把节点地址分配在此段、自建服务普遍只有 http；
    // 代价是用户在运营商 CGNAT 网络里填 100.64–127.x 的 http 地址时，
    // 明文可能发往运营商侧而非自有设备——只应填自己组网内的节点地址。
    o[0] == 100 && o[1] in 64..127 -> true // CGNAT 100.64.0.0/10（含 Tailscale）
    // 0.0.0.0/8「本网络」段（RFC 1122）：连 0.0.0.0 在 Linux/Android 上
    // 落到本机；0.x 其余地址通常不可路由/同样落本机。保留放行只为
    // 本机调试写法，填 0.x 非零地址并不保证指向预期服务。
    o[0] == 0 -> true // 0.0.0.0/8 本机
    else -> false
}

// IPv4-mapped 的十六进制写法：::ffff:c0a8:101（= ::ffff:192.168.1.1），
// 含未压缩的 0:0:0:0:0:ffff:c0a8:0101。OkHttp 会把主机规范化，但
// BrowserTabs 等入口拿到的是 URI 原始字面量，两种写法都要认。
private val IPV4_MAPPED_HEX = Regex(
    "^(?:::ffff:|0:0:0:0:0:ffff:)([0-9a-f]{1,4}):([0-9a-f]{1,4})$"
)

private fun isPrivateIpv6(host: String): Boolean {
    // 去掉 zone id（fe80::1%wlan0）。
    val h = host.substringBefore('%')
    if (h == "::1" || h == "::") return true
    // IPv4-mapped ::ffff:a.b.c.d 按内嵌 IPv4 判定。
    if (h.startsWith("::ffff:")) {
        parseIpv4(h.removePrefix("::ffff:"))?.let { return isPrivateIpv4(it) }
    }
    // IPv4-mapped 十六进制写法 ::ffff:c0a8:101 同样按内嵌 IPv4 判定，
    // 公网映射（如 ::ffff:808:808 = 8.8.8.8）不放行。
    IPV4_MAPPED_HEX.matchEntire(h)?.let { match ->
        val hi = match.groupValues[1].toInt(16)
        val lo = match.groupValues[2].toInt(16)
        return isPrivateIpv4(intArrayOf(hi shr 8, hi and 0xFF, lo shr 8, lo and 0xFF))
    }
    val first = h.substringBefore(':').toIntOrNull(16) ?: return false
    if ((first and 0xFE00) == 0xFC00) return true // fc00::/7 唯一本地
    if ((first and 0xFFC0) == 0xFE80) return true // fe80::/10 链路本地
    return false
}

private val cleartextPolicyInterceptor = Interceptor { chain ->
    val url = chain.request().url
    if (!isCleartextAllowed(url)) {
        throw LocalPolicyException(
            "公网地址不允许明文 HTTP，请改用 https://${url.host}；" +
                "局域网/私有 IP（如 192.168.x.x）可用 http"
        )
    }
    chain.proceed(chain.request())
}

/** 给客户端挂明文策略（network 层，逐跳重定向都校验）。 */
fun OkHttpClient.Builder.addCleartextPolicy(): OkHttpClient.Builder =
    addNetworkInterceptor(cleartextPolicyInterceptor)
