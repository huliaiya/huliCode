package com.hulicode.feature.settings.data.repository

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import com.hulicode.core.datastore.preferencesCorruptionHandler
import com.hulicode.feature.agent.domain.preferences.ToolSafetyPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.toolSafetyDataStore by preferencesDataStore(
    name = "tool_safety_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/**
 * 持久化「禁用安全拦截」开关，默认关闭。
 *
 * AUTO（自动）本身不做命令启发式拦截，普通操作直接放行，仅真正高危
 * 破坏性操作与强确认面（凭据/敏感配置/宿主操控/全局记忆）弹一次确认。
 * 开启后：BUILD 模式普通操作同样直接放行、高危操作弹一次确认；
 * AUTO 模式连高危确认与宿主操控（Shizuku/Root/PhoneControl）确认也取消。
 * 显式 deny 规则、凭据/敏感配置强确认、全局记忆确认不受影响；
 * PLAN 模式仍为硬拦截。判定见 ToolPermissionPolicyEngine.evaluate。
 */
@Singleton
class ToolSafetySettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) : ToolSafetyPreferences {
    private companion object {
        val DISABLED_KEY = booleanPreferencesKey("disable_safety_interception")
    }

    /** 当前开关流；未设置时回退到 false（默认保留安全拦截）。 */
    val disableSafetyInterceptionFlow: Flow<Boolean> =
        context.toolSafetyDataStore.data.map { it[DISABLED_KEY] ?: false }

    @Volatile
    private var cachedDisabled: Boolean? = null

    suspend fun setDisableSafetyInterception(disabled: Boolean) {
        context.toolSafetyDataStore.edit { it[DISABLED_KEY] = disabled }
        cachedDisabled = disabled
    }

    /** 读取当前值（权限评估时用）；写路径只有本仓库，首次读取后内存缓存。 */
    override suspend fun isSafetyInterceptionDisabled(): Boolean {
        cachedDisabled?.let { return it }
        return disableSafetyInterceptionFlow.first().also { cachedDisabled = it }
    }
}