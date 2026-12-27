package com.hulicode.feature.credentials.data.repository

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.hulicode.feature.credentials.domain.model.GitCredential
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * git-credentials 文件的读取容错与写回保护。
 *
 * 回归点：以前任一行解析失败会让整文件归空，之后一次保存就把磁盘上的凭据覆盖成空文件。
 * 现在坏行只丢自己；整文件读不出来或一条都解不出时，拒绝一切写回。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class FileCredentialRepositoryTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val file: File get() = File(File(context.filesDir, "credentials-private"), "git-credentials")
    private val metaFile: File
        get() = File(File(context.filesDir, "credentials-private"), "git-credentials-meta.json")

    private fun writePlain(text: String) {
        file.parentFile?.mkdirs()
        file.writeText(text)
    }

    private fun writeMeta(text: String) {
        metaFile.parentFile?.mkdirs()
        metaFile.writeText(text)
    }

    @Test
    fun `坏行只丢自己，其他凭据保留且可继续保存`() = runTest {
        writePlain(
            """
            https://alice:secret@good.example.com
            https://bob:%zz@bad.example.com
            not-a-credential-line
            https://carol:tok@other.example.com
            """.trimIndent()
        )
        val repo = FileCredentialRepository(context)

        val loaded = repo.getAll().first()
        assertEquals(listOf("good.example.com", "other.example.com"), loaded.map { it.host })
        assertEquals("carol", loaded.last().username)

        repo.save(GitCredential("new.example.com", "new.example.com", "dave", "pw"))

        val reloaded = FileCredentialRepository(context).getAll().first()
        assertEquals(setOf("good.example.com", "other.example.com", "new.example.com"), reloaded.map { it.host }.toSet())
        assertEquals("carol", reloaded.first { it.host == "other.example.com" }.username)
    }

    @Test
    fun `非空却解不出任何凭据的文件拒绝被覆盖`() = runTest {
        val garbage = "definitely not a credential store"
        writePlain(garbage)
        val repo = FileCredentialRepository(context)

        assertTrue(repo.getAll().first().isEmpty())

        // 写操作抛错而非静默成功，调用方才能如实报错。
        assertTrue(runCatching {
            repo.save(GitCredential("x.example.com", "x.example.com", "u", "t"))
        }.isFailure)
        assertTrue(runCatching { repo.delete("whatever") }.isFailure)
        repo.purgeDerivedFile()

        assertEquals(garbage, file.readText())
    }

    @Test
    fun `旧绑定目录凭据迁入私有目录并删除旧文件`() = runTest {
        val legacy = File(File(context.filesDir, "hulicode"), "git-credentials")
        legacy.parentFile?.mkdirs()
        legacy.writeText("https://alice:secret@legacy.example.com\n")
        val repo = FileCredentialRepository(context)
        assertEquals(listOf("legacy.example.com"), repo.getAll().first().map { it.host })
        // 容器绑定目录与私有目录都不再留 base64 派生令牌文件，
        // 令牌只存加密元数据。
        assertTrue(!legacy.exists())
        assertTrue(!file.exists())
        assertTrue(metaFile.exists())
    }

    @Test
    fun `非法host拒绝保存防注入`() = runTest {
        val repo = FileCredentialRepository(context)
        val badHosts = listOf("evil.com@attacker.example", "a b.example", "x/y.example", "host:22", "")
        badHosts.forEach { host ->
            val result = runCatching {
                repo.save(GitCredential(id = "x", host = host, username = "u", token = "t"))
            }
            assertTrue("host=$host 应被拒绝", result.isFailure)
        }
    }

    @Test
    fun `元数据密钥解密失败时写操作保留原始密文`() = runTest {
        // P1-6 回归：私钥/refresh 解不出时，保存其他凭据、标记验证、设默认
        // 都不得把原始密文覆盖成空串。
        writeMeta(
            """
            {"credentials":[{
              "id":"ssh.example.com#alice","host":"ssh.example.com","username":"alice",
              "platformId":"generic","email":"","authType":"SSH",
              "tokenEnc":"bogus-token-ciphertext",
              "sshPrivateKeyEnc":"bogus-private-key-ciphertext",
              "sshPublicKey":"ssh-ed25519 AAAA",
              "oauthRefreshTokenEnc":"bogus-refresh-ciphertext",
              "oauthClientId":"client-1"
            }]}
            """.trimIndent()
        )
        val repo = FileCredentialRepository(context)
        val loaded = repo.getAll().first().single()
        assertTrue(loaded.secretUnreadable)
        assertEquals("", loaded.sshPrivateKey)

        repo.save(GitCredential("other.example.com", "other.example.com", "bob", "tok"))
        repo.markVerified(loaded.id, ok = true, message = null)
        repo.setDefault(loaded.id)

        val metaText = metaFile.readText()
        assertTrue(metaText.contains("bogus-token-ciphertext"))
        assertTrue(metaText.contains("bogus-private-key-ciphertext"))
        assertTrue(metaText.contains("bogus-refresh-ciphertext"))
        assertTrue(metaText.contains("other.example.com"))
    }

    @Test
    fun `还原覆盖后回滚写回旧快照仍保留原始密文`() = runTest {
        // P1-9 回归：解密失败的私钥被备份还原的新明文覆盖后，还原失败回滚
        // 写回旧快照（明文为空、secretUnreadable=true）不得把原始密文抹掉。
        writeMeta(
            """
            {"credentials":[{
              "id":"ssh.example.com#alice","host":"ssh.example.com","username":"alice",
              "platformId":"generic","email":"","authType":"SSH",
              "tokenEnc":"","sshPrivateKeyEnc":"bogus-private-key-ciphertext",
              "sshPublicKey":"ssh-ed25519 AAAA","oauthRefreshTokenEnc":"",
              "oauthClientId":""
            }]}
            """.trimIndent()
        )
        val repo = FileCredentialRepository(context)
        val snapshot = repo.getAll().first().single()
        assertTrue(snapshot.secretUnreadable)

        // 还原：同 id 写入新私钥明文（加密可用性由测试环境决定，失败则跳过后半段）。
        val restored = snapshot.copy(
            sshPrivateKey = "-----BEGIN OPENSSH PRIVATE KEY-----\nnew\n-----END OPENSSH PRIVATE KEY-----",
            secretUnreadable = false
        )
        val saveResult = runCatching { repo.save(restored) }
        if (saveResult.isSuccess) {
            // 回滚：写回旧快照。
            repo.save(snapshot)
            assertTrue(metaFile.readText().contains("bogus-private-key-ciphertext"))
        }
    }

    @Test
    fun `元数据整文件不可读时拒绝一切写回`() = runTest {
        val garbage = "not json at all {{{"
        writeMeta(garbage)
        val repo = FileCredentialRepository(context)

        assertTrue(runCatching {
            repo.save(GitCredential("x.example.com", "x.example.com", "u", "t"))
        }.isFailure)
        assertTrue(runCatching { repo.delete("whatever") }.isFailure)
        assertTrue(runCatching {
            repo.markVerified("whatever", ok = true, message = null)
        }.isFailure)
        assertTrue(runCatching { repo.setDefault("whatever") }.isFailure)

        assertEquals(garbage, metaFile.readText())
        assertTrue(!file.exists() || file.readText().isBlank())
    }

    @Test
    fun `加密元数据往返一致且不生成派生文件，新实例读到全部凭据`() = runTest {
        val repo = FileCredentialRepository(context)
        repo.save(GitCredential("a.example.com", "a.example.com", "alice", "pw:a@b"))
        repo.save(GitCredential("b.example.com", "b.example.com", "bob", "tok"))

        assertTrue(!file.exists())
        val reloaded = FileCredentialRepository(context).getAll().first()
        assertEquals(listOf("a.example.com", "b.example.com"), reloaded.map { it.host })
        assertEquals("pw:a@b", reloaded.first { it.host == "a.example.com" }.token)
    }

    @Test
    fun `meta为真源时派生文件残留的已删除凭据不复活`() = runTest {
        val repo = FileCredentialRepository(context)
        repo.save(GitCredential("keep.example.com", "keep.example.com", "alice", "pw1"))
        repo.save(GitCredential("gone.example.com", "gone.example.com", "bob", "pw2"))
        repo.delete("gone.example.com")
        // 模拟删除在 meta 提交后、派生文件重写前进程被杀：派生文件仍有残留行。
        writePlain("https://bob:pw2@gone.example.com\nhttps://alice:pw1@keep.example.com\n")

        val reloaded = FileCredentialRepository(context).getAll().first()
        assertEquals(listOf("keep.example.com"), reloaded.map { it.host })
        // 派生残留并入元数据后即删除。
        assertTrue(!file.exists())
    }

    @Test
    fun `同host同账号不同端口是两条凭据不互相覆盖`() = runTest {
        val repo = FileCredentialRepository(context)
        repo.save(GitCredential("git.example.com#alice", "git.example.com", "alice", "pw443"))
        repo.save(
            GitCredential(
                "git.example.com:8443#alice", "git.example.com", "alice", "pw8443", port = 8443
            )
        )

        val reloaded = FileCredentialRepository(context).getAll().first()
        assertEquals(2, reloaded.size)
        assertEquals("pw443", reloaded.first { (it.port ?: 443) == 443 }.token)
        assertEquals("pw8443", reloaded.first { it.port == 8443 }.token)
    }
}
