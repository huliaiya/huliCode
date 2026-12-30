package com.hulicode.feature.backup.data

import android.content.Context
import com.hulicode.R
import com.hulicode.core.workspace.model.Workspace
import com.hulicode.feature.agent.data.local.dao.AgentMessageDao
import com.hulicode.feature.agent.data.local.dao.ChatSessionDao
import com.hulicode.feature.agent.data.local.dao.TodoItemDao
import com.hulicode.feature.agent.data.local.database.AgentDatabase
import com.hulicode.feature.agent.data.local.entity.AgentMessageEntity
import com.hulicode.feature.agent.data.local.entity.ChatSessionEntity
import com.hulicode.feature.agent.data.local.entity.TodoItemEntity
import com.hulicode.feature.agent.data.repository.CompactionModelSettingsRepository
import com.hulicode.feature.agent.data.repository.DefaultModelSettingsRepository
import com.hulicode.feature.agent.data.repository.ImageGenModelSettingsRepository
import com.hulicode.feature.agent.data.repository.ModelReasoningEffortRepository
import com.hulicode.feature.agent.data.repository.SubagentTierSettingsRepository
import com.hulicode.feature.agent.data.repository.TitleModelSettingsRepository
import com.hulicode.feature.agent.data.repository.VisionModelSettingsRepository
import com.hulicode.feature.agent.domain.mcp.McpConfigRepository
import com.hulicode.feature.agent.domain.mcp.McpManager
import com.hulicode.feature.agent.domain.permission.PermissionRulesRepository
import com.hulicode.feature.agent.domain.skill.SkillConfigRepository
import com.hulicode.feature.backup.domain.BackupCorruptedException
import com.hulicode.feature.backup.domain.BackupCrypto
import com.hulicode.feature.backup.domain.BackupExportSelfCheckException
import com.hulicode.feature.backup.domain.BackupImportException
import com.hulicode.feature.backup.domain.BackupManager
import com.hulicode.feature.backup.domain.BackupOptions
import com.hulicode.feature.backup.domain.BackupWrongPasswordException
import com.hulicode.feature.backup.domain.ConflictPolicy
import com.hulicode.feature.backup.domain.RestoreCategory
import com.hulicode.feature.execution.domain.ContainerInstaller
import com.hulicode.feature.execution.domain.ContainerSettings
import com.hulicode.feature.execution.domain.ExecutionBackendRegistry
import com.hulicode.feature.execution.domain.ExecutionModeStore
import com.hulicode.feature.plugin.domain.PluginManager
import com.hulicode.feature.plugin.runtime.PluginBackupArchiveService
import com.hulicode.feature.settings.data.local.CustomModelMetadataStore
import com.hulicode.feature.settings.data.local.dao.AIProviderDao
import com.hulicode.feature.settings.data.repository.AgentSoundSettingsRepository
import com.hulicode.feature.settings.data.repository.ApprovalNotificationSettingsRepository
import com.hulicode.feature.settings.data.repository.BackgroundSettingsRepository
import com.hulicode.feature.settings.data.repository.GeneralSettingsRepository
import com.hulicode.feature.settings.data.repository.KeepaliveSettingsRepository
import com.hulicode.feature.settings.data.repository.LanguageSettingsRepository
import com.hulicode.feature.settings.data.repository.LiveNotificationSettingsRepository
import com.hulicode.feature.settings.data.repository.LogSettingsRepository
import com.hulicode.feature.settings.data.repository.ProxySettingsRepository
import com.hulicode.feature.settings.data.repository.PushNotificationSettingsRepository
import com.hulicode.feature.settings.data.repository.ScreenOnSettingsRepository
import com.hulicode.feature.settings.data.repository.SyncSettingsRepository
import com.hulicode.feature.settings.data.repository.ThemeSettingsRepository
import com.hulicode.feature.settings.data.repository.ToolSafetySettingsRepository
import com.hulicode.feature.settings.data.repository.UpdateCheckSettingsRepository
import com.hulicode.feature.workspace.data.local.dao.RemoteConnectionDao
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.OutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupRoundTripTest {

    @get:Rule
    val temp = TemporaryFolder()

    @After
    fun tearDown() = unmockkAll()

    private val chatOnlyOptions = BackupOptions(
        providers = false,
        remoteConnections = false,
        chatHistory = true,
        mcpServers = false,
        permissionRules = false,
        appSettings = false,
        workspaceFiles = false,
        skills = false,
        memory = false,
        prompts = false,
        plugins = false,
        modelParameters = false,
        includeSecrets = false
    )

    private class Harness(
        val manager: BackupManager,
        val chatSessionDao: ChatSessionDao,
        val agentMessageDao: AgentMessageDao,
        val todoItemDao: TodoItemDao,
        val aiProviderDao: AIProviderDao,
        val mcpConfigRepository: McpConfigRepository,
        val pluginArchive: PluginBackupArchiveService,
        val restoredSessions: MutableList<ChatSessionEntity>,
        val restoredMessages: MutableList<AgentMessageEntity>,
        val restoredTodos: MutableList<TodoItemEntity>,
        val credentialRepository: com.hulicode.feature.credentials.domain.repository.CredentialRepository,
        val restoredCredentials: MutableList<com.hulicode.feature.credentials.domain.model.GitCredential>,
        val genericCredentialRepository: com.hulicode.feature.credentials.domain.repository.GenericCredentialRepository,
        val restoredGenericCredentials: MutableList<com.hulicode.feature.credentials.domain.model.GenericCredential>,
        val restoredProviders: MutableList<com.hulicode.feature.settings.data.local.entity.AIProviderEntity> =
            mutableListOf()
    ) {
        var sessionPages: List<List<ChatSessionEntity>> = listOf(emptyList())
        var messagePages: List<List<AgentMessageEntity>> = listOf(emptyList())
        var todoPages: List<List<TodoItemEntity>> = listOf(emptyList())
        private var sessionPage = 0
        private var messagePage = 0
        private var todoPage = 0

        fun setExportData(
            sessions: List<ChatSessionEntity>,
            messages: List<AgentMessageEntity>,
            todos: List<TodoItemEntity>
        ) {
            sessionPages = sessions.chunked(500).ifEmpty { listOf(emptyList()) } + listOf(emptyList())
            messagePages = messages.chunked(500).ifEmpty { listOf(emptyList()) } + listOf(emptyList())
            todoPages = todos.chunked(500).ifEmpty { listOf(emptyList()) } + listOf(emptyList())
            sessionPage = 0
            messagePage = 0
            todoPage = 0
        }

        fun nextSessionPage(): List<ChatSessionEntity> = sessionPages[sessionPage++]
        fun nextMessagePage(): List<AgentMessageEntity> = messagePages[messagePage++]
        fun nextTodoPage(): List<TodoItemEntity> = todoPages[todoPage++]
    }

    private fun newHarness(): Harness {
        val cacheDir = temp.newFolder()
        val filesDir = temp.newFolder()
        val hulicodeDir = temp.newFolder()
        val strings = mapOf(
            R.string.backup_import_wrong_password_retry to "WRONG_PASSWORD",
            R.string.backup_import_wrong_password_legacy to "LEGACY_AMBIGUOUS",
            R.string.backup_import_file_corrupted_hint to "CORRUPTED",
            R.string.backup_import_version_too_new_hint to "TOO_NEW",
            R.string.backup_import_not_hulicode_backup_hint to "NOT_BACKUP",
            R.string.backup_export_self_check_failed to "SELF_CHECK_FAILED",
            R.string.backup_secrets_require_password to "SECRETS_NEED_PASSWORD",
            R.string.backup_credentials_require_password to "CREDENTIALS_NEED_PASSWORD"
        )
        val context = mockk<Context>(relaxed = true)
        every { context.cacheDir } returns cacheDir
        every { context.filesDir } returns filesDir
        every { context.getString(any<Int>()) } answers { strings[firstArg<Int>()] ?: "res:${firstArg<Int>()}" }
        every { context.getString(any<Int>(), *anyVararg<Any>()) } answers {
            val res = firstArg<Int>()
            val args = secondArg<Array<*>>()
            when (res) {
                R.string.backup_restore_stage_failed -> "STAGE_FAILED:${args.getOrNull(0)}:${args.getOrNull(1)}"
                R.string.backup_import_read_failed_detail -> "READ_FAILED:${args.getOrNull(0)}"
                else -> "res:$res"
            }
        }

        val chatSessionDao = mockk<ChatSessionDao>(relaxed = true)
        val agentMessageDao = mockk<AgentMessageDao>(relaxed = true)
        val todoItemDao = mockk<TodoItemDao>(relaxed = true)
        val aiProviderDao = mockk<AIProviderDao>(relaxed = true)
        val remoteConnectionDao = mockk<RemoteConnectionDao>(relaxed = true)
        val mcpConfigRepository = mockk<McpConfigRepository>(relaxed = true)
        val mcpManager = mockk<McpManager>(relaxed = true)
        val permissionRulesRepository = mockk<PermissionRulesRepository>(relaxed = true)
        val workspaceRepository = mockk<WorkspaceRepository>(relaxed = true)
        val pluginArchive = mockk<PluginBackupArchiveService>(relaxed = true)
        val containerInstaller = mockk<ContainerInstaller>(relaxed = true)
        val customModelMetadataStore = mockk<CustomModelMetadataStore>(relaxed = true)

        every { workspaceRepository.workspaces } returns MutableStateFlow<List<Workspace>>(emptyList())
        every { workspaceRepository.activeWorkspace() } returns null
        coEvery { workspaceRepository.createWorkspace(any()) } returns null
        every { containerInstaller.hulicodeDir } returns hulicodeDir
        coEvery { pluginArchive.prepareExport(any()) } returns emptyList()
        coEvery { aiProviderDao.getAllProvidersOnce() } returns emptyList()
        coEvery { remoteConnectionDao.getAllConnectionsOnce() } returns emptyList()
        coEvery { remoteConnectionDao.getAllMountsOnce() } returns emptyList()
        coEvery { mcpConfigRepository.getGlobalServers() } returns emptyList()
        coEvery { mcpConfigRepository.setGlobalServers(any()) } returns true
        coEvery { permissionRulesRepository.getGlobalRulesOnce() } returns emptyList()
        coEvery { customModelMetadataStore.all() } returns emptyMap()

        val restoredSessions = mutableListOf<ChatSessionEntity>()
        val restoredMessages = mutableListOf<AgentMessageEntity>()
        val restoredTodos = mutableListOf<TodoItemEntity>()
        val credentialRepository = mockk<com.hulicode.feature.credentials.domain.repository.CredentialRepository>(relaxed = true)
        every { credentialRepository.getAll() } returns MutableStateFlow(emptyList<com.hulicode.feature.credentials.domain.model.GitCredential>())
        val restoredCredentials = mutableListOf<com.hulicode.feature.credentials.domain.model.GitCredential>()
        coEvery { credentialRepository.save(any()) } answers { restoredCredentials += firstArg<com.hulicode.feature.credentials.domain.model.GitCredential>() }
        val genericCredentialRepository = mockk<com.hulicode.feature.credentials.domain.repository.GenericCredentialRepository>(relaxed = true)
        every { genericCredentialRepository.getAll() } returns MutableStateFlow(emptyList<com.hulicode.feature.credentials.domain.model.GenericCredential>())
        val restoredGenericCredentials = mutableListOf<com.hulicode.feature.credentials.domain.model.GenericCredential>()
        coEvery { genericCredentialRepository.save(any()) } answers { restoredGenericCredentials += firstArg<com.hulicode.feature.credentials.domain.model.GenericCredential>() }

        val manager = BackupManagerImpl(
            context = context,
            aiProviderDao = aiProviderDao,
            remoteConnectionDao = remoteConnectionDao,
            chatSessionDao = chatSessionDao,
            agentMessageDao = agentMessageDao,
            todoItemDao = todoItemDao,
            mcpConfigRepository = mcpConfigRepository,
            mcpManager = mcpManager,
            permissionRulesRepository = permissionRulesRepository,
            themeSettingsRepository = mockk<ThemeSettingsRepository>(relaxed = true),
            fontSettingsRepository = mockk<com.hulicode.feature.settings.data.repository.FontSettingsRepository>(relaxed = true),
            keepaliveSettingsRepository = mockk<KeepaliveSettingsRepository>(relaxed = true),
            liveNotificationSettingsRepository = mockk<LiveNotificationSettingsRepository>(relaxed = true),
            approvalNotificationSettingsRepository = mockk<ApprovalNotificationSettingsRepository>(relaxed = true),
            screenOnSettingsRepository = mockk<ScreenOnSettingsRepository>(relaxed = true),
            screenCaptureSettingsRepository = mockk<com.hulicode.feature.settings.data.repository.ScreenCaptureSettingsRepository>(relaxed = true),
            agentSoundSettingsRepository = mockk<AgentSoundSettingsRepository>(relaxed = true),
            generalSettingsRepository = mockk<GeneralSettingsRepository>(relaxed = true),
            logSettingsRepository = mockk<LogSettingsRepository>(relaxed = true),
            visionModelSettingsRepository = mockk<VisionModelSettingsRepository>(relaxed = true),
            compactionModelSettingsRepository = mockk<CompactionModelSettingsRepository>(relaxed = true),
            syncSettingsRepository = mockk<SyncSettingsRepository>(relaxed = true),
            workspaceRepository = workspaceRepository,
            agentDatabase = mockk<AgentDatabase>(relaxed = true),
            executionBackendRegistry = mockk<ExecutionBackendRegistry>(relaxed = true),
            pluginArchive = pluginArchive,
            containerInstaller = containerInstaller,
            skillConfigRepository = mockk<SkillConfigRepository>(relaxed = true),
            customModelMetadataStore = customModelMetadataStore,
            pluginManager = mockk<PluginManager>(relaxed = true),
            languageSettingsRepository = mockk<LanguageSettingsRepository>(relaxed = true),
            toolSafetySettingsRepository = mockk<ToolSafetySettingsRepository>(relaxed = true),
            backgroundSettingsRepository = mockk<BackgroundSettingsRepository>(relaxed = true),
            pushNotificationSettingsRepository = mockk<PushNotificationSettingsRepository>(relaxed = true),
            updateCheckSettingsRepository = mockk<UpdateCheckSettingsRepository>(relaxed = true),
            proxySettingsRepository = mockk<ProxySettingsRepository>(relaxed = true),
            containerSettings = mockk<ContainerSettings>(relaxed = true),
            executionModeStore = mockk<ExecutionModeStore>(relaxed = true),
            defaultModelSettingsRepository = mockk<DefaultModelSettingsRepository>(relaxed = true),
            titleModelSettingsRepository = mockk<TitleModelSettingsRepository>(relaxed = true),
            imageGenModelSettingsRepository = mockk<ImageGenModelSettingsRepository>(relaxed = true),
            modelReasoningEffortRepository = mockk<ModelReasoningEffortRepository>(relaxed = true),
            subagentTierSettingsRepository = mockk<SubagentTierSettingsRepository>(relaxed = true),
            credentialRepository = credentialRepository,
            genericCredentialRepository = genericCredentialRepository
        )
        val harness = Harness(
            manager, chatSessionDao, agentMessageDao, todoItemDao,
            aiProviderDao, mcpConfigRepository, pluginArchive,
            restoredSessions, restoredMessages, restoredTodos, credentialRepository, restoredCredentials,
            genericCredentialRepository, restoredGenericCredentials, mutableListOf()
        )
        coEvery { chatSessionDao.getPageAfter(any(), any(), any()) } answers { harness.nextSessionPage() }
        coEvery { agentMessageDao.getPageAfter(any(), any(), any()) } answers { harness.nextMessagePage() }
        coEvery { todoItemDao.getPageAfter(any(), any(), any()) } answers { harness.nextTodoPage() }
        coEvery { chatSessionDao.upsertAll(any()) } answers {
            restoredSessions += firstArg<List<ChatSessionEntity>>()
        }
        coEvery { agentMessageDao.insertAll(any()) } answers {
            restoredMessages += firstArg<List<AgentMessageEntity>>()
        }
        coEvery { todoItemDao.upsertAll(any()) } answers {
            restoredTodos += firstArg<List<TodoItemEntity>>()
        }
        coEvery { aiProviderDao.insertAllProviders(any()) } answers {
            harness.restoredProviders += firstArg<List<com.hulicode.feature.settings.data.local.entity.AIProviderEntity>>()
        }
        return harness
    }

    private fun session(id: String = "s1") = ChatSessionEntity(
        id = id,
        title = "会话 $id",
        createdAt = 1,
        updatedAt = 2,
        workspacePath = "/workspace/demo"
    )

    private fun messages(count: Int, sessionId: String = "s1"): List<AgentMessageEntity> =
        (1..count).map { i ->
            AgentMessageEntity(
                id = "m$i",
                sessionId = sessionId,
                role = if (i % 2 == 0) "ASSISTANT" else "USER",
                content = "message-$i-" + "内容".repeat(8),
                timestamp = i.toLong()
            )
        }

    private suspend fun Harness.export(password: CharArray?, output: ByteArrayOutputStream) {
        manager.export(password, chatOnlyOptions, output, emptySet())
    }

    @Test
    fun encryptedExportThenImport_roundTripsChatData() = runBlocking {
        val harness = newHarness()
        val session = session()
        val messages = messages(3)
        val todos = listOf(TodoItemEntity("t1", "s1", "待办", "desc", createdAt = 10, updatedAt = 11))
        harness.setExportData(listOf(session), messages, todos)
        val out = ByteArrayOutputStream()

        harness.export("password1234".toCharArray(), out)

        val encrypted = out.toByteArray()
        assertEquals("HULICODEBK", String(encrypted.copyOfRange(0, 10), Charsets.US_ASCII))
        assertEquals(3, encrypted[10].toInt())
        val result = harness.manager.importSelected(
            ByteArrayInputStream(encrypted),
            "password1234".toCharArray(),
            setOf(RestoreCategory.CHAT_HISTORY),
            ConflictPolicy.OVERWRITE
        )
        assertTrue(result.exceptionOrNull()?.message, result.isSuccess)
        assertEquals(listOf("s1"), harness.restoredSessions.map { it.id })
        assertEquals(messages.map { it.id }, harness.restoredMessages.map { it.id })
        assertEquals(messages.map { it.content }, harness.restoredMessages.map { it.content })
        assertEquals(listOf("t1"), harness.restoredTodos.map { it.id })
    }

    @Test
    fun passwordVariants_chineseSymbolLong_roundTrip() = runBlocking {
        val passwords = listOf(
            "中文口令测试密码",
            "p@\$\$w0rd!#%^&*()_+-=[]{}|;:'\",.<>/?`~",
            "长口令".repeat(80)
        )
        for (password in passwords) {
            val harness = newHarness()
            val messages = messages(2)
            harness.setExportData(listOf(session()), messages, emptyList())
            val out = ByteArrayOutputStream()

            harness.export(password.toCharArray(), out)
            val result = harness.manager.importSelected(
                ByteArrayInputStream(out.toByteArray()),
                password.toCharArray(),
                setOf(RestoreCategory.CHAT_HISTORY),
                ConflictPolicy.OVERWRITE
            )

            assertTrue("password=$password failed: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(messages.map { it.id }, harness.restoredMessages.map { it.id })
        }
    }

    @Test
    fun passwordNormalization_nfcExportNfdImport_succeeds() = runBlocking {
        val harness = newHarness()
        harness.setExportData(listOf(session()), messages(1), emptyList())
        val out = ByteArrayOutputStream()

        harness.export("caf\u00e9口令密码".toCharArray(), out)
        val result = harness.manager.importSelected(
            ByteArrayInputStream(out.toByteArray()),
            "cafe\u0301口令密码".toCharArray(),
            setOf(RestoreCategory.CHAT_HISTORY),
            ConflictPolicy.OVERWRITE
        )

        assertTrue(result.exceptionOrNull()?.message, result.isSuccess)
        assertEquals(1, harness.restoredMessages.size)
    }

    @Test
    fun wrongPassword_reportsWrongPasswordNotCorrupted_andWritesNoConfig() = runBlocking {
        val harness = newHarness()
        harness.setExportData(listOf(session()), messages(2), emptyList())
        val out = ByteArrayOutputStream()
        harness.export("right-password".toCharArray(), out)

        val result = harness.manager.importSelected(
            ByteArrayInputStream(out.toByteArray()),
            "wrong-password".toCharArray(),
            setOf(RestoreCategory.CHAT_HISTORY),
            ConflictPolicy.OVERWRITE
        )

        val error = result.exceptionOrNull()
        assertTrue(error is BackupImportException)
        assertEquals("WRONG_PASSWORD", error?.message)
        assertTrue(error?.cause is BackupWrongPasswordException)
        assertFalse(error?.cause is BackupCorruptedException)
        assertTrue(harness.restoredMessages.isEmpty())
        coVerify(exactly = 0) { harness.agentMessageDao.insertAll(any()) }
        coVerify(exactly = 0) { harness.mcpConfigRepository.setGlobalServers(any()) }
        coVerify(exactly = 0) { harness.aiProviderDao.getAllProvidersOnce() }
    }

    @Test
    fun corruptedCiphertextOneByte_reportsCorruptedFile() = runBlocking {
        val harness = newHarness()
        harness.setExportData(listOf(session()), messages(2), emptyList())
        val out = ByteArrayOutputStream()
        harness.export("password-123".toCharArray(), out)
        val tampered = out.toByteArray()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0x01).toByte()

        val result = harness.manager.importSelected(
            ByteArrayInputStream(tampered),
            "password-123".toCharArray(),
            setOf(RestoreCategory.CHAT_HISTORY),
            ConflictPolicy.OVERWRITE
        )

        val error = result.exceptionOrNull()
        assertTrue(error is BackupImportException)
        assertEquals("CORRUPTED", error?.message)
        assertTrue(error?.cause is BackupCorruptedException)
        assertTrue(harness.restoredMessages.isEmpty())
    }

    @Test
    fun v2AndLegacyEncryptedBackups_stillImport() = runBlocking {
        for (format in listOf("v2", "legacy")) {
            val harness = newHarness()
            val messages = messages(2)
            harness.setExportData(listOf(session()), messages, emptyList())
            val plainOut = ByteArrayOutputStream()
            harness.export(null, plainOut)
            val plain = plainOut.toByteArray()
            val pw = "old-format-pw".toCharArray()
            val encrypted = if (format == "v2") encryptV2(plain, pw) else encryptLegacy(plain, pw)

            val result = harness.manager.importSelected(
                ByteArrayInputStream(encrypted),
                pw,
                setOf(RestoreCategory.CHAT_HISTORY),
                ConflictPolicy.OVERWRITE
            )

            assertTrue("$format failed: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(messages.map { it.id }, harness.restoredMessages.map { it.id })
        }
    }

    @Test
    fun v2WrongPassword_reportsLegacyAmbiguousMessage() = runBlocking {
        val harness = newHarness()
        harness.setExportData(listOf(session()), messages(1), emptyList())
        val plainOut = ByteArrayOutputStream()
        harness.export(null, plainOut)
        val encrypted = encryptV2(plainOut.toByteArray(), "right-pw".toCharArray())

        val result = harness.manager.importSelected(
            ByteArrayInputStream(encrypted),
            "wrong-pw".toCharArray(),
            setOf(RestoreCategory.CHAT_HISTORY),
            ConflictPolicy.OVERWRITE
        )

        val error = result.exceptionOrNull()
        assertTrue(error is BackupImportException)
        assertEquals("LEGACY_AMBIGUOUS", error?.message)
        assertTrue(error?.cause is BackupWrongPasswordException)
    }

    @Test
    fun largeBackupManyMessages_roundTripsWithoutLoss() = runBlocking {
        val harness = newHarness()
        val messages = messages(2_000)
        harness.setExportData(listOf(session()), messages, emptyList())
        val out = ByteArrayOutputStream()

        harness.export("big-password1".toCharArray(), out)
        val result = harness.manager.importSelected(
            ByteArrayInputStream(out.toByteArray()),
            "big-password1".toCharArray(),
            setOf(RestoreCategory.CHAT_HISTORY),
            ConflictPolicy.OVERWRITE
        )

        assertTrue(result.exceptionOrNull()?.message, result.isSuccess)
        assertEquals(2_000, harness.restoredMessages.size)
        assertEquals(messages.map { it.id }, harness.restoredMessages.map { it.id })
        assertEquals(messages.map { it.content }, harness.restoredMessages.map { it.content })
        assertEquals(messages.map { it.timestamp }, harness.restoredMessages.map { it.timestamp })
    }

    @Test
    fun exportSelfCheckFailure_throwsClearErrorAndWritesNoOutput() = runBlocking {
        val harness = newHarness()
        harness.setExportData(listOf(session()), messages(1), emptyList())
        mockkObject(BackupCrypto)
        every { BackupCrypto.encryptStream(any(), any(), any(), any(), any(), any()) } answers {
            secondArg<OutputStream>().write(byteArrayOf(1, 2, 3))
        }
        every { BackupCrypto.verifyEncryptedBackup(any(), any(), any(), any()) } throws
            BackupCorruptedException()
        val out = ByteArrayOutputStream()

        val result = runCatching {
            harness.export("password-123".toCharArray(), out)
        }

        val error = result.exceptionOrNull()
        assertTrue(error is BackupExportSelfCheckException)
        assertEquals("SELF_CHECK_FAILED", error?.message)
        assertEquals(0, out.size())
    }

    @Test
    fun exportWithSecretsAndNoPassword_failsWithoutWritingOutput() = runBlocking {
        val harness = newHarness()
        val out = ByteArrayOutputStream()

        val result = runCatching {
            harness.manager.export(
                null,
                chatOnlyOptions.copy(includeSecrets = true),
                out,
                emptySet()
            )
        }

        val error = result.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals("SECRETS_NEED_PASSWORD", error?.message)
        assertEquals(0, out.size())
    }

    private fun encryptV2(plain: ByteArray, pw: CharArray): ByteArray {
        val magic = "HULICODEBK".toByteArray(Charsets.US_ASCII)
        val salt = ByteArray(BackupCrypto.SALT_LEN) { (it + 1).toByte() }
        val nonceBase = ByteArray(8) { (it + 11).toByte() }
        val out = ByteArrayOutputStream()
        out.write(magic)
        out.write(2)
        out.write(salt)
        out.write(nonceBase)
        val key = BackupCrypto.deriveKey(pw, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val chunkSize = 256 * 1024
        var offset = 0
        var index = 0L
        while (true) {
            val end = minOf(offset + chunkSize, plain.size)
            val part = plain.copyOfRange(offset, end)
            val isLast = end >= plain.size
            val base = ByteArray(12)
            System.arraycopy(nonceBase, 0, base, 0, 8)
            base[8] = (index ushr 24).toByte()
            base[9] = (index ushr 16).toByte()
            base[10] = (index ushr 8).toByte()
            base[11] = index.toByte()
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, base))
            cipher.updateAAD(byteArrayOf(if (isLast) 1 else 0))
            val chunk = cipher.doFinal(part)
            out.write(if (isLast) 1 else 0)
            out.write(chunk.size ushr 24)
            out.write(chunk.size ushr 16)
            out.write(chunk.size ushr 8)
            out.write(chunk.size)
            out.write(chunk)
            if (isLast) break
            offset = end
            index++
        }
        return out.toByteArray()
    }

    private fun encryptLegacy(plain: ByteArray, pw: CharArray): ByteArray {
        val salt = ByteArray(BackupCrypto.SALT_LEN) { (it + 5).toByte() }
        val iv = ByteArray(BackupCrypto.IV_LEN) { (it + 9).toByte() }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            BackupCrypto.deriveKey(pw, salt),
            GCMParameterSpec(128, iv)
        )
        return salt + iv + cipher.doFinal(plain)
    }

    @Test
    fun credentialsExport_includesGitAndGenericCredentialsAndRestoresThem() = runBlocking {
        val harness = newHarness()
        harness.setExportData(listOf(session()), messages(1), emptyList())
        val cred = com.hulicode.feature.credentials.domain.model.GitCredential(
            id = "gitee|gitee.com|alice",
            host = "gitee.com",
            username = "alice",
            token = "tok-123",
            platformId = "gitee"
        )
        every { harness.credentialRepository.getAll() } returns MutableStateFlow(listOf(cred))
        val generic = com.hulicode.feature.credentials.domain.model.GenericCredential(
            id = "gen-1",
            name = "cloudflare-api-token",
            server = "api.cloudflare.com",
            username = "alice",
            secret = "cf-secret-456",
            note = "worker deploy",
            type = com.hulicode.feature.credentials.domain.model.GenericCredentialType.TOKEN,
            createdAt = 42
        )
        every { harness.genericCredentialRepository.getAll() } returns MutableStateFlow(listOf(generic))
        val out = ByteArrayOutputStream()

        harness.manager.export("password-123".toCharArray(), chatOnlyOptions.copy(includeCredentials = true), out, emptySet())
        val preview = harness.manager.previewImport(ByteArrayInputStream(out.toByteArray()), "password-123".toCharArray())
        assertTrue(preview.exceptionOrNull()?.message, preview.isSuccess)
        assertEquals(2, preview.getOrThrow().credentialCount)
        assertEquals(1, preview.getOrThrow().gitCredentialCount)
        assertEquals(1, preview.getOrThrow().genericCredentialCount)
        assertTrue(RestoreCategory.CREDENTIALS in preview.getOrThrow().availableCategories)

        val result = harness.manager.importSelected(
            ByteArrayInputStream(out.toByteArray()),
            "password-123".toCharArray(),
            setOf(RestoreCategory.CHAT_HISTORY, RestoreCategory.CREDENTIALS),
            ConflictPolicy.OVERWRITE
        )

        assertTrue(result.exceptionOrNull()?.message, result.isSuccess)
        assertEquals(2, result.getOrThrow().credentials)
        assertEquals("tok-123", harness.restoredCredentials.single().token)
        assertEquals("gitee", harness.restoredCredentials.single().platformId)
        assertEquals("cf-secret-456", harness.restoredGenericCredentials.single().secret)
        assertEquals("cloudflare-api-token", harness.restoredGenericCredentials.single().name)
    }

    @Test
    fun encryptedCredentials_preDecryptedPreviewAndRestore_notRejectedAsPlaintext() = runBlocking {
        // P1-1 回归：UI 先 prepareImport 解密到临时文件，再以 null 口令预览/还原；
        // 溯源标记为真时不得把已解密文件当明文带凭证拒绝，为假时仍须拒绝。
        val harness = newHarness()
        harness.setExportData(listOf(session()), messages(1), emptyList())
        val cred = com.hulicode.feature.credentials.domain.model.GitCredential(
            id = "gitee|gitee.com|alice", host = "gitee.com", username = "alice",
            token = "tok-123", platformId = "gitee"
        )
        every { harness.credentialRepository.getAll() } returns MutableStateFlow(listOf(cred))
        val out = ByteArrayOutputStream()
        harness.manager.export(
            "password-123".toCharArray(),
            chatOnlyOptions.copy(includeCredentials = true),
            out,
            emptySet()
        )

        val prepared = harness.manager.prepareImport(
            ByteArrayInputStream(out.toByteArray()),
            "password-123".toCharArray()
        )
        try {
            assertTrue(prepared.wasEncrypted)
            val plaintextPreview = harness.manager.previewImport(
                FileInputStream(prepared.file), null, alreadyDecrypted = false
            )
            assertTrue(plaintextPreview.isFailure)

            val preview = harness.manager.previewImport(
                FileInputStream(prepared.file), null,
                alreadyDecrypted = prepared.wasEncrypted
            )
            assertTrue(preview.exceptionOrNull()?.message, preview.isSuccess)
            assertEquals(1, preview.getOrThrow().credentialCount)

            val result = harness.manager.importSelected(
                FileInputStream(prepared.file),
                null,
                setOf(RestoreCategory.CREDENTIALS),
                ConflictPolicy.OVERWRITE,
                alreadyDecrypted = prepared.wasEncrypted
            )
            assertTrue(result.exceptionOrNull()?.message, result.isSuccess)
            assertEquals("tok-123", harness.restoredCredentials.single().token)
        } finally {
            prepared.file.delete()
        }
    }

    @Test
    fun credentialsExportWithoutPassword_failsWithoutWritingOutput() = runBlocking {
        val harness = newHarness()
        val out = ByteArrayOutputStream()
        val result = runCatching {
            harness.manager.export(null, chatOnlyOptions.copy(includeCredentials = true), out, emptySet())
        }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        assertEquals("CREDENTIALS_NEED_PASSWORD", result.exceptionOrNull()?.message)
        assertEquals(0, out.size())
    }

    @Test
    fun credentialsRestore_mergeSkipsExistingIds() = runBlocking {
        val harness = newHarness()
        harness.setExportData(listOf(session()), messages(1), emptyList())
        val cred = com.hulicode.feature.credentials.domain.model.GitCredential(
            id = "gitee|gitee.com|alice", host = "gitee.com", username = "alice",
            token = "tok-new", platformId = "gitee"
        )
        val generic = com.hulicode.feature.credentials.domain.model.GenericCredential(
            id = "gen-1", name = "srv", secret = "new-secret"
        )
        every { harness.credentialRepository.getAll() } returns MutableStateFlow(listOf(cred))
        every { harness.genericCredentialRepository.getAll() } returns MutableStateFlow(listOf(generic))
        val out = ByteArrayOutputStream()
        harness.manager.export("password-123".toCharArray(), chatOnlyOptions.copy(includeCredentials = true), out, emptySet())
        // 本地已有同 id：合并保留时跳过，不覆盖。
        coEvery { harness.credentialRepository.findById(cred.id) } returns cred.copy(token = "tok-old")
        coEvery { harness.genericCredentialRepository.findById(generic.id) } returns generic.copy(secret = "old-secret")
        val result = harness.manager.importSelected(
            ByteArrayInputStream(out.toByteArray()), "password-123".toCharArray(),
            setOf(RestoreCategory.CREDENTIALS), ConflictPolicy.MERGE
        )
        assertTrue(result.exceptionOrNull()?.message, result.isSuccess)
        assertEquals(0, result.getOrThrow().credentials)
        assertTrue(harness.restoredCredentials.isEmpty())
        assertTrue(harness.restoredGenericCredentials.isEmpty())
    }

    @Test
    fun exportWithoutCredentials_doesNotIncludeGitOrGenericCredentials() = runBlocking {
        val harness = newHarness()
        harness.setExportData(listOf(session()), messages(1), emptyList())
        val cred = com.hulicode.feature.credentials.domain.model.GitCredential(
            id = "gitee|gitee.com|alice",
            host = "gitee.com",
            username = "alice",
            token = "tok-123",
            platformId = "gitee"
        )
        every { harness.credentialRepository.getAll() } returns MutableStateFlow(listOf(cred))
        every { harness.genericCredentialRepository.getAll() } returns MutableStateFlow(
            listOf(com.hulicode.feature.credentials.domain.model.GenericCredential(id = "gen-1", name = "srv", secret = "s3cret"))
        )
        val out = ByteArrayOutputStream()

        harness.export(null, out)
        val result = harness.manager.importSelected(
            ByteArrayInputStream(out.toByteArray()),
            null,
            setOf(RestoreCategory.CHAT_HISTORY),
            ConflictPolicy.OVERWRITE
        )

        assertTrue(result.exceptionOrNull()?.message, result.isSuccess)
        assertTrue(harness.restoredCredentials.isEmpty())
        assertTrue(harness.restoredGenericCredentials.isEmpty())
    }

    private fun providerEntity() = com.hulicode.feature.settings.data.local.entity.AIProviderEntity(
        id = "p1", name = "P1", type = "openai", apiKey = "sk-test-123",
        baseUrl = "https://example.com", defaultModel = "m", models = "m", selectedModel = "m"
    )

    private fun stubCipher() {
        mockkObject(com.hulicode.core.security.KeystoreCipher)
        every { com.hulicode.core.security.KeystoreCipher.decryptStringStrict(any()) } answers { firstArg() }
        every { com.hulicode.core.security.KeystoreCipher.encryptStringStrict(any()) } answers { firstArg() }
    }

    @Test
    fun plaintextExportWithoutSecrets_previewSaysNoSecretsAndKeyRestoresEmpty() = runBlocking {
        stubCipher()
        val harness = newHarness()
        harness.setExportData(listOf(session()), messages(1), emptyList())
        coEvery { harness.aiProviderDao.getAllProvidersOnce() } returns listOf(providerEntity())
        val out = ByteArrayOutputStream()
        harness.manager.export(
            null,
            chatOnlyOptions.copy(providers = true, includeSecrets = false),
            out,
            emptySet()
        )
        val preview = harness.manager.previewImport(ByteArrayInputStream(out.toByteArray()), null)
        assertTrue(preview.exceptionOrNull()?.message, preview.isSuccess)
        assertFalse(preview.getOrThrow().includesSecrets)
        assertEquals(1, preview.getOrThrow().providerCount)

        for (policy in listOf(ConflictPolicy.MERGE, ConflictPolicy.OVERWRITE)) {
            harness.restoredProviders.clear()
            val result = harness.manager.importSelected(
                ByteArrayInputStream(out.toByteArray()), null,
                setOf(RestoreCategory.PROVIDERS), policy
            )
            assertTrue(result.exceptionOrNull()?.message, result.isSuccess)
            assertEquals("", harness.restoredProviders.single().apiKey)
        }
    }

    @Test
    fun encryptedExportWithSecrets_previewSaysSecretsAndKeyRoundTrips() = runBlocking {
        stubCipher()
        val harness = newHarness()
        harness.setExportData(listOf(session()), messages(1), emptyList())
        coEvery { harness.aiProviderDao.getAllProvidersOnce() } returns listOf(providerEntity())
        val out = ByteArrayOutputStream()
        harness.manager.export(
            "password-123".toCharArray(),
            chatOnlyOptions.copy(providers = true, includeSecrets = true),
            out,
            emptySet()
        )
        val preview = harness.manager.previewImport(
            ByteArrayInputStream(out.toByteArray()), "password-123".toCharArray()
        )
        assertTrue(preview.exceptionOrNull()?.message, preview.isSuccess)
        assertTrue(preview.getOrThrow().includesSecrets)

        for (policy in listOf(ConflictPolicy.MERGE, ConflictPolicy.OVERWRITE)) {
            harness.restoredProviders.clear()
            val result = harness.manager.importSelected(
                ByteArrayInputStream(out.toByteArray()), "password-123".toCharArray(),
                setOf(RestoreCategory.PROVIDERS), policy
            )
            assertTrue(result.exceptionOrNull()?.message, result.isSuccess)
            assertEquals("sk-test-123", harness.restoredProviders.single().apiKey)
        }
    }

    @Test
    fun restoreStageFailure_reportsCategoryNotInvalidBackup() = runBlocking {
        stubCipher()
        val harness = newHarness()
        harness.setExportData(listOf(session()), messages(1), emptyList())
        coEvery { harness.aiProviderDao.getAllProvidersOnce() } returns listOf(providerEntity())
        val out = ByteArrayOutputStream()
        harness.manager.export(
            null,
            chatOnlyOptions.copy(providers = true, includeSecrets = false),
            out,
            emptySet()
        )
        // 还原写入阶段 IO 失败（预览已通过）：应报具体类别，而不是「不是有效备份」。
        coEvery { harness.aiProviderDao.insertAllProviders(any()) } throws
            java.io.IOException("disk full")
        val result = harness.manager.importSelected(
            ByteArrayInputStream(out.toByteArray()), null,
            setOf(RestoreCategory.PROVIDERS), ConflictPolicy.OVERWRITE
        )
        val error = result.exceptionOrNull()
        assertTrue(error is BackupImportException)
        assertTrue(error?.message.orEmpty().startsWith("STAGE_FAILED:"))
        assertTrue(error?.message.orEmpty().contains("disk full"))
        assertFalse(error?.message.orEmpty().contains("NOT_BACKUP"))
    }
}
