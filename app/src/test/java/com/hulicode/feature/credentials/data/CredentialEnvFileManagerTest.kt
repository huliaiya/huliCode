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
    fun editSecretAfterInject_refreshRevokesUntilReapproved() {
        val dir = tmp.newFolder()
        val manager = CredentialEnvFileManager(dir)
        manager.inject(cred(), listOf(cred()))
        assertTrue(envText(dir).contains("old-secret"))

        // secret 被修改后新明文不自动刷新进绑定目录：注入撤销，需重新批准 use。
        val edited = cred(secret = "new-secret", server = "https://b.example", username = "bob")
        manager.refresh(listOf(edited))
        assertFalse(File(dir, "credential-env.sh").exists())

        // 重新批准后注入最新值。
        manager.inject(edited, listOf(edited))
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

        // 只重命名（secret 不变）：新旧变量名都导出同一值。
        val renamed = cred(name = "new-name")
        manager.refresh(listOf(renamed))
        val text = envText(dir)
        assertTrue(text.contains("export HULICODE_CRED_OLD_NAME='old-secret'"))
        assertTrue(text.contains("export HULICODE_CRED_NEW_NAME='old-secret'"))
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
    fun forgedStateWithoutHmac_notTrusted() {
        val envDir = tmp.newFolder()
        val stateDir = tmp.newFolder()
        // 容器伪造无签名 state，试图把未批准凭据注入环境文件。
        File(stateDir, "credential-env-state.json")
            .writeText("{\"id1\":[\"HULICODE_CRED_SRV\"]}")
        CredentialEnvFileManager(envDir, stateDir).refresh(listOf(cred()))
        assertFalse(File(envDir, "credential-env.sh").exists())
    }

    @Test
    fun tamperedSignedState_notTrusted() {
        val envDir = tmp.newFolder()
        val stateDir = tmp.newFolder()
        CredentialEnvFileManager(envDir, stateDir).inject(cred(), listOf(cred()))
        val stateFile = File(stateDir, "credential-env-state.json")
        stateFile.writeText(stateFile.readText().replace("HULICODE_CRED_SRV", "HULICODE_CRED_EVIL"))
        File(envDir, "credential-env.sh").delete()
        CredentialEnvFileManager(envDir, stateDir).refresh(listOf(cred()))
        assertFalse(File(envDir, "credential-env.sh").exists())
    }

    @Test
    fun legacyEnvFile_notAdopted() {
        val envDir = tmp.newFolder()
        val stateDir = tmp.newFolder()
        // 旧版 env 文件（或容器伪造的）不再自动接管信任。
        File(envDir, "credential-env.sh").writeText("export HULICODE_CRED_SRV='x'\n")
        CredentialEnvFileManager(envDir, stateDir).refresh(listOf(cred()))
        assertFalse(File(envDir, "credential-env.sh").exists())
    }

    @Test
    fun render_dropsShellInjectionVarNames() {
        val text = CredentialEnvFileManager.render(
            listOf(cred() to setOf("HULICODE_CRED_SRV;rm -rf /", "HULICODE_CRED_OK"))
        )
        assertFalse(text.contains("rm -rf"))
        assertTrue(text.contains("export HULICODE_CRED_OK="))
    }

    @Test
    fun sameNameCredentials_getDistinctVarNames() {
        val dir = tmp.newFolder()
        val manager = CredentialEnvFileManager(dir)
        val first = GenericCredential(id = "id1", name = "srv", secret = "first-secret")
        val second = GenericCredential(id = "id2", name = "srv", secret = "second-secret")
        val all = listOf(first, second)
        manager.inject(first, all)
        manager.inject(second, all)
        val text = envText(dir)
        assertTrue(text.contains("first-secret"))
        assertTrue(text.contains("second-secret"))
        assertTrue(manager.effectiveEnvVarName(first, all) != manager.effectiveEnvVarName(second, all))
    }

    @Test
    fun stateSurvivesRestart_refreshStillUpdates() {
        val dir = tmp.newFolder()
        CredentialEnvFileManager(dir).inject(cred(), listOf(cred()))
        // 模拟重启后新实例：secret 未变时凭注入记录继续刷新；
        // secret 已变则撤销注入（见 editSecretAfterInject 用例）。
        CredentialEnvFileManager(dir).refresh(listOf(cred()))
        assertTrue(envText(dir).contains("old-secret"))
    }

    @Test
    fun expiredInject_removesEnvFileOnRefreshAndRestart() {
        val dir = tmp.newFolder()
        var now = 1_000_000L
        CredentialEnvFileManager(dir, nowMs = { now }).inject(cred(), listOf(cred()))
        assertTrue(File(dir, "credential-env.sh").exists())
        now += CredentialEnvFileManager.INJECT_TTL_MS + 1
        CredentialEnvFileManager(dir, nowMs = { now }).refresh(listOf(cred()))
        assertFalse(File(dir, "credential-env.sh").exists())
    }

    @Test
    fun newInject_doesNotReviveOrExtendOtherInject() {
        val dir = tmp.newFolder()
        var now = 1_000_000L
        val first = cred()
        val second = GenericCredential(id = "id2", name = "api", secret = "api-key")
        val all = listOf(first, second)
        val manager = CredentialEnvFileManager(dir, nowMs = { now })
        manager.inject(first, all)
        // 第一条即将过期时注入第二条：第一条仍按自己的时刻过期。
        now += CredentialEnvFileManager.INJECT_TTL_MS - 1_000
        manager.inject(second, all)
        assertTrue(envText(dir).contains("old-secret"))
        now += 2_000
        manager.refresh(all)
        val text = envText(dir)
        assertFalse(text.contains("old-secret"))
        assertTrue(text.contains("api-key"))
        // 第一条已过期后再注入第三条，也不能把它复活。
        val third = GenericCredential(id = "id3", name = "third", secret = "third-secret")
        manager.inject(third, all + third)
        val after = envText(dir)
        assertFalse(after.contains("old-secret"))
        assertTrue(after.contains("third-secret"))
    }

    @Test
    fun render_selfDeletesAfterSource() {
        val text = CredentialEnvFileManager.render(
            listOf(cred() to setOf("HULICODE_CRED_SRV"))
        )
        assertTrue(text.trimEnd().endsWith("rm -f -- ~/.hulicode/credential-env.sh"))
    }

    @Test
    fun consumedEnvFile_refreshAndInjectDoNotRevive() {
        val dir = tmp.newFolder()
        val stateDir = tmp.newFolder()
        val manager = CredentialEnvFileManager(dir, stateDir)
        val first = cred()
        val second = GenericCredential(id = "id2", name = "api", secret = "api-key")
        val all = listOf(first, second)
        manager.inject(first, all)
        // 模拟 shell source 后自删。
        assertTrue(File(dir, "credential-env.sh").delete())
        // 仓储变更触发的 refresh 不得复活已消费明文。
        manager.refresh(all)
        assertFalse(File(dir, "credential-env.sh").exists())
        // 之后批准另一条：文件只含新批准的，不带回已消费的旧凭据。
        manager.inject(second, all)
        val text = envText(dir)
        assertTrue(text.contains("api-key"))
        assertFalse(text.contains("old-secret"))
    }

    @Test
    fun consumedBeforeRestart_notRevivedOnRefresh() {
        val dir = tmp.newFolder()
        val stateDir = tmp.newFolder()
        CredentialEnvFileManager(dir, stateDir).inject(cred(), listOf(cred()))
        assertTrue(File(dir, "credential-env.sh").delete())
        // 重启后新实例：注入记录不得把已消费明文写回绑定目录。
        CredentialEnvFileManager(dir, stateDir).refresh(listOf(cred()))
        assertFalse(File(dir, "credential-env.sh").exists())
    }
}
