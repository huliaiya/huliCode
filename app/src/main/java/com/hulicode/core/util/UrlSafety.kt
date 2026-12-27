package com.hulicode.core.util

import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import okhttp3.Dns
import okhttp3.OkHttpClient

/**
 * 公网 HTTP(S) 目标校验（SSRF 防护）：拒绝非 http/https、无主机、带 userinfo，
 * 以及解析到 loopback / 私网 / 链路本地 / CGNAT / 保留网段 / IPv6 唯一本地等目标。
 *
 * fail-closed：DNS 解析失败也拒绝——此前解析失败放行，攻击者域名可借两次解析结果
 * 不一致（rebinding）让校验看到公网、实际连接落到内网。代价是仅靠代理 DNS 才能
 * 解析的域名会被拒，属安全取舍（校验与连接必须看到同一目标）。
 */
object UrlSafety {

    /** 返回 null 表示目标可访问；否则返回拒绝原因。 */
    fun rejectReason(url: String): String? = validate(url).first

    /**
     * 校验并返回目标主机的已验证地址集。连接时必须钉住这组地址（见
     * [pinnedClient]），否则校验与连接两次解析之间存在 DNS rebinding 的
     * TOCTOU 窗口：校验看到公网、连接落到内网。
     */
    private fun validate(url: String): Pair<String?, Pair<String, List<InetAddress>>?> {
        val uri = try {
            URI(url)
        } catch (e: Exception) {
            return "URL 非法" to null
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return "仅支持 http/https" to null
        if (uri.userInfo != null) return "URL 不允许包含用户信息" to null
        val host = uri.host ?: return "URL 缺少主机名" to null
        val lowerHost = host.lowercase().trimEnd('.')
        if (lowerHost == "localhost" || lowerHost.endsWith(".localhost") ||
            lowerHost.endsWith(".local") || lowerHost.endsWith(".internal") ||
            lowerHost.endsWith(".lan") || lowerHost.endsWith(".home.arpa") ||
            lowerHost.endsWith(".intranet") || lowerHost.endsWith(".corp")
        ) {
            return "拒绝访问内网或本机地址：$host" to null
        }
        if (isObfuscatedIpLiteral(lowerHost)) return "拒绝访问内网或本机地址：$host" to null
        val addresses = try {
            InetAddress.getAllByName(host).toList()
        } catch (e: UnknownHostException) {
            return "域名解析失败，已拒绝访问：$host" to null
        } catch (e: Exception) {
            return "域名解析失败，已拒绝访问：$host" to null
        }
        if (addresses.isEmpty() || addresses.any { isBlocked(it) }) {
            return "拒绝访问内网或本机地址：$host" to null
        }
        return null to (lowerHost to addresses)
    }

    /**
     * 返回把 DNS 钉在校验时地址集上的客户端（基于 [base] 派生，不跟随重定向，
     * 每一跳重定向须对新 URL 重新调用本方法）。目标主机只返回已验证地址，
     * 连接不可能被二次解析带去内网；其它主机名（仅代理服务器会出现，用户
     * 自行配置的代理可为内网地址）走系统解析。
     * 校验不通过抛 [IOException]（原因同 [rejectReason]）。
     *
     * 代理残留：[base] 带用户配置的代理时，目标主机名由代理端解析，本地
     * DNS 钉住不覆盖代理侧解析结果；校验仍按本地解析拒绝私网目标，代理
     * 本身是用户显式配置的信任点（常见 127.0.0.1 本地代理），不做拦截。
     */
    fun pinnedClient(base: OkHttpClient, url: String): OkHttpClient {
        val (reason, validated) = validate(url)
        if (reason != null || validated == null) throw IOException(reason ?: "URL 非法")
        val (host, addresses) = validated
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val h = hostname.lowercase().trimEnd('.')
                return if (h == host) addresses else Dns.SYSTEM.lookup(hostname)
            }
        }
        return base.newBuilder().dns(dns).followRedirects(false).followSslRedirects(false).build()
    }

    private fun isObfuscatedIpLiteral(host: String): Boolean {
        if (host.contains(':')) return false // IPv6 字面量，交给地址段判定
        if (host.startsWith("0x")) return true
        val parts = host.split('.')
        if (parts.all { it.isNotEmpty() && it.all { c -> c.isDigit() } }) {
            // 纯数字主机：只有规范四段、每段无前导零（八进制歧义）且 ≤255 才放行到地址判定。
            if (parts.size != 4) return true
            return parts.any { (it.length > 1 && it.startsWith("0")) || it.toInt() > 255 }
        }
        // 形如 127.0.0.1.nip.io 的域名交给 DNS 结果判定，不在此拦截。
        return false
    }

    private fun isBlocked(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isAnyLocalAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return true
        val b = address.address
        if (b.size == 4) {
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            val b2 = b[2].toInt() and 0xFF
            return when {
                b0 == 0 -> true // 0.0.0.0/8 本机软件
                b0 == 100 && b1 in 64..127 -> true // CGNAT 100.64/10
                b0 == 169 && b1 == 254 -> true // 链路本地
                b0 == 192 && b1 == 0 && b2 == 0 -> true // 192.0.0.0/24 IETF 特殊
                b0 == 192 && b1 == 0 && b2 == 2 -> true // TEST-NET-1
                b0 == 198 && b1 == 51 && b2 == 100 -> true // TEST-NET-2
                b0 == 203 && b1 == 0 && b2 == 113 -> true // TEST-NET-3
                b0 == 198 && b1 in 18..19 -> true // 基准测试 198.18/15
                b0 >= 240 -> true // 240/4 保留（含广播）
                else -> false
            }
        } else if (b.size == 16) {
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            if ((b0 and 0xFE) == 0xFC) return true // fc00::/7 唯一本地
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true // fe80::/10 链路本地
            if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return true // fec0::/10 已弃用站点本地
            if (b0 == 0x20 && b1 == 0x01 && (b[2].toInt() and 0xFF) == 0x0D &&
                (b[3].toInt() and 0xFF) == 0xB8
            ) return true // 2001:db8::/32 文档
            if (b.all { it.toInt() == 0 }) return true // ::
            // IPv4-mapped IPv6（::ffff:a.b.c.d）按 IPv4 检查
            if (b.take(10).all { it.toInt() == 0 } &&
                (b[10].toInt() and 0xFF) == 0xFF && (b[11].toInt() and 0xFF) == 0xFF
            ) {
                return isBlocked(InetAddress.getByAddress(byteArrayOf(b[12], b[13], b[14], b[15])))
            }
            // 6to4 2002::/16 内嵌 IPv4：内嵌私网地址同样拒绝。
            if (b0 == 0x20 && b1 == 0x02) {
                return isBlocked(InetAddress.getByAddress(byteArrayOf(b[2], b[3], b[4], b[5])))
            }
            // NAT64 64:ff9b::/96 与本地用 64:ff9b:1::/48：末 32 位内嵌 IPv4，
            // [64:ff9b::127.0.0.1] 可借 NAT64 网关打到本机/内网。
            if (b0 == 0x00 && b1 == 0x64 && (b[2].toInt() and 0xFF) == 0xFF &&
                (b[3].toInt() and 0xFF) == 0x9B
            ) {
                return isBlocked(InetAddress.getByAddress(byteArrayOf(b[12], b[13], b[14], b[15])))
            }
            // Teredo 2001:0000::/32：bytes 4-7 为服务器 IPv4，末 32 位为客户端
            // IPv4 与 0xFFFFFFFF 异或。任一内嵌私网即拒绝。
            if (b0 == 0x20 && b1 == 0x01 && b[2].toInt() == 0 && b[3].toInt() == 0) {
                val server = InetAddress.getByAddress(byteArrayOf(b[4], b[5], b[6], b[7]))
                val client = InetAddress.getByAddress(
                    byteArrayOf(
                        (b[12].toInt() xor 0xFF).toByte(), (b[13].toInt() xor 0xFF).toByte(),
                        (b[14].toInt() xor 0xFF).toByte(), (b[15].toInt() xor 0xFF).toByte()
                    )
                )
                return isBlocked(server) || isBlocked(client)
            }
            // IPv4-compatible ::a.b.c.d（已弃用）：前 96 位为零时按内嵌 IPv4 判定。
            if (b.take(12).all { it.toInt() == 0 }) {
                return isBlocked(InetAddress.getByAddress(byteArrayOf(b[12], b[13], b[14], b[15])))
            }
            // ORCHID/ORCHIDv2 2001:10::/28、2001:20::/28 与 SRv6 SID 5f00::/16：
            // 非全球可达的特殊用途段，一律拒绝。
            if (b0 == 0x20 && b1 == 0x01 && b[2].toInt() == 0 &&
                ((b[3].toInt() and 0xF0) == 0x10 || (b[3].toInt() and 0xF0) == 0x20 ||
                    b[3].toInt() == 0x02)
            ) return true
            if (b0 == 0x5F && b1 == 0x00) return true
        }
        return false
    }
}
