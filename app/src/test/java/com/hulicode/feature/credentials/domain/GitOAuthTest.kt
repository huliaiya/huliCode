package com.hulicode.feature.credentials.domain

import com.hulicode.feature.credentials.domain.model.GitOAuth
import com.hulicode.feature.credentials.domain.model.OAuthAppConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitOAuthTest {

    @Test
    fun defaultClientIds_gitlabBuiltinGiteeRequiresOwnApp() {
        // GitLab 设备码无 secret，内置自有应用 client_id；Gitee 换 token 必须带
        // secret，内置 id 配不上用户填写的 secret，故无默认值、必须填自有应用。
        assertEquals(
            "42703f956f715756eb13731b39f04a409c4f72cb5512ec042f928e68b1709111",
            GitOAuth.defaultClientId("gitlab")
        )
        assertEquals("2cc0f688fa57ef3538c0f5633feaf7b0654f2af0f3d3c68f0df74891004ee20f", GitOAuth.defaultClientId("gitee"))
        assertFalse(OAuthAppConfig("gitlab").isReady)
        assertFalse(OAuthAppConfig("gitee").isReady)
        assertFalse(OAuthAppConfig("gitee", clientId = "id").isReady)
        assertFalse(OAuthAppConfig("gitee", clientSecret = "s").isReady)
        assertTrue(OAuthAppConfig("gitlab", clientId = "id").isReady)
        assertTrue(OAuthAppConfig("gitee", clientId = "id", clientSecret = "s").isReady)
    }

    @Test
    fun giteeProxy_readyWithoutSecretOnlyForBuiltinApp() {
        val proxy = GitOAuth.DEFAULT_GITEE_PROXY_URL
        assertTrue(GitOAuth.isValidProxyUrl(proxy))
        // 任意其它 HTTPS 代换地址一律拒绝（防授权码/refresh 被发往任意服务器）。
        assertFalse(GitOAuth.isValidProxyUrl("https://hulicode-gitee-oauth.example.workers.dev"))
        assertFalse(GitOAuth.isValidProxyUrl("http://example.workers.dev"))
        assertFalse(GitOAuth.isValidProxyUrl("https://user@example.workers.dev"))
        assertFalse(GitOAuth.isValidProxyUrl("https://example.workers.dev/?x=1"))
        assertEquals("$proxy/gitee/token", GitOAuth.proxyEndpoint("$proxy/", "/gitee/token"))
        // 双入口：自有域名优先、workers.dev 兜底；存量 workers.dev 配置也轮换。
        assertTrue(GitOAuth.isValidProxyUrl(GitOAuth.FALLBACK_GITEE_PROXY_URL))
        assertEquals(
            listOf(GitOAuth.DEFAULT_GITEE_PROXY_URL, GitOAuth.FALLBACK_GITEE_PROXY_URL),
            GitOAuth.proxyBaseUrls(GitOAuth.FALLBACK_GITEE_PROXY_URL)
        )
        assertEquals(emptyList<String>(), GitOAuth.proxyBaseUrls("https://example.com"))
        assertNull(GitOAuth.proxyEndpoint("http://example.workers.dev", "/gitee/token"))
        // 内置应用 + 代换地址：无 Secret 也可授权；自有应用不能用代换。
        assertTrue(
            OAuthAppConfig("gitee", GitOAuth.DEFAULT_GITEE_CLIENT_ID, "", proxy).isReady
        )
        assertFalse(OAuthAppConfig("gitee", "my-id", "", proxy).isReady)
        assertFalse(
            OAuthAppConfig("gitee", GitOAuth.DEFAULT_GITEE_CLIENT_ID, "", "http://x.dev").isReady
        )
        // 旧版 Worker 无意图接口（404）才回退无意图代换；其它错误不回退。
        assertTrue(GitOAuth.isLegacyProxyIntentMissing("not_found"))
        assertTrue(GitOAuth.isLegacyProxyIntentMissing("http_404"))
        assertFalse(GitOAuth.isLegacyProxyIntentMissing("intent_unavailable"))
        assertFalse(GitOAuth.isLegacyProxyIntentMissing("rate_limit_backend_required"))
        assertFalse(GitOAuth.isLegacyProxyIntentMissing(null))
    }

    @Test
    fun giteeAuthorizeUrl_containsClientRedirectScopeState() {
        val url = GitOAuth.giteeAuthorizeUrl("my id", "st ate")
        assertTrue(url.startsWith("https://gitee.com/oauth/authorize?"))
        assertTrue(url.contains("client_id=my+id"))
        assertTrue(url.contains("redirect_uri=http%3A%2F%2F127.0.0.1%3A53682%2Foauth%2Fgitee%2Fcallback"))
        assertTrue(url.contains("response_type=code"))
        assertTrue(url.contains("state=st+ate"))
    }

    @Test
    fun parseCallbackCode_fullUrlAndBareCode() {
        val (code, state) = GitOAuth.parseCallbackCode(
            "http://127.0.0.1:53682/oauth/gitee/callback?code=abc123&state=xyz"
        )!!
        assertEquals("abc123", code)
        assertEquals("xyz", state)
        assertEquals("abc123" to null, GitOAuth.parseCallbackCode(" abc123 "))
        assertNull(GitOAuth.parseCallbackCode(""))
        assertNull(GitOAuth.parseCallbackCode("http://127.0.0.1:53682/oauth/gitee/callback?state=xyz"))
        assertNull(GitOAuth.parseCallbackCode("not a code"))
    }

    @Test
    fun pkceChallenge_rfc7636Vector() {
        // RFC 7636 附录 B 测试向量。
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            GitOAuth.pkceChallenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
        )
    }

    @Test
    fun gitlabScope_narrowedWithoutFullApi() {
        assertFalse(GitOAuth.GITLAB_SCOPE.split(" ").contains("api"))
        assertTrue(GitOAuth.GITLAB_SCOPE.contains("write_repository"))
    }

    @Test
    fun verificationUri_onlyTrustedHttpsHosts() {
        assertTrue(GitOAuth.isTrustedVerificationUri("github", "https://github.com/login/device"))
        assertTrue(GitOAuth.isTrustedVerificationUri("gitlab", "https://gitlab.com/oauth/authorize_device"))
        assertFalse(GitOAuth.isTrustedVerificationUri("github", "http://github.com/login/device"))
        assertFalse(GitOAuth.isTrustedVerificationUri("github", "https://github.com.evil.example/login/device"))
        assertFalse(GitOAuth.isTrustedVerificationUri("gitlab", "https://github.com/login/device"))
        assertFalse(GitOAuth.isTrustedVerificationUri("github", "https://user@github.com/login/device"))
    }

    @Test
    fun stateMatches_constantTimeSemantics() {
        assertTrue(GitOAuth.stateMatches("abc", "abc"))
        assertFalse(GitOAuth.stateMatches("abc", "abd"))
        assertFalse(GitOAuth.stateMatches("abc", null))
    }

    @Test
    fun expiresAt_handlesMissing() {
        assertEquals(1_000L + 7_200_000L, GitOAuth.expiresAt(1_000L, 7200L))
        assertNull(GitOAuth.expiresAt(1_000L, null))
        assertNull(GitOAuth.expiresAt(1_000L, 0L))
    }

    @Test
    fun isExpectedHost_onlyOfficialHosts() {
        assertTrue(GitOAuth.isExpectedHost("github", "github.com"))
        assertTrue(GitOAuth.isExpectedHost("gitlab", "GitLab.com"))
        assertTrue(GitOAuth.isExpectedHost("gitee", "gitee.com"))
        assertFalse(GitOAuth.isExpectedHost("gitlab", "evil.example"))
        assertFalse(GitOAuth.isExpectedHost("github", "gitlab.com"))
        assertFalse(GitOAuth.isExpectedHost("unknown", "github.com"))
    }

    @Test
    fun refreshEndpoint_selfHostedGitLabNeedsLocallyConfiguredClient() {
        // 官方 host 走官方端点。
        assertEquals(
            "https://gitlab.com/oauth/token",
            GitOAuth.refreshEndpoint(
                "gitlab", "gitlab.com", null,
                GitOAuth.DEFAULT_GITLAB_CLIENT_ID, GitOAuth.DEFAULT_GITLAB_CLIENT_ID
            )
        )
        // 自建实例 + 本机配置的自有 client_id：走实例自己的端点（含自定义端口）。
        assertEquals(
            "https://git.example.com:8443/oauth/token",
            GitOAuth.refreshEndpoint("gitlab", "git.example.com", 8443, "my-client", "my-client")
        )
        // 备份塞入的第三方 host：本机没配这个 client_id，拒绝发送 refresh token。
        assertNull(
            GitOAuth.refreshEndpoint(
                "gitlab", "evil.example", null, "attacker-client",
                GitOAuth.DEFAULT_GITLAB_CLIENT_ID
            )
        )
        // 默认 client_id 配自建 host 拒绝（默认应用只属于 gitlab.com）。
        assertNull(
            GitOAuth.refreshEndpoint(
                "gitlab", "git.example.com", null,
                GitOAuth.DEFAULT_GITLAB_CLIENT_ID, GitOAuth.DEFAULT_GITLAB_CLIENT_ID
            )
        )
        // GitHub/Gitee 非官方 host 拒绝。
        assertNull(GitOAuth.refreshEndpoint("github", "evil.example", null, "c", "c"))
        assertNull(GitOAuth.refreshEndpoint("gitee", "evil.example", null, "c", "c"))
    }
}
