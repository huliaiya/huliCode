package com.hulicode.feature.backup.presentation

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hulicode.feature.backup.data.AutoBackupScheduler
import com.hulicode.feature.backup.data.BackupTargetRepository
import com.hulicode.feature.backup.data.AutoBackupSettingsRepository
import com.hulicode.feature.backup.domain.AutoBackupFrequency
import com.hulicode.feature.backup.domain.AutoBackupSettings
import com.hulicode.feature.backup.domain.BackupCorruptedException
import com.hulicode.feature.backup.domain.BackupDecryptionException
import com.hulicode.feature.backup.domain.BackupExportSelfCheckException
import com.hulicode.feature.backup.domain.BackupImportException
import com.hulicode.feature.backup.domain.BackupManager
import com.hulicode.feature.backup.domain.BackupNotBackupException
import com.hulicode.feature.backup.domain.BackupUnsupportedVersionException
import com.hulicode.feature.backup.domain.BackupWrongPasswordException
import com.hulicode.feature.backup.domain.BackupOptions
import com.hulicode.feature.backup.domain.BackupSecurity
import com.hulicode.feature.backup.domain.BackupTempFiles
import com.hulicode.feature.backup.domain.ConflictPolicy
import com.hulicode.feature.backup.domain.ImportPreview
import com.hulicode.feature.backup.domain.RestoreCategory
import com.hulicode.feature.backup.domain.RestoreStats
import com.hulicode.feature.backup.domain.SessionImportPreview
import com.hulicode.feature.backup.domain.SessionImportResult
import com.hulicode.feature.backup.domain.WorkspaceBackupMeta
import com.hulicode.feature.backup.domain.remote.BackupTarget
import com.hulicode.feature.backup.domain.remote.RemoteBackup
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.runCatchingNonFatal
import dagger.hilt.android.lifecycle.HiltViewModel
import com.hulicode.R
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

sealed class BackupState {
    data object Idle : BackupState()
    data object Working : BackupState()
    data object ExportDone : BackupState()
    /** 仅会话包导出完成。 */
    data object SessionsExportDone : BackupState()
    data class ImportSuccess(val stats: RestoreStats) : BackupState()
    /** 仅会话包导入完成。 */
    data class SessionImportSuccess(val result: SessionImportResult) : BackupState()
    /** 会话包预览完成，等待用户确认导入目标。 */
    data class SessionImportReady(val preview: SessionImportPreview) : BackupState()
    /** 导入预览完成，等待选择要恢复的工作区；选完进入类别预览（不直接全量还原）。 */
    data class WorkspaceSelection(
        val workspaces: List<WorkspaceBackupMeta>,
        val preview: ImportPreview? = null
    ) : BackupState()
    /**
     * 还原预览完成，等待勾选类别与冲突策略。
     * [selectedCategories] 默认只勾选非高危类别；高危类别（MCP/权限/凭证/插件等）
     * 需用户手动勾选并在还原前二次确认。[conflictPolicy] 由用户选择覆盖或合并。
     */
    data class RestorePreview(
        val preview: ImportPreview,
        val selectedCategories: Set<RestoreCategory>,
        var conflictPolicy: ConflictPolicy
    ) : BackupState()
    data class Error(
        val message: String,
        /** 错误由口令不正确引起时给出重试入口；其余错误为 null。 */
        val retryKind: PasswordRetryKind? = null
    ) : BackupState()
}

/** 口令错误后的重试目标。 */
enum class PasswordRetryKind { IMPORT, SESSION_IMPORT }

/** 网络备份的独立状态；导入/还原结果仍走 [BackupState]。 */
sealed class NetworkBackupState {
    data object Idle : NetworkBackupState()
    data object Working : NetworkBackupState()
    data class UploadDone(val targetName: String) : NetworkBackupState()
    data class RemoteList(
        val targetId: String,
        val targetName: String,
        val items: List<RemoteBackup>,
        /**
         * 拉取列表时的目标快照：后续下载/删除必须操作同一目标，
         * 不能按 id 重新查当前配置（列表后编辑目标会把操作打到新地址）。
         */
        val target: BackupTarget? = null
    ) : NetworkBackupState()
    data class Error(val message: String) : NetworkBackupState()
}

/** 导入来源：SAF 选中的文件，或下载到本地的临时文件。 */
private sealed interface ImportSource {
    data class Saf(val uri: Uri) : ImportSource
    data class Local(val file: File) : ImportSource
}

