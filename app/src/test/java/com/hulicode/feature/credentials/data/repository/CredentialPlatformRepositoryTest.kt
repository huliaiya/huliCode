package com.hulicode.feature.credentials.data.repository

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.hulicode.feature.credentials.domain.model.GitCredential
import com.hulicode.feature.credentials.domain.model.GitCredentialAuthType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class CredentialPlatformRepositoryTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `同平台可存多个账号并按远程地址匹配不串平台`() = runTest {
        val repo = FileCredentialRepository(context)
        repo.save(GitCredential(id = "gitee|gitee.com|alice", host = "gitee.com", username = "alice", token = "g1", platformId = "gitee"))
        repo.save(GitCredential(id = "gitee|gitee.com|bob", host = "gitee.com", username = "bob", token = "g2", platformId = "gitee"))
        repo.save(GitCredential(id = "github|github.com|alice", host = "github.com", username = "alice", token = "h1", platformId = "github"))

        val gitee = repo.findForRemote("https://gitee.com/team/repo.git")
        assertEquals(setOf("alice", "bob"), gitee.map { it.username }.toSet())
        assertTrue(gitee.all { it.platformId == "gitee" })

        val github = repo.findForRemote("git@github.com:team/repo.git")
        assertEquals(listOf("alice"), github.map { it.username })
        assertEquals("github", github.single().platformId)

        val unknown = repo.findForRemote("https://git.example.com/team/repo.git")
        assertTrue(unknown.isEmpty())
    }

    @Test
    fun `掩码只显示末尾四位`() {
        val cred = GitCredential(id = "1", host = "gitee.com", username = "u", token = "abcdef123456")
        assertEquals("••••3456", cred.maskedToken)
        assertEquals("••••", GitCredential(id = "2", host = "gitee.com", username = "u", token = "abc").maskedToken)
    }

    @Test
    fun `重新加载保留平台与验证状态并支持设默认账号`() = runTest {
        val repo = FileCredentialRepository(context)
        repo.save(GitCredential(id = "a", host = "gitee.com", username = "alice", token = "t1", platformId = "gitee"))
        repo.save(GitCredential(id = "b", host = "gitee.com", username = "bob", token = "t2", platformId = "gitee"))
        repo.markVerified("b", true, null)
        repo.setDefault("b")

        val reloaded = FileCredentialRepository(context)
        val all = reloaded.getAll().first()
        assertEquals(listOf("b", "a"), all.filter { it.host == "gitee.com" }.map { it.id })
        val bob = all.first { it.id == "b" }
        assertTrue(bob.lastVerifiedOk == true)
        assertEquals("gitee", bob.platformId)
        assertEquals("bob", reloaded.findForHost("gitee.com")?.username)

        val ssh = GitCredential(
            id = "ssh-1",
            host = "git.example.com",
            username = "git",
            platformId = "gitea",
            authType = GitCredentialAuthType.SSH,
            sshPublicKey = "ssh-rsa AAAA"
        )
        repo.save(ssh)
        val reloaded2 = FileCredentialRepository(context).getAll().first()
        val loadedSsh = reloaded2.firstOrNull { it.host == "git.example.com" && it.authType == GitCredentialAuthType.SSH }
        assertFalse(loadedSsh == null)
        assertEquals("git.example.com", loadedSsh!!.host)
    }
}
