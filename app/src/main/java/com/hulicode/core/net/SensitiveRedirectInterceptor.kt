package com.hulicode.core.net

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request

// 重定向时鉴权头防泄漏：OkHttp 内置跟随只在跨 host 时剥 Authorization，
// x-api-key / x-goog-api-key / Cookie 以及用户自定义头会原样带到新 host，
// 上游一个 302 就能把 API Key 送到第三方。本拦截器在应用层记录原始
// host 与原始请求头集合，在网络层（每个重定向跳都经过）发现 host 变化
// 或 https 降级 http 时，剥掉全部原始头，只保留安全名单内的通用头。

private class RedirectOrigin(val scheme: String, val host: String, val port: Int, val headerNames: Set<String>)

// 跨 host 仍可保留的通用头：不含任何凭据语义。
private val SAFE_REDIRECT_HEADERS = setOf(
    "accept", "accept-encoding", "accept-language", "content-type",
    "content-length", "user-agent", "cache-control", "pragma"
)

// 即使同 host、仅 https 降级 http 时也必须剥的鉴权头（含常见自定义鉴权名）。
private val SENSITIVE_HEADERS = setOf(
    "authorization", "proxy-authorization", "cookie", "x-api-key",
    "x-goog-api-key", "api-key", "apikey", "x-auth-token", "auth-token",
    "x-access-token", "access-token", "token", "x-csrf-token"
)

internal fun isSensitiveHeaderName(name: String): Boolean {
    val n = name.lowercase()
    return n in SENSITIVE_HEADERS || n.contains("api-key") || n.contains("apikey") ||
        n.endsWith("-token") || n.endsWith("-secret") || n.contains("password")
}

// 纯判定：给定原始与当前请求，返回应剥掉的头名集合（小写）。
internal fun redirectHeadersToStrip(
    originScheme: String,
    originHost: String,
    originHeaderNames: Set<String>,
    currentScheme: String,
    currentHost: String,
    currentHeaderNames: Set<String>,
    originPort: Int = -1,
    currentPort: Int = -1
): Set<String> {
    // 同 host 不同端口也是不同源（:443 的 API 跳到 :8443 的陌生服务），
    // 此前只比 host，鉴权头会原样带过去。
    val crossHost = !originHost.equals(currentHost, ignoreCase = true) ||
        (originPort > 0 && currentPort > 0 && originPort != currentPort)
    val downgrade = originScheme.equals("https", ignoreCase = true) &&
        currentScheme.equals("http", ignoreCase = true)
    if (!crossHost && !downgrade) return emptySet()
    // 跨源或 https 降级 http：除安全名单外全部剥掉（含未知自定义头与
    // 挂载点之后注入的头、以及同 host 降级时原样明文发出的自定义头）。
    return currentHeaderNames.map { it.lowercase() }
        .filter { it !in SAFE_REDIRECT_HEADERS }
        .toSet()
}

private val tagOriginInterceptor = Interceptor { chain ->
    val request = chain.request()
    val existing = request.tag(RedirectOrigin::class.java)
    if (existing != null &&
        existing.scheme.equals(request.url.scheme, ignoreCase = true) &&
        existing.host.equals(request.url.host, ignoreCase = true) &&
        existing.port == request.url.port
    ) {
        chain.proceed(request)
    } else {
        // 复用带旧 tag 的 Request 改道新 host 时按当前请求重新打标，
        // 不按旧 origin 判定（旧 origin 会让新 host 误判为同源不剥头）。
        val origin = RedirectOrigin(
            scheme = request.url.scheme,
            host = request.url.host,
            port = request.url.port,
            headerNames = request.headers.names().map { it.lowercase() }.toSet()
        )
        chain.proceed(request.newBuilder().tag(RedirectOrigin::class.java, origin).build())
    }
}

private val stripOnRedirectInterceptor = Interceptor { chain ->
    val request = chain.request()
    val origin = request.tag(RedirectOrigin::class.java)
        ?: return@Interceptor chain.proceed(request)
    val strip = redirectHeadersToStrip(
        originScheme = origin.scheme,
        originHost = origin.host,
        originHeaderNames = origin.headerNames,
        currentScheme = request.url.scheme,
        currentHost = request.url.host,
        currentHeaderNames = request.headers.names(),
        originPort = origin.port,
        currentPort = request.url.port
    )
    // 307/308 跨源（或 https 降级）会把请求体重放到新源：body 里可能有
    // 提示词、文件内容乃至内嵌凭据，剥头不够。带 body 的跨源重定向直接
    // 拦截并报错，用户改用新地址作 baseUrl 即可；GET 下载不受影响。
    val crossOriginOrDowngrade = strip.isNotEmpty() ||
        !origin.host.equals(request.url.host, ignoreCase = true) ||
        origin.port != request.url.port ||
        (origin.scheme.equals("https", true) && request.url.scheme.equals("http", true))
    if (crossOriginOrDowngrade && request.body != null &&
        request.method !in setOf("GET", "HEAD")
    ) {
        throw LocalPolicyException(
            "跨源重定向已拦截：请求体不会转发到 ${request.url.host}:${request.url.port}，" +
                "请把该地址直接设为服务地址后重试"
        )
    }
    if (strip.isEmpty()) {
        chain.proceed(request)
    } else {
        val builder = request.newBuilder()
        strip.forEach { builder.removeHeader(it) }
        chain.proceed(builder.build())
    }
}

// 给带鉴权头的客户端挂载：应用层打标 + 网络层逐跳剥头。
// 注意须在加头的应用拦截器之后挂载，原始头集合才完整；
// 挂载点之后再加头的拦截器注入的未知自定义头不在覆盖内（已知鉴权名仍剥）。
fun OkHttpClient.Builder.addSensitiveRedirectProtection(): OkHttpClient.Builder =
    addInterceptor(tagOriginInterceptor).addNetworkInterceptor(stripOnRedirectInterceptor)
        // 明文策略同挂 network 层：公网 http 拒绝、局域网/私有 IP 放行。
        .addCleartextPolicy()

// 供测试与复用：按同一规则清洗一个请求（无原始标记时原样返回）。
internal fun Request.stripSensitiveHeadersForRedirect(): Request {
    val origin = tag(RedirectOrigin::class.java) ?: return this
    val strip = redirectHeadersToStrip(
        origin.scheme, origin.host, origin.headerNames,
        url.scheme, url.host, headers.names(),
        originPort = origin.port, currentPort = url.port
    )
    if (strip.isEmpty()) return this
    val builder = newBuilder()
    strip.forEach { builder.removeHeader(it) }
    return builder.build()
}

