package com.hulicode.core.net

/** 默认不走代理的主机/网段列表（含内网 CIDR）。顶层常量：ProxyConfig 主构造函数默认值不能引用 companion 成员。 */
const val DEFAULT_NO_PROXY = "localhost,127.0.0.1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,::1"

/**
 * 恒直连的本机/局域网网段：手机上添加的局域网服务（如 http://192.168.x.x 的
 * MCP / 自建模型服务）只有手机自己能到达，代理服务器与远程 SSH 服务器都连不到
 * 手机所在局域网。用户自定义 NO_PROXY 时也不能把这些段丢掉，否则局域网地址
 * 会被送去代理而必然失败；[mergePrivateNoProxy] 在注入容器环境时恒合并本表，
 * App 侧则由 AppProxy.selector 按主机字面量直接判定绕行。
 */
const val PRIVATE_NO_PROXY =
    "localhost,.localhost,.local,.home.arpa,127.0.0.0/8,10.0.0.0/8,172.16.0.0/12," +
        "192.168.0.0/16,169.254.0.0/16,100.64.0.0/10,::1,fc00::/7,fe80::/10"

/** 用户 NO_PROXY 与恒直连私有网段合并（去重、保序）；空配置回退默认表再合并。 */
internal fun mergePrivateNoProxy(noProxy: String): String {
    val entries = LinkedHashSet<String>()
    (noProxy.ifBlank { DEFAULT_NO_PROXY }).split(',').forEach { e ->
        e.trim().takeIf { it.isNotEmpty() }?.let { entries += it }
    }
    PRIVATE_NO_PROXY.split(',').forEach { entries += it }
    return entries.joinToString(",")
}

/** 全局 HTTP/SOCKS5 代理配置快照。 */
data class ProxyConfig(
    val enabled: Boolean = false,
    val type: ProxyType = ProxyType.HTTP,
    val host: String = "",
    val port: Int = 0,
    val username: String = "",
    val password: String = "",
    /** 不走代理的主机列表（逗号分隔，精确匹配 host）。 */
    val noProxy: String = DEFAULT_NO_PROXY,
    /**
     * Git 一键授权（GitLab/Gitee OAuth）重试时是否允许绕开全局代理直连。
     * 默认开（代理不通时交替直连重试，授权不易整单失败），但直连会向
     * GitLab/Gitee/代换域名暴露真实 IP；为隐私走代理的用户应关掉，
     * 关后授权请求只走代理（代理不通即失败，不静默直连）。
     */
    val gitOAuthDirectFallback: Boolean = true,
    /**
     * 代理路由失败（连接/握手失败，如代理节点对目标域名返回
     * TLSV1_ALERT_UNRECOGNIZED_NAME）时是否自动改直连重试一次。
     * 默认开：本地代理节点解析/出口异常时对话不至于整单连不上；
     * 直连会向目标暴露真实 IP，为隐私走代理的用户应关掉，
     * 关后只走代理、代理不通即失败，不会静默直连。
     */
    val directFallback: Boolean = true
) {
    /** 配置是否完整可用：仅当开启且 host 非空、port 合法时才会真正走代理。 */
    val valid: Boolean
        get() = host.isNotBlank() && port in 1..65535
}