@HiltViewModel
class BackupViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val backupManager: BackupManager,
    private val targetRepository: BackupTargetRepository,
    private val autoBackupSettingsRepository: AutoBackupSettingsRepository
) : ViewModel() {

    private val _state = MutableStateFlow<BackupState>(BackupState.Idle)
    val state: StateFlow<BackupState> = _state.asStateFlow()

    private val _networkState = MutableStateFlow<NetworkBackupState>(NetworkBackupState.Idle)
    val networkState: StateFlow<NetworkBackupState> = _networkState.asStateFlow()

    private val _backupProgress = MutableStateFlow<Int?>(null)
    val backupProgress: StateFlow<Int?> = _backupProgress.asStateFlow()

    private fun startWorking(progress: Int = 0) {
        _state.value = BackupState.Working
        _backupProgress.value = progress.coerceIn(0, 100)
    }

    private fun updateProgress(progress: Int) {
        _backupProgress.value = progress.coerceIn(0, 100)
    }

    /** 待导出参数存 ViewModel：SAF 文件选择器期间 Activity 重建也不会丢失口令/选项（避免静默导出明文备份）。 */
    var pendingExportPassword: String = ""
    var pendingExportOptions: BackupOptions = BackupOptions()
    var pendingExportPluginIds: Set<String> = emptySet()

    /** 仅会话包导出：SAF 选择期间暂存的口令。 */
    var pendingSessionsExportPassword: String = ""

    val targets: StateFlow<List<BackupTarget>> = targetRepository.targets
        .catch { e ->
            // 目标密钥解密失败等异常不得让收集协程崩溃，也不得静默
            // 展示空列表误导用户重建覆盖；明确报错，磁盘数据不动。
            FileLogger.e(TAG, "读取网络备份目标失败", e)
            _networkState.value = NetworkBackupState.Error(
                e.message ?: context.getString(R.string.backup_net_list_failed)
            )
            emit(emptyList())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    @Volatile
    private var preparedImport: File? = null

    /** [preparedImport] 是否由加密备份解密而来；预览/还原传 null 口令时靠它区分真明文。 */
    @Volatile
    private var preparedWasEncrypted: Boolean = false

    /** 当前导入来源；Local 临时文件在导入结束/取消时删除。 */
    @Volatile
    private var pendingSource: ImportSource? = null

    /** 口令错误后可重试的导入来源：保留到重试成功、取消或新导入。 */
    @Volatile
    private var retryImportSource: ImportSource? = null

    /** 会话包口令错误后可重试的 SAF URI。 */
    @Volatile
    private var retrySessionImportUri: Uri? = null

    @Volatile
    private var pendingRestoreProgressBase: Int = 0

    /** 工作区勾选结果（类别预览确认时一并传给还原）。 */
    @Volatile
    private var pendingSelectedWorkspaces: Set<String>? = null

    init {
        // 启动清理进程被杀残留的解密备份临时文件（明文 tar 不应长期
        // 留在缓存）：经全局互斥，正在执行备份操作时跳过，覆写后删。
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { backupManager.cleanupStaleTemps() }
        }
    }

    private val prefs = context.getSharedPreferences("backup_options", Context.MODE_PRIVATE)

    /** 「选择导出数据」中插件数据项被关闭的键；缺省包含。 */
    private val _disabledPluginDataKeys = MutableStateFlow(
        prefs.getStringSet(KEY_PLUGIN_DISABLED, emptySet())?.toSet() ?: emptySet()
    )
    val disabledPluginDataKeys: StateFlow<Set<String>> = _disabledPluginDataKeys.asStateFlow()

    fun setPluginDataSelected(key: String, selected: Boolean) {
        val next = if (selected) _disabledPluginDataKeys.value - key else _disabledPluginDataKeys.value + key
        _disabledPluginDataKeys.value = next
        prefs.edit().putStringSet(KEY_PLUGIN_DISABLED, next).apply()
    }

    private val _exportOptions = MutableStateFlow(loadExportOptions())
    val exportOptions: StateFlow<BackupOptions> = _exportOptions.asStateFlow()

    /** 导出数据范围：勾选即持久化，下次进入页面沿用。 */
    fun updateExportOptions(options: BackupOptions) {
        _exportOptions.value = options
        prefs.edit()
            .putBoolean(KEY_PROVIDERS, options.providers)
            .putBoolean(KEY_REMOTE_CONNECTIONS, options.remoteConnections)
            .putBoolean(KEY_CHAT_HISTORY, options.chatHistory)
            .putBoolean(KEY_MCP_SERVERS, options.mcpServers)
            .putBoolean(KEY_PERMISSION_RULES, options.permissionRules)
            .putBoolean(KEY_APP_SETTINGS, options.appSettings)
            .putBoolean(KEY_WORKSPACE_FILES, options.workspaceFiles)
            .putBoolean(KEY_SKILLS, options.skills)
            .putBoolean(KEY_MEMORY, options.memory)
            .putBoolean(KEY_PROMPTS, options.prompts)
            .putBoolean(KEY_PLUGINS, options.plugins)
            .putBoolean(KEY_MODEL_PARAMETERS, options.modelParameters)
            .putBoolean(KEY_INCLUDE_SECRETS, options.includeSecrets)
            .putBoolean(KEY_INCLUDE_CREDENTIALS, options.includeCredentials)
            .putBoolean(KEY_GROUP_CHAT, options.groupChat)
            .putBoolean(KEY_APPEARANCE_ASSETS, options.appearanceAssets)
            .putBoolean(KEY_BACKUP_TARGETS, options.backupTargets)
            .putBoolean(KEY_SSH_KEYS, options.sshKeys)
            .putBoolean(KEY_IM_BRIDGE, options.imBridge)
            .putBoolean(KEY_SESSION_ATTACHMENTS, options.sessionAttachments)
            .putBoolean(KEY_BACKUP_SETTINGS, options.backupSettings)
            .apply()
    }

    private fun loadExportOptions(): BackupOptions = BackupOptions(
        providers = prefs.getBoolean(KEY_PROVIDERS, true),
        remoteConnections = prefs.getBoolean(KEY_REMOTE_CONNECTIONS, true),
        chatHistory = prefs.getBoolean(KEY_CHAT_HISTORY, true),
        mcpServers = prefs.getBoolean(KEY_MCP_SERVERS, true),
        permissionRules = prefs.getBoolean(KEY_PERMISSION_RULES, true),
        appSettings = prefs.getBoolean(KEY_APP_SETTINGS, true),
        workspaceFiles = prefs.getBoolean(KEY_WORKSPACE_FILES, false),
        skills = prefs.getBoolean(KEY_SKILLS, true),
        memory = prefs.getBoolean(KEY_MEMORY, true),
        prompts = prefs.getBoolean(KEY_PROMPTS, true),
        plugins = prefs.getBoolean(KEY_PLUGINS, true),
        modelParameters = prefs.getBoolean(KEY_MODEL_PARAMETERS, true),
        includeSecrets = prefs.getBoolean(KEY_INCLUDE_SECRETS, false),
        includeCredentials = prefs.getBoolean(KEY_INCLUDE_CREDENTIALS, false),
        groupChat = prefs.getBoolean(KEY_GROUP_CHAT, true),
        appearanceAssets = prefs.getBoolean(KEY_APPEARANCE_ASSETS, true),
        backupTargets = prefs.getBoolean(KEY_BACKUP_TARGETS, true),
        sshKeys = prefs.getBoolean(KEY_SSH_KEYS, true),
        imBridge = prefs.getBoolean(KEY_IM_BRIDGE, true),
        sessionAttachments = prefs.getBoolean(KEY_SESSION_ATTACHMENTS, false),
        backupSettings = prefs.getBoolean(KEY_BACKUP_SETTINGS, true)
    )

    /**
     * 导出口令校验（SAF 建文件前由界面先行拦截，这里兜底）：
     * 勾凭证/密钥必须有口令；非空口令须达最小长度。返回错误文案，null 表示通过。
     */
    fun exportPasswordError(password: String, options: BackupOptions): String? = when {
        options.includeCredentials && password.isEmpty() ->
            context.getString(R.string.backup_credentials_require_password)
        options.includeSecrets && password.isEmpty() ->
            context.getString(R.string.backup_secrets_require_password)
        password.isNotEmpty() && !BackupSecurity.isValidExportPassword(password.toCharArray()) ->
            context.getString(
                R.string.backup_password_too_short,
                BackupSecurity.MIN_EXPORT_PASSWORD_LENGTH
            )
        else -> null
    }

    /** 流式导出到 [output]（调用方打开，本方法负责关闭）。[pluginIds] 是勾选的插件数据区段。 */
    fun export(password: String, options: BackupOptions, output: OutputStream, pluginIds: Set<String>) {
        exportPasswordError(password, options)?.let { error ->
            _state.value = BackupState.Error(error)
            runCatching { output.close() }
            return
        }
        startWorking(0)
        viewModelScope.launch {
            val pw = password.toCharArray().takeIf { it.isNotEmpty() }
            try {
                withContext(Dispatchers.IO) {
                    backupManager.export(pw, options, output, pluginIds) { progress ->
                        updateProgress(progress)
                    }
                }
                _state.value = BackupState.ExportDone
            } catch (e: Exception) {
                _state.value = BackupState.Error(e.message ?: context.getString(R.string.backup_export_failed))
            } finally {
                _backupProgress.value = null
                pw?.fill('\u0000')
                runCatching { output.close() }
            }
        }
    }

    // ── 仅会话导出/导入 ───────────────────────────────

    /** 导出所有会话为会话包（仅会话/消息/待办三表，口令可空加密；不影响普通备份偏好）。 */
    fun exportSessions(password: String, output: OutputStream) {
        if (password.isNotEmpty() && !BackupSecurity.isValidExportPassword(password.toCharArray())) {
            _state.value = BackupState.Error(
                context.getString(
                    R.string.backup_password_too_short,
                    BackupSecurity.MIN_EXPORT_PASSWORD_LENGTH
                )
            )
            runCatching { output.close() }
            return
        }
        startWorking(0)
        viewModelScope.launch {
            val pw = password.toCharArray().takeIf { it.isNotEmpty() }
            try {
                withContext(Dispatchers.IO) {
                    backupManager.exportAllSessions(pw, output) { progress -> updateProgress(progress) }
                }
                _state.value = BackupState.SessionsExportDone
            } catch (e: Exception) {
                _state.value = BackupState.Error(e.message ?: context.getString(R.string.backup_export_failed))
            } finally {
                _backupProgress.value = null
                pw?.fill('\u0000')
                runCatching { output.close() }
            }
        }
    }

    /** 导入会话包：先物化解密并预览包内数据与目标，等待 [confirmSessionImport] 复核提交。 */
    fun importSessions(uri: Uri, password: String) {
        startSessionImport(uri, password)
    }

    /** 会话包口令错误后，用同一 URI 重新输入口令重试。 */
    fun retrySessionImport(password: String) {
        val uri = retrySessionImportUri
        if (uri == null) {
            _state.value = BackupState.Error(context.getString(R.string.backup_read_failed))
            return
        }
        startSessionImport(uri, password)
    }

    private fun startSessionImport(uri: Uri, password: String) {
        FileLogger.i(TAG, "会话包导入请求：${describeUri(uri)}（${if (password.isNotEmpty()) "加密" else "明文"}）")
        startWorking(0)
        viewModelScope.launch {
            val pw = password.toCharArray().takeIf { it.isNotEmpty() }
            try {
                withContext(NonCancellable) {
                    clearPreparedImport()
                    pendingSource?.let { old -> discardLocalSource(old) }
                    pendingSource = null
                    pendingRestoreProgressBase = 0
                    retrySessionImportUri = null
                    retryImportSource?.let { old -> discardLocalSource(old) }
                    retryImportSource = null
                }
                val prepared = withContext(Dispatchers.IO + NonCancellable) {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw IllegalArgumentException(context.getString(R.string.backup_read_failed))
                    input.use { backupManager.prepareImport(it, pw) }
                }
                val temp = prepared.file
                preparedImport = temp
                preparedWasEncrypted = prepared.wasEncrypted
                if (!isActive) {
                    clearPreparedImport()
                    return@launch
                }
                val preview = withContext(Dispatchers.IO + NonCancellable) {
                    temp.inputStream().use { source ->
                        backupManager.previewSessionImport(
                            source, null,
                            onProgress = { progress -> updateProgress(progress * 20 / 100) },
                            alreadyDecrypted = preparedWasEncrypted
                        )
                    }
                }
                preview.onSuccess {
                    _backupProgress.value = null
                    _state.value = BackupState.SessionImportReady(it)
                }.onFailure {
                    _backupProgress.value = null
                    clearPreparedImport()
                    _state.value = BackupState.Error(describeImportError(it))
                }
            } catch (e: CancellationException) {
                clearPreparedImport()
                throw e
            } catch (e: Exception) {
                val retryable = isWrongPasswordError(e)
                clearPreparedImport()
                if (retryable) retrySessionImportUri = uri
                _backupProgress.value = null
                _state.value = BackupState.Error(
                    describeImportError(e),
                    retryKind = if (retryable) PasswordRetryKind.SESSION_IMPORT else null
                )
            } finally {
                pw?.fill('\u0000')
            }
        }
    }

    /** 复核确认后提交会话包导入（复用预览时物化的解密临时文件）。 */
    fun confirmSessionImport() {
        if (_state.value !is BackupState.SessionImportReady) return
        startWorking(35)
        viewModelScope.launch {
            try {
                val temp = preparedImport
                    ?: throw IllegalStateException(context.getString(R.string.backup_read_failed))
                val result = withContext(Dispatchers.IO) {
                    temp.inputStream().use { source ->
                        backupManager.importSessions(
                            source, null,
                            onProgress = { progress -> updateProgress(35 + progress * 65 / 100) },
                            alreadyDecrypted = preparedWasEncrypted
                        )
                    }
                }
                result.onSuccess {
                    FileLogger.i(TAG, "会话包导入成功：$it")
                    _state.value = BackupState.SessionImportSuccess(it)
                }.onFailure {
                    FileLogger.e(TAG, "会话包导入失败", it)
                    _state.value = BackupState.Error(describeImportError(it))
                }
            } catch (e: Exception) {
                FileLogger.e(TAG, "会话包导入异常", e)
                _state.value = BackupState.Error(describeImportError(e))
            } finally {
                _backupProgress.value = null
                clearPreparedImport()
            }
        }
    }

    /** 取消会话包导入（预览确认阶段），清理临时文件。 */
    fun cancelSessionImport() {
        if (_state.value !is BackupState.SessionImportReady) return
        _state.value = BackupState.Idle
        _backupProgress.value = null
        viewModelScope.launch(Dispatchers.IO + NonCancellable) { clearPreparedImport() }
    }

    // ── 网络备份目标 ──────────────────────────────────────────

    fun saveTarget(target: BackupTarget) {
        viewModelScope.launch {
            // 保存校验/加密/落盘异常必须捕获展示，未捕获会直接崩溃且
            // 用户以为已保存（地址不合法、Keystore 不可用等）。
            runCatchingNonFatal { withContext(Dispatchers.IO) { targetRepository.save(target) } }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    FileLogger.e(TAG, "保存网络备份目标失败", e)
                    _networkState.value = NetworkBackupState.Error(
                        when (e.message) {
                            "backup_webdav_https_required" ->
                                context.getString(R.string.backup_webdav_https_required)
                            "backup_endpoint_invalid" ->
                                context.getString(R.string.backup_endpoint_invalid)
                            else -> e.message
                                ?: context.getString(R.string.backup_operation_failed)
                        }
                    )
                }
        }
    }

    fun deleteTarget(id: String) {
        viewModelScope.launch {
            runCatchingNonFatal { withContext(Dispatchers.IO) { targetRepository.delete(id) } }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    FileLogger.e(TAG, "删除网络备份目标失败", e)
                    _networkState.value = NetworkBackupState.Error(
                        e.message ?: context.getString(R.string.backup_operation_failed)
                    )
                }
        }
    }

    /**
     * 列表来源与操作目标一致性校验：当前列表状态存在时，下载/删除的
     * 目标必须与拉取列表时的快照一致（id/类型/地址/目录/桶），
     * 否则拒绝操作，避免列表后编辑目标把删除打到新地址。
     */
    private fun isListedTarget(target: BackupTarget): Boolean {
        val listed = (_networkState.value as? NetworkBackupState.RemoteList)?.target
            ?: return true
        return listed.id == target.id && listed.type == target.type &&
            listed.endpoint == target.endpoint &&
            listed.basePath == target.basePath &&
            listed.bucket == target.bucket
    }

    /** 测试任意目标（可未保存）的连通性，结果通过 [onResult] 回调（成功布尔 + 文案）。 */
    fun testTarget(target: BackupTarget, onResult: (Boolean, String) -> Unit) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { targetRepository.storageFor(target).testConnection().getOrThrow() }
            }
            result
                .onSuccess { onResult(true, context.getString(R.string.backup_net_test_success)) }
                .onFailure { onResult(false, it.message ?: context.getString(R.string.backup_net_test_failed)) }
        }
    }

    /** 导出当前备份并上传到 [target]。备份默认含解密后的 API Key / SSH 凭据，禁止明文上传远端。 */
    fun uploadToTarget(target: BackupTarget, password: String, pluginIds: Set<String>) {
        if (password.isEmpty()) {
            _networkState.value = NetworkBackupState.Error(
                context.getString(R.string.backup_net_upload_password_required)
            )
            return
        }
        if (!BackupSecurity.isValidExportPassword(password.toCharArray())) {
            _networkState.value = NetworkBackupState.Error(
                context.getString(
                    R.string.backup_password_too_short,
                    BackupSecurity.MIN_EXPORT_PASSWORD_LENGTH
                )
            )
            return
        }
        _backupProgress.value = 0
        _networkState.value = NetworkBackupState.Working
        viewModelScope.launch {
            val pw = password.toCharArray().takeIf { it.isNotEmpty() }
            var temp: File? = null
            try {
                temp = withContext(Dispatchers.IO) {
                    File.createTempFile("netbackup", ".tar.gz", context.cacheDir)
                }
                val file = temp
                withContext(Dispatchers.IO) {
                    file.outputStream().buffered().use { output ->
                        backupManager.export(pw, _exportOptions.value, output, pluginIds) { progress ->
                            updateProgress(progress * 60 / 100)
                        }
                    }
                }
                updateProgress(60)
                val name = "hulicode-backup-${fileTimestamp()}-${java.util.UUID.randomUUID().toString().take(8)}.tar.gz"
                val result = withContext(Dispatchers.IO) {
                    runCatching { targetRepository.storageFor(target).upload(name, file).getOrThrow() }
                }
                result
                    .onSuccess { _networkState.value = NetworkBackupState.UploadDone(target.name) }
                    .onFailure {
                        _networkState.value = NetworkBackupState.Error(
                            it.message ?: context.getString(R.string.backup_net_upload_failed)
                        )
                    }
            } catch (e: Exception) {
                FileLogger.e(TAG, "网络备份上传失败", e)
                _networkState.value = NetworkBackupState.Error(e.message ?: context.getString(R.string.backup_net_upload_failed))
            } finally {
                _backupProgress.value = null
                pw?.fill('\u0000')
                val file = temp
                if (file != null) withContext(Dispatchers.IO + NonCancellable) { BackupTempFiles.secureDelete(file) }
            }
        }
    }

    /** 拉取 [target] 上的备份列表。 */
    fun loadRemoteBackups(target: BackupTarget) {
        _backupProgress.value = null
        _networkState.value = NetworkBackupState.Working
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { targetRepository.storageFor(target).list().getOrThrow() }
            }
            result
                .onSuccess { items ->
                    _networkState.value =
                    NetworkBackupState.RemoteList(target.id, target.name, items, target)
                }
                .onFailure {
                    _networkState.value = NetworkBackupState.Error(
                        it.message ?: context.getString(R.string.backup_net_list_failed)
                    )
                }
        }
    }

    /** 删除远端某个备份后刷新列表。 */
    fun deleteRemoteBackup(target: BackupTarget, name: String) {
        if (!isListedTarget(target)) {
            _networkState.value = NetworkBackupState.Error(
                context.getString(R.string.backup_net_target_changed)
            )
            return
        }
        _backupProgress.value = null
        _networkState.value = NetworkBackupState.Working
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { targetRepository.storageFor(target).delete(name).getOrThrow() }
            }
            result
                .onSuccess { loadRemoteBackups(target) }
                .onFailure {
                    _networkState.value = NetworkBackupState.Error(
                        it.message ?: context.getString(R.string.backup_net_delete_failed)
                    )
                }
        }
    }

    /** 从 [target] 下载 [name] 并进入导入流程。 */
    fun restoreFromRemote(target: BackupTarget, name: String, password: String) {
        if (!isListedTarget(target)) {
            _networkState.value = NetworkBackupState.Error(
                context.getString(R.string.backup_net_target_changed)
            )
            return
        }
        startWorking(0)
        _networkState.value = NetworkBackupState.Idle
        viewModelScope.launch {
            val pw = password.toCharArray().takeIf { it.isNotEmpty() }
            try {
                val temp = withContext(Dispatchers.IO) {
                    File.createTempFile("netrestore", ".tar.gz", context.cacheDir)
                }
                val result = withContext(Dispatchers.IO) {
                    runCatching { targetRepository.storageFor(target).download(name, temp).getOrThrow() }
                }
                result
                    // 成功时把口令所有权交给 startImport（它在自己的 finally 里清零）；
                    // 这里不能提前清零，否则异步导入读到的会是全 NUL 口令，导致解密失败。
                    .onSuccess {
                        updateProgress(20)
                        startImport(ImportSource.Local(temp), pw, progressStart = 20)
                    }
                    .onFailure {
                        withContext(Dispatchers.IO + NonCancellable) { BackupTempFiles.secureDelete(temp) }
                        pw?.fill('\u0000')
                        _backupProgress.value = null
                        _state.value = BackupState.Error(describeImportError(it))
                    }
            } catch (e: Exception) {
                FileLogger.e(TAG, "网络备份恢复失败", e)
                pw?.fill('\u0000')
                _backupProgress.value = null
                _state.value = BackupState.Error(describeImportError(e))
            }
        }
    }

    fun dismissNetworkState() {
        _networkState.value = NetworkBackupState.Idle
    }

    // ── 导入 ──────────────────────────────────────────────────

    /** 从 SAF Uri 流式导入：先校验/解密并预览，备份含工作区数据时进入勾选确认，否则进入还原预览。 */
    fun import(uri: Uri, password: String) {
        FileLogger.i(TAG, "导入请求：${describeUri(uri)}（${if (password.isNotEmpty()) "加密" else "明文"}）")
        startImport(ImportSource.Saf(uri), password.toCharArray().takeIf { it.isNotEmpty() })
    }

    /** 口令错误后，用同一来源重新输入口令重试。 */
    fun retryImport(password: String) {
        val source = retryImportSource
        if (source == null) {
            _state.value = BackupState.Error(context.getString(R.string.backup_read_failed))
            return
        }
        FileLogger.i(TAG, "重试导入口令：${describeSource(source)}")
        startImport(source, password.toCharArray().takeIf { it.isNotEmpty() })
    }

    private fun startImport(source: ImportSource, pw: CharArray?, progressStart: Int = 0) {
        startWorking(progressStart)
        viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    clearPreparedImport()
                    val stalePending = pendingSource
                    if (stalePending != null && stalePending != source) discardLocalSource(stalePending)
                    pendingSource = null
                    pendingRestoreProgressBase = 0
                    val staleRetry = retryImportSource
                    if (staleRetry != null && staleRetry != source) discardLocalSource(staleRetry)
                    retryImportSource = null
                    retrySessionImportUri = null
                }
                val preview = withContext(Dispatchers.IO + NonCancellable) {
                    val input = openStream(source)
                        ?: throw IllegalArgumentException(context.getString(R.string.backup_read_failed))
                    input.use {
                        // 加密和解密流都先物化到临时文件：校验格式/解密/校验和并验证 tar 结构后再进入预览；
                        // 临时文件保留到还原完成或取消，避免还原阶段重开加密源文件。
                        val prepared = backupManager.prepareImport(it, pw) { progress ->
                            updateProgress(progressStart + progress * 15 / 100)
                        }
                        preparedImport = prepared.file
                        preparedWasEncrypted = prepared.wasEncrypted
                        prepared.file.inputStream().use { decrypted ->
                            backupManager.previewImport(
                                decrypted, null,
                                onProgress = { progress ->
                                    updateProgress(progressStart + 15 + progress * 5 / 100)
                                },
                                alreadyDecrypted = prepared.wasEncrypted
                            ).getOrThrow()
                        }
                    }
                }
                if (!isActive) {
                    clearPreparedImport()
                    discardLocalSource(source)
                    return@launch
                }
                val restoreBase = progressStart + 20
                pendingSource = source
                pendingRestoreProgressBase = restoreBase
                _backupProgress.value = null
                pendingSelectedWorkspaces = null
                _state.value = if (preview.hasWorkspaceData) {
                    BackupState.WorkspaceSelection(preview.workspaces, preview)
                } else {
                    BackupState.RestorePreview(
                        preview = preview,
                        selectedCategories = preview.defaultSelectedCategories.ifEmpty {
                            preview.availableCategories - preview.highRiskCategories
                        },
                        conflictPolicy = ConflictPolicy.OVERWRITE
                    )
                }
            } catch (e: CancellationException) {
                clearPreparedImport()
                discardLocalSource(source)
                throw e
            } catch (e: Exception) {
                val retryable = isWrongPasswordError(e)
                clearPreparedImport()
                if (retryable) {
                    retryImportSource = source
                } else {
                    discardLocalSource(source)
                }
                _backupProgress.value = null
                _state.value = BackupState.Error(
                    describeImportError(e),
                    retryKind = if (retryable) PasswordRetryKind.IMPORT else null
                )
            } finally {
                pw?.fill('\u0000')
            }
        }
    }

    /** 判断异常链中是否包含口令错误，用于保留来源并开放重试入口。 */
    private fun isWrongPasswordError(e: Throwable): Boolean {
        var current: Throwable? = e
        var depth = 0
        while (current != null && depth < 5) {
            if (current is BackupWrongPasswordException) return true
            current = current.cause
            depth++
        }
        return false
    }

    /**
     * 工作区勾选确认后进入类别预览（高危类别默认不勾、二次确认），
     * 不再跳过预览直接全量还原 MCP/权限/凭证等高危项。
     */
    fun confirmImportSelection(selected: Set<String>) {
        val current = _state.value
        if (current !is BackupState.WorkspaceSelection) return
        val preview = current.preview
        if (preview == null || preparedImport == null) {
            _state.value = BackupState.Error(context.getString(R.string.backup_read_failed))
            return
        }
        pendingSelectedWorkspaces = selected
        _state.value = BackupState.RestorePreview(
            preview = preview,
            // 工作区文件是高危类别：已在上一步明确勾选工作区时才默认带上。
            selectedCategories = preview.defaultSelectedCategories.ifEmpty {
                preview.availableCategories - preview.highRiskCategories
            } + if (selected.isNotEmpty()) setOf(RestoreCategory.WORKSPACE_FILES) else emptySet(),
            conflictPolicy = ConflictPolicy.OVERWRITE
        )
    }

    /** 取消工作区勾选，中止导入。 */
    fun cancelImportSelection() {
        if (_state.value is BackupState.WorkspaceSelection) {
            _state.value = BackupState.Idle
            val source = pendingSource
            pendingSource = null
            pendingRestoreProgressBase = 0
            _backupProgress.value = null
            viewModelScope.launch(Dispatchers.IO + NonCancellable) {
                clearPreparedImport()
                (source as? ImportSource.Local)?.file?.let { BackupTempFiles.secureDelete(it) }
            }
        }
    }

    /** 还原预览：勾选/取消某个类别。 */
    fun setRestoreCategorySelected(category: RestoreCategory, selected: Boolean) {
        val current = _state.value
        if (current !is BackupState.RestorePreview) return
        val next = if (selected) current.selectedCategories + category else current.selectedCategories - category
        _state.value = current.copy(selectedCategories = next)
    }

    /** 还原预览：选择冲突策略（覆盖 / 合并保留）。 */
    fun setRestoreConflictPolicy(policy: ConflictPolicy) {
        val current = _state.value
        if (current is BackupState.RestorePreview) _state.value = current.copy(conflictPolicy = policy)
    }

    /** 复核确认后按勾选类别与冲突策略还原（复用已校验的解密文件）。 */
    fun confirmRestore(selectedWorkspaces: Set<String>? = null) {
        val current = _state.value
        if (current !is BackupState.RestorePreview) return
        if (current.selectedCategories.isEmpty()) {
            _state.value = BackupState.Error(context.getString(R.string.backup_restore_no_categories))
            return
        }
        val restoreBase = pendingRestoreProgressBase
        startWorking(restoreBase)
        val source = pendingSource
        viewModelScope.launch {
            if (source != null && preparedImport != null) {
                restoreFromSource(
                    source,
                    selectedWorkspaces ?: pendingSelectedWorkspaces,
                    restoreBase, current.selectedCategories, current.conflictPolicy
                )
            } else {
                _backupProgress.value = null
                _state.value = BackupState.Error(context.getString(R.string.backup_read_failed))
            }
        }
    }

    /** 取消还原预览，中止导入。 */
    fun cancelRestorePreview() {
        if (_state.value is BackupState.RestorePreview) {
            _state.value = BackupState.Idle
            val source = pendingSource
            pendingSource = null
            pendingRestoreProgressBase = 0
            _backupProgress.value = null
            viewModelScope.launch(Dispatchers.IO + NonCancellable) {
                clearPreparedImport()
                (source as? ImportSource.Local)?.file?.let { BackupTempFiles.secureDelete(it) }
            }
        }
    }

    private suspend fun restoreFromSource(
        source: ImportSource,
        selected: Set<String>?,
        progressBase: Int = 0,
        selectedCategories: Set<RestoreCategory>? = null,
        conflictPolicy: ConflictPolicy = ConflictPolicy.OVERWRITE
    ) {
        try {
            FileLogger.i(TAG, "开始还原：${describeSource(source)}${if (selected != null) "，勾选工作区=${selected.size}个" else "，全量"}")
            val prepared = preparedImport
                ?: throw IllegalStateException(context.getString(R.string.backup_read_failed))
            val result = withContext(Dispatchers.IO) {
                prepared.inputStream().use { input ->
                    if (selectedCategories == null) {
                        backupManager.import(
                            input, null, selected,
                            onProgress = { progress ->
                                updateProgress(progressBase + progress * (100 - progressBase) / 100)
                            },
                            alreadyDecrypted = preparedWasEncrypted
                        )
                    } else {
                        backupManager.importSelected(
                            input, null, selectedCategories, conflictPolicy, selected,
                            onProgress = { progress ->
                                updateProgress(progressBase + progress * (100 - progressBase) / 100)
                            },
                            alreadyDecrypted = preparedWasEncrypted
                        )
                    }
                }
            }
            result.onSuccess {
                    FileLogger.i(TAG, "还原成功：$it")
                    _state.value = BackupState.ImportSuccess(it)
                }
                .onFailure {
                    FileLogger.e(TAG, "还原失败", it)
                    _state.value = BackupState.Error(describeImportError(it))
                }
        } catch (e: Exception) {
            FileLogger.e(TAG, "还原异常", e)
            _state.value = BackupState.Error(describeImportError(e))
        } finally {
            _backupProgress.value = null
            clearPreparedImport()
            discardLocalSource(source)
            pendingSource = null
            retryImportSource = null
            pendingRestoreProgressBase = 0
            pendingSelectedWorkspaces = null
        }
    }

    private suspend fun openStream(source: ImportSource): InputStream? = withContext(Dispatchers.IO) {
        when (source) {
            is ImportSource.Saf -> context.contentResolver.openInputStream(source.uri)
            is ImportSource.Local -> if (source.file.exists()) source.file.inputStream() else null
        }
    }

    /** 删除下载到本地的临时文件（SAF 来源无副作用）。 */
    private suspend fun discardLocalSource(source: ImportSource) {
        val file = (source as? ImportSource.Local)?.file ?: return
        withContext(Dispatchers.IO + NonCancellable) { BackupTempFiles.secureDelete(file) }
    }

    private suspend fun clearPreparedImport() {
        val file = preparedImport
        preparedImport = null
        preparedWasEncrypted = false
        withContext(Dispatchers.IO + NonCancellable) { file?.let { BackupTempFiles.secureDelete(it) } }
    }

    override fun onCleared() {
        // 解密明文临时文件覆写后删除；覆写大文件不能堵主线程，后台
        // 线程执行，进程被杀的残留由下次启动清理兜底。
        val temps = listOfNotNull(
            preparedImport,
            (pendingSource as? ImportSource.Local)?.file,
            (retryImportSource as? ImportSource.Local)?.file
        )
        preparedImport = null
        preparedWasEncrypted = false
        pendingSource = null
        retryImportSource = null
        retrySessionImportUri = null
        if (temps.isNotEmpty()) {
            Thread { temps.forEach { BackupTempFiles.secureDelete(it) } }.start()
        }
        super.onCleared()
    }

    /** 日志用 URI 摘要：只保留 scheme://authority/最后一段，避免记录完整路径。 */
    private fun describeUri(uri: Uri): String {
        val last = uri.lastPathSegment ?: ""
        return "${uri.scheme}://${uri.authority}/…/$last"
    }

    private fun describeSource(source: ImportSource): String = when (source) {
        is ImportSource.Saf -> describeUri(source.uri)
        is ImportSource.Local -> "remote:${source.file.name}"
    }

    private fun describeImportError(e: Throwable): String = when (e) {
        is BackupImportException -> e.message ?: context.getString(R.string.backup_import_failed)
        is com.hulicode.feature.backup.domain.BackupPasswordRequiredException ->
            context.getString(R.string.backup_import_password_required)
        is BackupWrongPasswordException -> context.getString(
            if (e.legacyAmbiguous) R.string.backup_import_wrong_password_legacy
            else R.string.backup_import_wrong_password_retry
        )
        is BackupCorruptedException -> context.getString(R.string.backup_import_file_corrupted_hint)
        is BackupUnsupportedVersionException -> context.getString(R.string.backup_import_version_too_new_hint)
        is BackupNotBackupException -> context.getString(R.string.backup_import_not_hulicode_backup_hint)
        is BackupDecryptionException -> context.getString(R.string.backup_import_file_corrupted_hint)
        is BackupExportSelfCheckException -> e.message ?: context.getString(R.string.backup_export_failed)
        else -> buildString {
            append(e.message ?: e::class.simpleName ?: context.getString(R.string.backup_import_failed))
            // 诊断期附上 cause 链（最多两层），方便定位真实异常
            var cause = e.cause
            var depth = 0
            while (cause != null && depth < 2) {
                append("\nCaused by: ")
                append(cause::class.simpleName ?: context.getString(R.string.common_unknown_exception))
                append(": ")
                append(cause.message ?: "")
                cause = cause.cause
                depth++
            }
        }
    }

    fun reset() {
        when (val state = _state.value) {
            is BackupState.WorkspaceSelection -> cancelImportSelection()
            is BackupState.RestorePreview -> cancelRestorePreview()
            is BackupState.SessionImportReady -> cancelSessionImport()
            else -> {
                _backupProgress.value = null
                _state.value = BackupState.Idle
                val retrySource = retryImportSource
                retryImportSource = null
                retrySessionImportUri = null
                if (retrySource != null) {
                    viewModelScope.launch(Dispatchers.IO + NonCancellable) { discardLocalSource(retrySource) }
                }
            }
        }
    }

    // ── 自动备份 ─────────────────────────────────────────

    val autoBackupSettings: StateFlow<AutoBackupSettings> = autoBackupSettingsRepository.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AutoBackupSettings())

    /** 保存自动备份配置并同步调度周期任务。 */
    fun saveAutoBackupSettings(settings: AutoBackupSettings) {
        viewModelScope.launch {
            runCatching {
                autoBackupSettingsRepository.save(settings)
                if (settings.enabled && settings.directoryUri != null) {
                    AutoBackupScheduler.schedule(context, settings.frequency)
                } else {
                    AutoBackupScheduler.cancel(context)
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "保存自动备份设置失败", e)
                _state.value = BackupState.Error(describeImportError(e))
            }
        }
    }

    /** 设置/更改自动备份口令（Keystore 加密保存，之后自动备份加密写出）。 */
    fun setAutoBackupPassword(password: String) {
        if (!BackupSecurity.isValidExportPassword(password.toCharArray())) {
            _state.value = BackupState.Error(
                context.getString(
                    R.string.backup_password_too_short,
                    BackupSecurity.MIN_EXPORT_PASSWORD_LENGTH
                )
            )
            return
        }
        viewModelScope.launch {
            val chars = password.toCharArray()
            runCatchingNonFatal {
                withContext(Dispatchers.IO) {
                    autoBackupSettingsRepository.savePassword(chars)
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "保存自动备份口令失败", e)
                _state.value = BackupState.Error(describeImportError(e))
            }
        }
    }

    /** 清除自动备份口令；之后自动备份暂停，直到重新设置口令或确认明文。 */
    fun clearAutoBackupPassword() {
        viewModelScope.launch {
            runCatchingNonFatal {
                withContext(Dispatchers.IO) { autoBackupSettingsRepository.clearPassword() }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "清除自动备份口令失败", e)
                _state.value = BackupState.Error(describeImportError(e))
            }
        }
    }

    /** 立即执行一次自动备份（界面按钮）。 */
    fun runAutoBackupNow() {
        val settings = autoBackupSettings.value
        if (!settings.enabled || settings.directoryUri == null) {
            _state.value = BackupState.Error(context.getString(R.string.backup_auto_backup_not_configured))
            return
        }
        startWorking(0)
        viewModelScope.launch {
            var password: CharArray? = null
            try {
                password = withContext(Dispatchers.IO) {
                    autoBackupSettingsRepository.loadPassword()
                }
                val result = withContext(Dispatchers.IO) {
                    backupManager.runAutoBackup(settings, password) { progress ->
                        updateProgress(progress)
                    }
                }
                result.onSuccess {
                    FileLogger.i(TAG, "立即自动备份成功：${it.fileName}")
                    _state.value = BackupState.ExportDone
                }.onFailure {
                    FileLogger.e(TAG, "立即自动备份失败", it)
                    _state.value = BackupState.Error(describeImportError(it))
                }
            } catch (e: Exception) {
                FileLogger.e(TAG, "立即自动备份异常", e)
                _state.value = BackupState.Error(describeImportError(e))
            } finally {
                password?.fill('\u0000')
                _backupProgress.value = null
            }
        }
    }

    private fun fileTimestamp(): String =
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    companion object {
        private const val TAG = "Backup"
        private const val KEY_PROVIDERS = "providers"
        private const val KEY_REMOTE_CONNECTIONS = "remote_connections"
        private const val KEY_CHAT_HISTORY = "chat_history"
        private const val KEY_MCP_SERVERS = "mcp_servers"
        private const val KEY_PERMISSION_RULES = "permission_rules"
        private const val KEY_APP_SETTINGS = "app_settings"
        private const val KEY_WORKSPACE_FILES = "workspace_files"
        private const val KEY_SKILLS = "skills"
        private const val KEY_MEMORY = "memory"
        private const val KEY_PROMPTS = "prompts"
        private const val KEY_PLUGINS = "plugins"
        private const val KEY_MODEL_PARAMETERS = "model_parameters"
        private const val KEY_INCLUDE_SECRETS = "include_secrets"
        private const val KEY_INCLUDE_CREDENTIALS = "include_credentials"
        private const val KEY_GROUP_CHAT = "group_chat"
        private const val KEY_APPEARANCE_ASSETS = "appearance_assets"
        private const val KEY_BACKUP_TARGETS = "backup_targets"
        private const val KEY_SSH_KEYS = "ssh_keys"
        private const val KEY_IM_BRIDGE = "im_bridge"
        private const val KEY_SESSION_ATTACHMENTS = "session_attachments"
        private const val KEY_BACKUP_SETTINGS = "backup_settings"
        private const val KEY_PLUGIN_DISABLED = "plugin_disabled"
    }
}
