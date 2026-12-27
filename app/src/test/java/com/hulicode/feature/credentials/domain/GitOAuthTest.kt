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
}
