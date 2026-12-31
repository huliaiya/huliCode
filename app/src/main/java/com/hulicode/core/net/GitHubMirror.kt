package com.hulicode.core.net

import java.net.URI

/** 默认 GitHub 加速镜像：gh-proxy 的 v6 节点（同时有 IPv4 与原生 IPv6，实测最稳、首字节最低）。 */
const val DEFAULT_GITHUB_MIRROR = "https://v6.gh-proxy.org/"

/** GitHub 加速镜像使用方式。 */
enum class GitHubMirrorMode {
    /** 每次启动自动测速，选用当前最快的免费镜像。 */
    AUTO,
    /** 只使用用户填写的自定义镜像。 */
    CUSTOM,
    /** 直连 GitHub，不套镜像、不走代理。 */
    DIRECT,
    /** 跟随当前全局代理直连 GitHub，不套镜像。 */
    PROXY
}

/**
 * 自动测速候选的免费 GitHub 下载加速节点。
 * 镜像服务经常变更，启动测速会自动跳过不可用节点并选最快的可用节点。
 */
val FREE_GITHUB_MIRRORS: List<String> = listOf(
    "https://v6.gh-proxy.org/",
    "https://gh-proxy.com/",
    "https://gh-proxy.org/",
    "https://ghproxy.net/",
    "https://ghfast.top/",
    "https://ghproxy.io/",
    "https://github.cnxiaobai.com/",
    "https://gh.zwy.one/"
)

/**
 * 允许套镜像前缀的 GitHub 主机。`api.github.com` 与 `github.com/login` 下的 OAuth 端点刻意不在其中：
 * 前者由 [GitHubApi] 直连并附带 token，后者是登录流程，二者都不能经第三方镜像。
 */
val MIRRORED_GITHUB_HOSTS = setOf(
    "github.com",
    "raw.githubusercontent.com",
    "objects.githubusercontent.com",
    "codeload.github.com"
)

/** `{url}` 是 URI 非法字符，校验前先换成合法地址再解析。 */
private const val MIRROR_PLACEHOLDER_PROBE = "https://github.com/placeholder"

/** 镜像地址是否合法：留空（直连）或 https 且 host 非空、不含 userinfo。 */
fun isValidGitHubMirror(value: String): Boolean {
    val v = value.trim()
    if (v.isEmpty()) return true
    val uri = runCatching { URI(v.replace("{url}", MIRROR_PLACEHOLDER_PROBE)) }.getOrNull() ?: return false
    return uri.scheme == "https" && uri.host != null && uri.userInfo == null
}

/**
 * 把 GitHub 文件地址套上镜像。留空、非法或目标 host 不在 [MIRRORED_GITHUB_HOSTS] 时原样返回；
 * 镜像含 `{url}` 时按占位符替换，否则按 gh-proxy 系约定做前缀拼接：
 * `https://v6.gh-proxy.org/https://github.com/...`。
 */
fun applyGitHubMirror(url: String, mirror: String): String {
    val m = mirror.trim()
    if (m.isEmpty() || !isValidGitHubMirror(m)) return url
    val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return url
    if (host !in MIRRORED_GITHUB_HOSTS) return url
    return if (m.contains("{url}")) m.replace("{url}", url) else m.trimEnd('/') + "/" + url
}
