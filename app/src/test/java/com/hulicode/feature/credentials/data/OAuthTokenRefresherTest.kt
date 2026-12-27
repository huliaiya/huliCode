package com.hulicode.feature.credentials.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.hulicode.feature.credentials.data.remote.GitHubDeviceFlowClient
import com.hulicode.feature.credentials.data.remote.GitOAuthClient
import com.hulicode.feature.credentials.domain.OAuthTokens
import com.hulicode.feature.credentials.domain.model.GitCredential
import com.hulicode.feature.credentials.domain.model.OAuthAppConfig
import com.hulicode.feature.credentials.domain.repository.CredentialRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * OAuth refresh token 轮换丢失回归：服务端轮换后旧 refresh 立即失效，
 * 回写仓储失败时新令牌必须保留（journal/内存）并在下次调用恢复落盘，
 * 不能退回旧凭据、更不能拿失效的旧 refresh 再刷新。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class OAuthTokenRefresherTest {

    private class FakeRepository(initial: GitCredential) : CredentialRepository {
        val state = MutableStateFlow(listOf(initial))
        var failSaves = false
        var saveAttempts = 0

        override fun getAll(): Flow<List<GitCredential>> = state
        override suspend fun findForHost(host: String): GitCredential? =
            state.value.firstOrNull { it.host == host }
        override suspend fun findForRemote(url: String): List<GitCredential> = state.value
        override suspend fun findById(id: String): GitCredential? =
            state.value.firstOrNull { it.id == id }
        override suspend fun save(credential: GitCredential) {
            saveAttempts++
            if (failSaves) throw IllegalStateException("disk full")
            state.value = state.value.map { if (it.id == credential.id) credential else it }
        }
        override suspend fun delete(id: String) = Unit
        override suspend fun markVerified(id: String, ok: Boolean, message: String?) = Unit
        override suspend fun setDefault(id: String) = Unit
    }

    @Test
    fun `轮换后回写失败保留新令牌下次恢复落盘`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val expired = GitCredential(
            id = "gitlab.com#alice",
            host = "gitlab.com",
            username = "alice",
            token = "old-access",
            platformId = "gitlab",
            oauthRefreshToken = "old-refresh",
            oauthExpiresAt = System.currentTimeMillis() - 1000,
            oauthClientId = "client-1"
        )
        val repository = FakeRepository(expired).apply { failSaves = true }
        val gitOAuthClient = mockk<GitOAuthClient>()
        coEvery {
            gitOAuthClient.refresh(any(), any(), any(), any(), any(), any())
        } returns OAuthTokens("new-access", "new-refresh", 3600)
        val store = mockk<OAuthAppConfigStore>()
        every { store.load(any()) } returns OAuthAppConfig("gitlab", "client-1", "")
        val refresher = OAuthTokenRefresher(
            context, repository, gitOAuthClient, mockk<GitHubDeviceFlowClient>(), store
        )

        // 回写全失败：仍返回新令牌，不退回旧凭据。
        val first = refresher.refreshIfExpired(expired)
        assertEquals("new-access", first.token)
        assertEquals("new-refresh", first.oauthRefreshToken)
        assertEquals("old-refresh", repository.state.value.single().oauthRefreshToken)

        // 仓储恢复后下次调用先把 journal/内存中的新令牌落盘，不再刷新。
        repository.failSaves = false
        val second = refresher.refreshIfExpired(expired)
        assertEquals("new-access", second.token)
        assertEquals("new-refresh", repository.state.value.single().oauthRefreshToken)
    }
}
