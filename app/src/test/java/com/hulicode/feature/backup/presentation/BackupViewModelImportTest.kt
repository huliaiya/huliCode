package com.hulicode.feature.backup.presentation

import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import com.hulicode.R
import com.hulicode.feature.backup.data.AutoBackupSettingsRepository
import com.hulicode.feature.backup.data.BackupTargetRepository
import com.hulicode.feature.backup.domain.AutoBackupSettings
import com.hulicode.feature.backup.domain.BackupManager
import com.hulicode.feature.backup.domain.BackupWrongPasswordException
import com.hulicode.feature.backup.domain.ImportPreview
import com.hulicode.feature.backup.domain.PreparedBackupImport
import com.hulicode.feature.backup.domain.RestoreCategory
import com.hulicode.feature.backup.domain.RestoreStats
import com.hulicode.feature.backup.domain.SessionImportPreview
import com.hulicode.feature.backup.domain.SessionImportResult
import com.hulicode.feature.backup.domain.SessionImportTarget
import com.hulicode.feature.backup.domain.remote.BackupTarget
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class BackupViewModelImportTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var resolver: ContentResolver
    private lateinit var backupManager: BackupManager
    private lateinit var viewModel: BackupViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getBoolean(any(), any()) } answers { secondArg<Boolean>() }
        every { prefs.getStringSet(any(), any()) } returns mutableSetOf<String>()

        resolver = mockk(relaxed = true)
        context = mockk(relaxed = true)
        every { context.getString(any<Int>()) } answers { "res:${firstArg<Int>()}" }
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { context.contentResolver } returns resolver

        backupManager = mockk<BackupManager>(relaxed = true)
        val targetRepository = mockk<BackupTargetRepository>(relaxed = true)
        every { targetRepository.targets } returns MutableStateFlow<List<BackupTarget>>(emptyList())
        val autoBackupRepository = mockk<AutoBackupSettingsRepository>(relaxed = true)
        every { autoBackupRepository.settings } returns MutableStateFlow(AutoBackupSettings())

        viewModel = BackupViewModel(context, backupManager, targetRepository, autoBackupRepository)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun uri(path: String = "backup.tar.gz"): Uri = mockk<Uri>(relaxed = true).also {
        every { it.scheme } returns "content"
        every { it.authority } returns "test"
        every { it.lastPathSegment } returns path
    }

    private fun tempFile(name: String, content: String): File =
        File(temp.newFolder(), name).apply { writeText(content) }

    private suspend fun awaitDeleted(file: File) {
        withTimeout(5_000) {
            while (file.exists()) delay(10)
        }
    }

    @Test
    fun previewWithoutWorkspace_keepsDecryptedTempAndRestoresFromIt() = runBlocking {
        val decrypted = tempFile("prepared.tmp", "decrypted-backup-content")
        val original = "encrypted-original-backup-content"
        every { resolver.openInputStream(any()) } answers {
            ByteArrayInputStream(original.toByteArray())
        }
        coEvery { backupManager.prepareImport(any(), any(), any()) } returns PreparedBackupImport(decrypted, wasEncrypted = true)
        coEvery { backupManager.previewImport(any(), null, any(), true) } returns Result.success(
            ImportPreview(
                workspaces = emptyList(),
                availableCategories = setOf(RestoreCategory.CHAT_HISTORY),
                sessionCount = 1
            )
        )
        var restoredContent: String? = null
        coEvery {
            backupManager.importSelected(any(), null, any(), any(), null, any(), true)
        } answers {
            val stream = firstArg<InputStream>()
            restoredContent = stream.readBytes().toString(Charsets.UTF_8)
            Result.success(RestoreStats(chatSessions = 1))
        }

        viewModel.import(uri(), "pw")
        val previewState = withTimeout(5_000) {
            viewModel.state.first { it is BackupState.RestorePreview }
        }
        assertTrue(previewState is BackupState.RestorePreview)
        assertTrue("decrypted temp must survive preview for RestorePreview state", decrypted.exists())

        viewModel.confirmRestore()
        withTimeout(5_000) { viewModel.state.first { it is BackupState.ImportSuccess } }

        assertEquals("decrypted-backup-content", restoredContent)
        awaitDeleted(decrypted)
        assertFalse("prepared temp should be deleted after restore", decrypted.exists())
    }

    @Test
    fun wrongPassword_exposesRetryKindAndAllowsReenteringPassword() = runBlocking {
        val decrypted = tempFile("prepared-retry.tmp", "decrypted")
        every { resolver.openInputStream(any()) } answers {
            ByteArrayInputStream(byteArrayOf(1, 2, 3))
        }
        var attempts = 0
        coEvery { backupManager.prepareImport(any(), any(), any()) } answers {
            if (attempts++ == 0) throw BackupWrongPasswordException()
            PreparedBackupImport(decrypted, wasEncrypted = true)
        }
        coEvery { backupManager.previewImport(any(), null, any(), true) } returns Result.success(
            ImportPreview(
                workspaces = emptyList(),
                availableCategories = setOf(RestoreCategory.CHAT_HISTORY)
            )
        )

        viewModel.import(uri(), "wrong")
        val error = withTimeout(5_000) {
            viewModel.state.first { it is BackupState.Error } as BackupState.Error
        }
        assertEquals("res:${R.string.backup_import_wrong_password_retry}", error.message)
        assertEquals(PasswordRetryKind.IMPORT, error.retryKind)

        viewModel.retryImport("right")
        withTimeout(5_000) { viewModel.state.first { it is BackupState.RestorePreview } }
        assertEquals(2, attempts)
    }

    @Test
    fun sessionImportPreview_keepsTempUntilConfirm() = runBlocking {
        val decrypted = tempFile("session.tmp", "session-payload")
        every { resolver.openInputStream(any()) } answers {
            ByteArrayInputStream(byteArrayOf(9))
        }
        coEvery { backupManager.prepareImport(any(), any(), any()) } returns PreparedBackupImport(decrypted, wasEncrypted = true)
        coEvery { backupManager.previewSessionImport(any(), null, any(), true) } returns Result.success(
            SessionImportPreview(
                sessionCount = 1,
                messageCount = 1,
                todoCount = 0,
                target = SessionImportTarget("builtin:local-proot", "instance", "ws", "/ws")
            )
        )
        var importedContent: String? = null
        coEvery { backupManager.importSessions(any(), null, any(), true) } answers {
            importedContent = firstArg<InputStream>().readBytes().toString(Charsets.UTF_8)
            Result.success(SessionImportResult(sessions = 1, messages = 1))
        }

        viewModel.importSessions(uri("sessions.tar.gz"), "pw")
        withTimeout(5_000) { viewModel.state.first { it is BackupState.SessionImportReady } }
        assertTrue("decrypted temp must survive session preview", decrypted.exists())

        viewModel.confirmSessionImport()
        withTimeout(5_000) { viewModel.state.first { it is BackupState.SessionImportSuccess } }

        assertEquals("session-payload", importedContent)
        awaitDeleted(decrypted)
        assertFalse("prepared temp should be deleted after session import", decrypted.exists())
    }

    @Test
    fun sessionImportWrongPassword_allowsPasswordRetry() = runBlocking {
        val decrypted = tempFile("session-retry.tmp", "session-payload")
        every { resolver.openInputStream(any()) } answers {
            ByteArrayInputStream(byteArrayOf(9))
        }
        var attempts = 0
        coEvery { backupManager.prepareImport(any(), any(), any()) } answers {
            if (attempts++ == 0) throw BackupWrongPasswordException()
            PreparedBackupImport(decrypted, wasEncrypted = true)
        }
        coEvery { backupManager.previewSessionImport(any(), null, any(), true) } returns Result.success(
            SessionImportPreview(
                sessionCount = 1,
                messageCount = 0,
                todoCount = 0,
                target = SessionImportTarget("builtin:local-proot", "instance", "ws", "/ws")
            )
        )

        viewModel.importSessions(uri("sessions.tar.gz"), "wrong")
        val error = withTimeout(5_000) {
            viewModel.state.first { it is BackupState.Error } as BackupState.Error
        }
        assertEquals(PasswordRetryKind.SESSION_IMPORT, error.retryKind)

        viewModel.retrySessionImport("right")
        withTimeout(5_000) { viewModel.state.first { it is BackupState.SessionImportReady } }
        assertEquals(2, attempts)
    }
}
