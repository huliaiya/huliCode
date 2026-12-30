package com.hulicode.core.net

import com.hulicode.core.util.FileLogger
import java.io.IOException
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** GitHub 访问令牌来源；由 credentials 实现并绑定（取该主机的 git 凭据 token）。 */
interface GitHubTokenLookup {
    suspend fun tokenFor(host: String): String?
}

/** [GitHubApi.getJsonWithRoute] 结果：[usedDirectFallback] 为真表示绕开全局代理真直连成功，调用方须向用户明示。 */
data class GitHubApiResponse(val body: String, val usedDirectFallback: Boolean)

/** GitHub API 已限流；[resetAtEpochSeconds] 是额度恢复的 Unix 秒。 */
class GitHubRateLimitException(val resetAtEpochSeconds: Long) :
    IOException("GitHub API rate limited until $resetAtEpochSeconds")

/** 只有 403/429 且剩余额度为 0 才算限流；普通 403（无权限等）不算。 */
fun isGitHubRateLimited(statusCode: Int, remainingHeader: String?): Boolean =
    (statusCode == 403 || statusCode == 429) && remainingHeader?.trim() == "0"

/**
 * 宿主内置的 GitHub REST API 统一入口：固定请求头、可选 token、限流感知。
 * 只访问 `api.github.com`——token 仅在此处附带，永不经镜像或流向其他主机；
 * 镜像改写（[applyGitHubMirror]）也不覆盖该主机。
 */
@Singleton
class GitHubApi @Inject constructor(
    private val tokenLookup: GitHubTokenLookup
) {
    private val client: OkHttpClient by lazy { buildClient(direct = false) }

    /** 真直连客户端：绕开全局/提供商代理，仅更新检查在代理路线全失败时兜底。 */
    private val directClient: OkHttpClient by lazy { buildClient(direct = true) }

    private fun buildClient(direct: Boolean): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .apply { if (direct) proxy(Proxy.NO_PROXY) }
        .proxyAuthenticator(AppProxy.okHttpAuthenticator)
        .addSensitiveRedirectProtection()
        .followSslRedirects(false)
        .build()

    @Volatile
    private var rateLimitedUntilMs: Long = 0L

    /** 本进程内已被 GitHub 拒绝（401）的 token 不再附带，避免每次请求都先撞一次 401。 */
    @Volatile
    private var tokenRejected: Boolean = false

    /**
     * GET 并返回响应体文本；非 2xx 抛 [IOException]，限流抛 [GitHubRateLimitException]。
     *
     * 附带的 git 凭据 token 可能已过期/被吊销，此时 GitHub 对公开仓库也回 401
     * （不带 token 反而能读）——401 时去掉 token 重试一次并记住该 token 已失效。
     * [allowDirectFallback] 为真（更新检查）时，代理路线网络失败/被代理回
     * 401/403/407/5xx 后再真直连（绕开全局代理）重试；都用不了才报错。
     */
    suspend fun getJson(url: String, allowDirectFallback: Boolean = false): String =
        getJsonWithRoute(url, allowDirectFallback).body

    /** 同 [getJson]，并回报是否走了真直连兜底（绕开全局代理），供 UI 明示、不静默。 */
    suspend fun getJsonWithRoute(url: String, allowDirectFallback: Boolean = false): GitHubApiResponse =
        withContext(Dispatchers.IO) {
            val host = runCatching { URI(url).host?.lowercase() }.getOrNull()
            require(host == GITHUB_API_HOST) { "GitHubApi only accepts $GITHUB_API_HOST URLs" }
            val now = System.currentTimeMillis()
            if (now < rateLimitedUntilMs) throw GitHubRateLimitException(rateLimitedUntilMs / 1000)

            val token = if (tokenRejected) {
                null
            } else {
                tokenLookup.tokenFor(GITHUB_TOKEN_HOST)?.takeIf { it.isNotBlank() }
            }
            // 尝试计划：(客户端, 是否带 token)。先代理路线，401 去 token；
            // 允许直连兜底时再真直连（同样先带 token、401 去 token）。
            val plan: List<Pair<OkHttpClient, Boolean>> = buildList {
                add(client to (token != null))
                if (token != null) add(client to false)
                if (allowDirectFallback) {
                    add(directClient to (token != null))
                    if (token != null) add(directClient to false)
                }
            }
            var lastError: IOException? = null
            var previous: Attempt.Failed? = null
            for ((attemptClient, withToken) in plan) {
                if (withToken && tokenRejected) continue
                val prev = previous
                if (prev != null && !shouldContinue(prev, attemptClient, withToken)) continue
                val attempt = attempt(url, attemptClient, if (withToken) token else null, now)
                when (attempt) {
                    is Attempt.Success -> return@withContext GitHubApiResponse(attempt.body, attemptClient === directClient)
                    is Attempt.RateLimited -> throw GitHubRateLimitException(attempt.resetSec)
                    is Attempt.Failed -> {
                        if (attempt.code == 401 && withToken) tokenRejected = true
                        lastError = attempt.error
                        previous = attempt
                    }
                }
            }
            throw lastError ?: IOException("Empty body")
        }

    private fun shouldContinue(prev: Attempt.Failed, nextClient: OkHttpClient, nextWithToken: Boolean): Boolean =
        githubApiShouldContinue(prev.code, sameClient = nextClient === prev.client, nextWithToken)

    private sealed interface Attempt {
        data class Success(val body: String) : Attempt
        data class RateLimited(val resetSec: Long) : Attempt
        data class Failed(val client: OkHttpClient, val code: Int?, val error: IOException) : Attempt
    }

    private fun attempt(url: String, attemptClient: OkHttpClient, token: String?, now: Long): Attempt {
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "hulicode-android")
            .get()
        token?.let { builder.header("Authorization", "Bearer $it") }
        return try {
            attemptClient.newCall(builder.build()).execute().use { response ->
                if (isGitHubRateLimited(response.code, response.header("X-RateLimit-Remaining"))) {
                    val resetSec = response.header("X-RateLimit-Reset")?.toLongOrNull()
                        ?: (now / 1000 + DEFAULT_RATE_LIMIT_RETRY_SECONDS)
                    rateLimitedUntilMs = resetSec * 1000
                    FileLogger.w(TAG, "GitHub API 限流，额度恢复 epoch=$resetSec")
                    Attempt.RateLimited(resetSec)
                } else if (!response.isSuccessful) {
                    Attempt.Failed(attemptClient, response.code, IOException("HTTP ${response.code}"))
                } else {
                    val body = response.body?.string()
                    if (body == null) {
                        Attempt.Failed(attemptClient, null, IOException("Empty body"))
                    } else {
                        Attempt.Success(body)
                    }
                }
            }
        } catch (e: IOException) {
            Attempt.Failed(attemptClient, null, e)
        }
    }

    private companion object {
        const val TAG = "GitHubApi"
        const val GITHUB_API_HOST = "api.github.com"
        const val GITHUB_TOKEN_HOST = "github.com"
        const val DEFAULT_RATE_LIMIT_RETRY_SECONDS = 60L
    }
}

/** 上一次失败后是否值得试下一条路线：401 只值得去 token，网络/代理类失败只值得换路线。 */
internal fun githubApiShouldContinue(code: Int?, sameClient: Boolean, nextWithToken: Boolean): Boolean =
    when {
        code == 401 -> !nextWithToken
        code == null || code in setOf(403, 407, 502, 503, 504) -> !sameClient
        else -> false
    }
