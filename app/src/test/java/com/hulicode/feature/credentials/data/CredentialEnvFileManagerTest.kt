package com.hulicode.feature.credentials.data

import com.hulicode.feature.credentials.domain.model.GenericCredential
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CredentialEnvFileManagerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun cred(
        name: String = "srv", secret: String = "old-secret",
        server: String = "https://a.example", username: String = "alice"
    ) = GenericCredential(id = "id1", name = name, server = server, username = username, secret = secret)

    private fun envText(dir: File) = File(dir, "credential-env.sh").readText()

    @Test
    fun editAfterInject_refreshWritesLatestValues() {
        val dir = tmp.newFolder()
        val manager = CredentialEnvFileManager(dir)
        manager.inject(cred(), listOf(cred()))
        assertTrue(envText(dir).contains("old-secret"))

        // 手动修改密钥/服务器/用户名后仓储变更触发 refresh，无需重新添加。
        val edited = cred(secret = "new-secret", server = "https://b.example", username = "bob")
        manager.refresh(listOf(edited))
        val text = envText(dir)
        assertTrue(text.contains("new-secret"))
        assertTrue(text.contains("https://b.example"))
        assertTrue(text.contains("bob"))
        assertFalse(text.contains("old-secret"))
    }

    @Test
    fun renameAfterInject_oldAndNewVarNamesBothExportLatest() {
        val dir = tmp.newFolder()
        val manager = CredentialEnvFileManager(dir)
        manager.inject(cred(name = "old-name"), listOf(cred(name = "old-name")))

        val renamed = cred(name = "new-name", secret = "rotated")
        manager.refresh(listOf(renamed))
        val text = envText(dir)
        assertTrue(text.contains("export HULICODE_CRED_OLD_NAME='rotated'"))
        assertTrue(text.contains("export HULICODE_CRED_NEW_NAME='rotated'"))
    }

    @Test
    fun deleteAfterInject_removesEnvFile() {
        val dir = tmp.newFolder()
        val manager = CredentialEnvFileManager(dir)
        manager.inject(cred(), listOf(cred()))
        manager.refresh(emptyList())
        assertFalse(File(dir, "credential-env.sh").exists())
    }

    @Test
    fun secondInject_keepsFirstCredential() {
        val dir = tmp.newFolder()
        val manager = CredentialEnvFileManager(dir)
        val first = cred()
        val second = GenericCredential(id = "id2", name = "api", secret = "api-key")
        manager.inject(first, listOf(first, second))
        manager.inject(second, listOf(first, second))
        val text = envText(dir)
        assertTrue(text.contains("old-secret"))
        assertTrue(text.contains("api-key"))
    }

    @Test
    fun stateSurvivesRestart_refreshStillUpdates() {
        val dir = tmp.newFolder()
        CredentialEnvFileManager(dir).inject(cred(), listOf(cred()))
        // 模拟重启/备份还原后新实例：凭注入记录继续刷新最新值。
        val edited = cred(secret = "after-restore")
        CredentialEnvFileManager(dir).refresh(listOf(edited))
        assertTrue(envText(dir).contains("after-restore"))
    }
}
