package com.hulicode.feature.plugin.presentation

import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.shizuku.ShizukuManager
import com.hulicode.feature.agent.domain.shizuku.ShizukuState
import com.hulicode.feature.plugin.data.PluginBackupPermissionRepository
import com.hulicode.feature.plugin.data.PluginChatDisplayGrant
import com.hulicode.feature.plugin.data.PluginChatDisplayPermissionRepository
import com.hulicode.feature.plugin.data.PluginOverlayPermissionRepository
import com.hulicode.feature.plugin.data.PluginShizukuPermissionRepository
import com.hulicode.feature.plugin.data.matches
import com.hulicode.feature.plugin.domain.InstalledPlugin
import com.hulicode.feature.plugin.domain.PluginManager
import com.hulicode.feature.plugin.domain.declaresChatDisplayTransform
import com.hulicode.feature.plugin.overlay.PluginOverlayManager
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * 插件授权状态：Shizuku / 悬浮窗 / 备份事件 / 聊天显示转化四类授权的已授权插件集合与开关，
 * 以及安装、来源变化和卸载时对旧授权的撤销。
 *
 * 不持有协程作用域：授权集合的收集由 ViewModel 调用 [observe] 启动；界面开关经 [scope] 参数在调用方作用域执行，
 * 安装流程中的撤销以 suspend 函数交出，由调用方在自己的协程里顺序执行。
 */
