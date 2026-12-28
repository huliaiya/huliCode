package com.hulicode.feature.settings.presentation.section

import android.content.Context
import android.widget.Toast
import com.hulicode.R
import com.hulicode.feature.agent.domain.mcp.McpConfigRepository
import com.hulicode.feature.agent.domain.mcp.McpImportParser
import com.hulicode.feature.agent.domain.mcp.McpManager
import com.hulicode.feature.agent.domain.mcp.McpScope
import com.hulicode.feature.agent.domain.mcp.McpServerConfig
import com.hulicode.feature.agent.domain.mcp.McpServerEntry
import com.hulicode.feature.agent.domain.mcp.McpServerStatus
import com.hulicode.feature.agent.domain.mcp.McpToolDescriptor
import com.hulicode.feature.agent.domain.mcp.McpTrustRequiredException
import com.hulicode.feature.agent.domain.mcp.auth.McpOAuthCancelledException
import com.hulicode.feature.settings.presentation.McpAuthUiState
import com.hulicode.feature.settings.presentation.McpImportUiState
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.scopes.ViewModelScoped
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject

@ViewModelScoped
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class McpSettingsStateHolder @Inject constructor(
    @ApplicationContext private val context: Context,
    private val mcpConfigRepository: McpConfigRepository,
    private val mcpManager: McpManager
) : SectionStateHolder() {
    private val _mcpEntries = MutableStateFlow<List<McpServerEntry>>(emptyList())
    val mcpEntries: StateFlow<List<McpServerEntry>> = _mcpEntries.asStateFlow()

    val mcpStatuses: StateFlow<List<McpServerStatus>> = mcpManager.statuses

    private val _mcpReloading = MutableStateFlow(false)
    val mcpReloading: StateFlow<Boolean> = _mcpReloading.asStateFlow()

    private val _mcpAuthState = MutableStateFlow(McpAuthUiState())
    val mcpAuthState: StateFlow<McpAuthUiState> = _mcpAuthState.asStateFlow()

    private val _mcpImportState = MutableStateFlow(McpImportUiState())
    val mcpImportState: StateFlow<McpImportUiState> = _mcpImportState.asStateFlow()


    /** 写配置并检查结果：被拒时提示用户且返回 false，调用方不得继续重连/报成功。 */
    private suspend fun saveServers(scope: McpScope, servers: List<McpServerConfig>): Boolean {
        val saved = if (scope == McpScope.GLOBAL) {
            mcpConfigRepository.setGlobalServers(servers)
        } else {
            mcpConfigRepository.setProjectServers(servers)
        }
        if (!saved) {
            Toast.makeText(context, R.string.mcp_save_rejected, Toast.LENGTH_LONG).show()
        }
        return saved
    }

    override fun onAttached() {
        viewModelScope.launch {
            mcpConfigRepository.effectiveEntriesFlow.collectLatest {
                _mcpEntries.value = it
            }
        }
    }

    fun upsertMcpServer(originalName: String?, initialScope: McpScope?, config: McpServerConfig, scope: McpScope) {
        viewModelScope.launch {
            saveMcpServerInternal(originalName, initialScope, config, scope)
        }
    }

    private suspend fun saveMcpServerInternal(
        originalName: String?,
        initialScope: McpScope?,
        config: McpServerConfig,
        scope: McpScope,
        explicitTrust: Boolean = true,
        connectAfterSave: Boolean = false
    ) {
        // 作用域迁移：仅当保存作用域与原来不同时，从原作用域移除旧条目，
        // 避免残留条目在合并时（项目优先）继续覆盖新作用域的配置。
        if (originalName != null && initialScope != null && initialScope != scope) {
            val oldBase = if (initialScope == McpScope.GLOBAL) mcpConfigRepository.getGlobalServers() else mcpConfigRepository.getProjectServers()
            val oldUpdated = oldBase.filterNot { it.name == originalName }
            if (!saveServers(initialScope, oldUpdated)) return
        }
        val base = if (scope == McpScope.GLOBAL) mcpConfigRepository.getGlobalServers() else mcpConfigRepository.getProjectServers()
        val ordered = LinkedHashMap<String, McpServerConfig>()
        base.forEach { ordered[it.name] = it }
        if (originalName != null && originalName != config.name) {
            ordered.remove(originalName)
        }
        ordered[config.name] = config
        val updated = ordered.values.toList()
        if (!saveServers(scope, updated)) return
        _mcpReloading.value = true
        try {
            if (originalName != null && originalName != config.name) {
                mcpManager.removeServer(originalName)
            }
            if (connectAfterSave) {
                // 仅「保存并授权」这类显式连接动作才在保存后重连；
                // 信任延后到授权成功（explicitTrust=false，取消不残留）。
                mcpManager.reloadServer(config.name, explicitTrust = explicitTrust)
            } else {
                // 保存不自动连接：断开可能在跑的旧配置进程，新配置等用户
                // 点启用/重连（项目级还须信任）后再连，避免改完即执行新 command。
                mcpManager.removeServer(config.name)
                Toast.makeText(context, R.string.mcp_saved_not_connected, Toast.LENGTH_LONG).show()
            }
        } finally {
            _mcpReloading.value = false
        }
    }

    /** 保存最新表单配置并立即发起 OAuth 授权，确保弹窗中修改的 client_id 等字段即时生效。 */
    fun saveAndAuthorizeMcpServer(
        originalName: String?,
        initialScope: McpScope?,
        config: McpServerConfig,
        scope: McpScope
    ) {
        if (_mcpAuthState.value.inProgress) return
        viewModelScope.launch {
            saveMcpServerInternal(originalName, initialScope, config, scope, explicitTrust = false, connectAfterSave = true)
            _mcpAuthState.value = McpAuthUiState(serverName = config.name, inProgress = true)
            val result = mcpManager.authorize(config.name)
            _mcpAuthState.value = when {
                result.isSuccess -> McpAuthUiState(serverName = config.name, success = true)
                result.exceptionOrNull() is McpOAuthCancelledException -> McpAuthUiState()
                else -> McpAuthUiState(serverName = config.name, error = authErrorText(result.exceptionOrNull()))
            }
        }
    }

    fun deleteMcpServer(name: String, scope: McpScope) {
        viewModelScope.launch {
            val base = if (scope == McpScope.GLOBAL) mcpConfigRepository.getGlobalServers() else mcpConfigRepository.getProjectServers()
            val updated = base.filterNot { it.name == name }
            if (!saveServers(scope, updated)) return@launch
            _mcpReloading.value = true
            try {
                mcpManager.removeServer(name)
            } finally {
                _mcpReloading.value = false
            }
        }
    }

    /**
     * 批量删除 MCP server（列表多选批量操作）。
     * 配置按作用域分组写：同作用域只读一次、写一次；写文件不能逐条做，否则 N 条就是 N 次全量重写。
     * 删完一次性断开（[McpManager.removeServers]），避免反复抢连接锁。
     */
    fun deleteMcpServers(targets: List<Pair<String, McpScope>>) {
        if (targets.isEmpty()) return
        viewModelScope.launch {
            targets.groupBy({ it.second }, { it.first }).forEach { (scope, names) ->
                val nameSet = names.toSet()
                val base = if (scope == McpScope.GLOBAL) {
                    mcpConfigRepository.getGlobalServers()
                } else {
                    mcpConfigRepository.getProjectServers()
                }
                val updated = base.filterNot { it.name in nameSet }
                saveServers(scope, updated)
            }
            _mcpReloading.value = true
            try {
                mcpManager.removeServers(targets.map { it.first })
            } finally {
                _mcpReloading.value = false
            }
        }
    }

    /** 批量启用 / 停用 MCP server：配置按作用域分组各写一次，再逐个重连（停用的会落到 DISABLED 状态）。 */
    fun setMcpServersEnabled(targets: List<Pair<String, McpScope>>, enabled: Boolean) {
        if (targets.isEmpty()) return
        viewModelScope.launch {
            targets.groupBy({ it.second }, { it.first }).forEach { (scope, names) ->
                val nameSet = names.toSet()
                val base = if (scope == McpScope.GLOBAL) {
                    mcpConfigRepository.getGlobalServers()
                } else {
                    mcpConfigRepository.getProjectServers()
                }
                val updated = base.map { if (it.name in nameSet) it.copy(enabled = enabled) else it }
                saveServers(scope, updated)
            }
            _mcpReloading.value = true
            try {
                targets.map { it.first }.distinct().forEach { mcpManager.reloadServer(it) }
                notifyIfTrustRequired(targets.map { it.first })
            } finally {
                _mcpReloading.value = false
            }
        }
    }

    /** 批量重连 MCP server（多选后一次性刷新连接状态）。 */
    fun reconnectMcpServers(names: Collection<String>) {
        if (names.isEmpty()) return
        viewModelScope.launch {
            _mcpReloading.value = true
            try {
                names.distinct().forEach { mcpManager.reloadServer(it) }
                notifyIfTrustRequired(names)
            } finally {
                _mcpReloading.value = false
            }
        }
    }

    fun setMcpServerEnabled(name: String, enabled: Boolean, scope: McpScope) {
        viewModelScope.launch {
            val base = if (scope == McpScope.GLOBAL) mcpConfigRepository.getGlobalServers() else mcpConfigRepository.getProjectServers()
            val updated = base.map { if (it.name == name) it.copy(enabled = enabled) else it }
            if (!saveServers(scope, updated)) return@launch
            _mcpReloading.value = true
            try {
                // 启用不等于信任：未信任的项目级条目保持待信任，等用户点开审阅后显式信任。
                mcpManager.reloadServer(name)
                if (enabled) notifyIfTrustRequired(listOf(name))
            } finally {
                _mcpReloading.value = false
            }
        }
    }

    /** 触发某个 server 的 OAuth 授权，结果（含失败原因）写入 [mcpAuthState] 供编辑弹窗展示。 */
    fun authorizeMcpServer(name: String) {
        if (_mcpAuthState.value.inProgress) return
        viewModelScope.launch {
            _mcpAuthState.value = McpAuthUiState(serverName = name, inProgress = true)
            val result = mcpManager.authorize(name)
            _mcpAuthState.value = when {
                result.isSuccess -> McpAuthUiState(serverName = name, success = true)
                result.exceptionOrNull() is McpOAuthCancelledException -> McpAuthUiState()
                else -> McpAuthUiState(serverName = name, error = authErrorText(result.exceptionOrNull()))
            }
        }
    }

    fun cancelMcpAuthorize(name: String) {
        mcpManager.cancelAuthorize(name)
    }

    /** 从粘贴的 JSON / 配置提示词 / 远程地址 / 本地命令批量导入到指定作用域；同名覆盖。 */
    fun importMcpServersFromJson(raw: String, scope: McpScope) {
        viewModelScope.launch {
            _mcpImportState.value = McpImportUiState(inProgress = true)
            val parsed = runCatching { McpImportParser.parseText(raw) }.getOrElse {
                _mcpImportState.value = McpImportUiState(error = it.message)
                return@launch
            }
            val valid = parsed.filter { McpServerConfig.isValidName(it.name) }
            if (valid.isEmpty()) {
                _mcpImportState.value = McpImportUiState(error = context.getString(R.string.mcp_json_import_empty))
                return@launch
            }
            runCatching {
                val existing = if (scope == McpScope.GLOBAL) {
                    mcpConfigRepository.getGlobalServers()
                } else {
                    mcpConfigRepository.getProjectServers()
                }
                val merged = LinkedHashMap<String, McpServerConfig>()
                existing.forEach { merged[it.name] = it }
                // 导入保存不自动连接：条目落为停用、不记信任、不重连，
                // 用户逐条审阅后手动启用（项目级点「信任并连接」）。
                valid.forEach { merged[it.name] = it.copy(enabled = false) }
                val list = merged.values.toList()
                check(saveServers(scope, list)) { context.getString(R.string.mcp_save_rejected) }
                // 断开同名旧进程，避免旧配置继续跑；不信任、不重连新条目。
                valid.forEach { mcpManager.removeServer(it.name) }
            }.onSuccess {
                _mcpImportState.value = McpImportUiState(importedCount = valid.size)
                Toast.makeText(context, R.string.mcp_saved_not_connected, Toast.LENGTH_LONG).show()
            }.onFailure {
                _mcpImportState.value = McpImportUiState(error = it.message)
            }
        }
    }

    fun clearMcpImportState() {
        _mcpImportState.value = McpImportUiState()
    }

    fun logoutMcpServer(name: String) {
        viewModelScope.launch {
            mcpManager.logout(name)
            _mcpAuthState.value = McpAuthUiState()
        }
    }

    fun clearMcpAuthState() {
        _mcpAuthState.value = McpAuthUiState()
    }

    fun reloadMcp() {
        viewModelScope.launch {
            _mcpReloading.value = true
            try {
                mcpManager.reload()
            } finally {
                _mcpReloading.value = false
            }
        }
    }

    /** 仅重连指定 server（编辑弹窗右上角刷新工具用）。 */
    fun reloadMcpServer(name: String) {
        viewModelScope.launch {
            _mcpReloading.value = true
            try {
                // 刷新工具/重连不等于信任：未信任项目级条目不连接。
                mcpManager.reloadServer(name)
                notifyIfTrustRequired(listOf(name))
            } finally {
                _mcpReloading.value = false
            }
        }
    }

    /** 用户审阅项目级配置后信任并连接（未信任时默认不自动执行其 command）。 */
    fun trustMcpServer(name: String, fingerprint: String? = null) {
        viewModelScope.launch {
            _mcpReloading.value = true
            try {
                mcpManager.trustProjectServer(name, fingerprint)
            } finally {
                _mcpReloading.value = false
            }
        }
    }

    /** 启用/重连后仍有项目级条目待信任时提示去点开审阅，不静默假装已连接。 */
    private fun notifyIfTrustRequired(names: Collection<String>) {
        val untrusted = mcpManager.statuses.value.any {
            it.name in names && it.state == McpServerStatus.State.UNTRUSTED
        }
        if (untrusted) {
            Toast.makeText(context, R.string.mcp_trust_required_hint, Toast.LENGTH_LONG).show()
        }
    }

    private fun authErrorText(error: Throwable?): String? =
        if (error is McpTrustRequiredException) {
            context.getString(R.string.mcp_trust_required_hint)
        } else {
            error?.message
        }

    fun getMcpServerTools(serverName: String?): List<McpToolDescriptor> {
        if (serverName.isNullOrBlank()) return emptyList()
        return mcpManager.getServerTools(serverName)
    }
}
