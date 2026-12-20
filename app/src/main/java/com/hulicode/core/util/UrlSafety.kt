package com.hulicode.core.util

import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException

/**
 * 公网 HTTP(S) 目标校验（SSRF 防护）：拒绝非 http/https、无主机，以及解析到
 * loopback / 私网 / 链路本地 / CGNAT / IPv6 唯一本地地址等目标。
 */
object UrlSafety {

    /** 返回 null 表示目标可访问；否则返回拒绝原因。 */
    fun rejectReason(url: String): String? {
        val uri = try {
            URI(url)
        } catch (e: Exception) {
            return "URL 非法"
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return "仅支持 http/https"
        val host = uri.host ?: return "URL 缺少主机名"
        val addresses = try {
            InetAddress.getAllByName(host)
        } catch (e: UnknownHostException) {
            return null // 交给实际请求报告 DNS 失败
        }
        return if (addresses.isEmpty() || addresses.any { isBlocked(it) }) {
            "拒绝访问内网或本机地址：$host"
        } else {
            null
        }
    }

    private fun isBlocked(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isAnyLocalAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return true
        val b = address.address
        if (b.size == 4) {
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            if (b0 == 0 || (b0 == 100 && b1 in 64..127) || (b0 == 169 && b1 == 254)) return true
        } else if (b.size == 16) {
            val b0 = b[0].toInt() and 0xFF
            if ((b0 and 0xFE) == 0xFC) return true
            // IPv4-mapped IPv6（::ffff:a.b.c.d）按 IPv4 检查
            if (b.take(10).all { it.toInt() == 0 } &&
                (b[10].toInt() and 0xFF) == 0xFF && (b[11].toInt() and 0xFF) == 0xFF
            ) {
                return isBlocked(InetAddress.getByAddress(byteArrayOf(b[12], b[13], b[14], b[15])))
            }
        }
        return false
    }
}