class PluginGrantsState @Inject constructor(
    private val manager: PluginManager,
    private val shizukuPermissionRepository: PluginShizukuPermissionRepository,
    private val overlayPermissionRepository: PluginOverlayPermissionRepository,
    private val backupPermissionRepository: PluginBackupPermissionRepository,
    private val chatDisplayPermissionRepository: PluginChatDisplayPermissionRepository,
    private val overlayManager: PluginOverlayManager,
    private val shizukuManager: ShizukuManager
) {
    val shizukuState: StateFlow<ShizukuState> = shizukuManager.state

    private val _shizukuGrantedPluginIds = MutableStateFlow<Set<String>>(emptySet())

    /** 已授权的插件；停用/卸载后自动从集合中消失。 */
    val shizukuGrantedPluginIds: StateFlow<Set<String>> = _shizukuGrantedPluginIds.asStateFlow()

    private val _overlayGrantedPluginIds = MutableStateFlow<Set<String>>(emptySet())

    /** 已开启悬浮窗授权的插件；停用、卸载或撤销后自动从集合中消失。 */
    val overlayGrantedPluginIds: StateFlow<Set<String>> = _overlayGrantedPluginIds.asStateFlow()

    private val _backupGrantedPluginIds = MutableStateFlow<Set<String>>(emptySet())

    /** 已授权接收备份 / 还原事件的插件；停用、卸载或撤销后自动从集合中消失。 */
    val backupGrantedPluginIds: StateFlow<Set<String>> = _backupGrantedPluginIds.asStateFlow()

    private val _chatDisplayGrants = MutableStateFlow<Map<String, PluginChatDisplayGrant>>(emptyMap())

    /** 全部聊天显示转化授权，按插件 ID 独立保存；单个插件的启用/撤销互不影响。 */
    val chatDisplayGrants: StateFlow<Map<String, PluginChatDisplayGrant>> = _chatDisplayGrants.asStateFlow()

    private suspend fun guarded(label: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.e(TAG, "插件授权任务失败: $label", e)
        }
    }

    /** 启动四类授权集合的收集。 */
    fun observe(scope: CoroutineScope) {
        // 启动校验：授权与当前包摘要/代际不一致（换包残留、旧版无绑定）一律剪掉，
        // 不等使用者打开详情才发现旧授权还在。插件列表未加载完时不剪（避免误删）。
        scope.launch {
            combine(manager.plugins, shizukuPermissionRepository.grants) { plugins, grants ->
                try {
                    pruneMismatched(plugins, grants) { shizukuPermissionRepository.revoke(it) }
                    grantedPluginIds(plugins, grants) { it.content.shizuku != null }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    FileLogger.e(TAG, "同步 Shizuku 授权集合失败", e)
                    emptySet()
                }
            }.collect { _shizukuGrantedPluginIds.value = it }
        }
        scope.launch {
            combine(manager.plugins, overlayPermissionRepository.grants) { plugins, grants ->
                try {
                    pruneMismatched(plugins, grants) { overlayManager.revokePermissionAndClosePlugin(it) }
                    grantedPluginIds(plugins, grants) { it.content.overlay != null }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    FileLogger.e(TAG, "同步悬浮窗授权集合失败", e)
                    emptySet()
                }
            }.collect { _overlayGrantedPluginIds.value = it }
        }
        scope.launch {
            combine(manager.plugins, backupPermissionRepository.grants) { plugins, grants ->
                try {
                    pruneMismatched(plugins, grants) { backupPermissionRepository.revoke(it) }
                    grantedPluginIds(plugins, grants) { it.content.backup != null }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    FileLogger.e(TAG, "同步备份授权集合失败", e)
                    emptySet()
                }
            }.collect { _backupGrantedPluginIds.value = it }
        }
        scope.launch {
            chatDisplayPermissionRepository.grants.collect { _chatDisplayGrants.value = it }
        }
    }

    /** 插件级 Shizuku 授权；关闭后该插件无法再通过 Shizuku 执行命令。 */
    fun setShizukuGranted(plugin: InstalledPlugin, granted: Boolean, scope: CoroutineScope) {
        if (plugin.content.shizuku == null) return
        scope.launch(Dispatchers.IO) {
            guarded("setShizukuGranted") {
                if (granted) {
                    shizukuPermissionRepository.grant(plugin)
                } else {
                    shizukuPermissionRepository.revoke(plugin.id)
                }
            }
        }
    }

    /** 插件级悬浮窗授权；撤销时立即关闭该插件已经打开的窗口。 */
    fun setOverlayGranted(plugin: InstalledPlugin, granted: Boolean, scope: CoroutineScope) {
        if (plugin.content.overlay == null) return
        scope.launch(Dispatchers.IO) {
            guarded("setOverlayGranted") {
                if (granted) {
                    overlayPermissionRepository.grant(plugin)
                } else {
                    overlayManager.revokePermissionAndClosePlugin(plugin.id)
                }
            }
        }
    }

    /** 插件级备份事件授权；撤销后宿主不再向该插件下发备份与还原文件。 */
    fun setBackupGranted(plugin: InstalledPlugin, granted: Boolean, scope: CoroutineScope) {
        if (plugin.content.backup == null) return
        scope.launch(Dispatchers.IO) {
            guarded("setBackupGranted") {
                if (granted) {
                    backupPermissionRepository.grant(plugin)
                } else {
                    backupPermissionRepository.revoke(plugin.id)
                }
            }
        }
    }

    /** 聊天显示转化授权；按插件独立启用或撤销，可同时启用多个插件。 */
    fun setChatDisplayGranted(plugin: InstalledPlugin, granted: Boolean, scope: CoroutineScope) {
        if (!plugin.declaresChatDisplayTransform()) return
        scope.launch(Dispatchers.IO) {
            guarded("setChatDisplayGranted") {
                if (granted) {
                    chatDisplayPermissionRepository.select(plugin)
                } else {
                    chatDisplayPermissionRepository.revoke(plugin.id)
                }
            }
        }
    }

    /** 同 ID 安装 / 升级 / 重装都会换安装代际，该插件的旧聊天显示授权不能自动恢复。 */
    suspend fun revokeChatDisplayIfGranted(pluginId: String) {
        if (chatDisplayPermissionRepository.current().containsKey(pluginId)) {
            chatDisplayPermissionRepository.revoke(pluginId)
        }
    }

    /** 安装来源变化后不沿用旧包拿到的高危授权。 */
    suspend fun revokeHighRisk(pluginId: String) {
        shizukuPermissionRepository.revoke(pluginId)
        overlayManager.revokePermissionAndClosePlugin(pluginId)
    }

    /** 插件卸载或同 ID 替换换包前撤销它的全部授权（先清后落盘；授权另绑包摘要兜底）。 */
    suspend fun revokeAll(pluginId: String) {
        revokeHighRisk(pluginId)
        backupPermissionRepository.revoke(pluginId)
        chatDisplayPermissionRepository.revoke(pluginId)
    }

    private fun grantedPluginIds(
        plugins: List<InstalledPlugin>,
        grants: Map<String, *>,
        declares: (InstalledPlugin) -> Boolean
    ): Set<String> = plugins
        .filter { plugin ->
            plugin.isActive && declares(plugin) && grantMatches(grants[plugin.id], plugin)
        }
        .map { it.id }
        .toSet()

    private fun grantMatches(grant: Any?, plugin: InstalledPlugin): Boolean = when (grant) {
        is com.hulicode.feature.plugin.data.PluginShizukuGrant -> grant.matches(plugin)
        is com.hulicode.feature.plugin.data.PluginOverlayGrant -> grant.matches(plugin)
        is com.hulicode.feature.plugin.data.PluginBackupGrant -> grant.matches(plugin)
        else -> false
    }

    /** 已加载的插件若授权摘要/代际不匹配则撤销；未安装插件的残留授权同样撤销。 */
    private suspend fun pruneMismatched(
        plugins: List<InstalledPlugin>,
        grants: Map<String, *>,
        revoke: suspend (String) -> Unit
    ) {
        if (!manager.isLoaded.value) return
        val byId = plugins.associateBy { it.id }
        grants.keys.forEach { pluginId ->
            guarded("pruneMismatched:$pluginId") {
                val plugin = byId[pluginId]
                if (plugin == null || !grantMatches(grants[pluginId], plugin)) {
                    revoke(pluginId)
                }
            }
        }
    }

    private companion object {
        const val TAG = "PluginGrantsState"
    }
}
