package com.hulicode.feature.settings.data.repository

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import com.hulicode.core.datastore.preferencesCorruptionHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.screenCaptureDataStore by preferencesDataStore(
    name = "screen_capture_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/**
 * 持久化「禁止截屏录屏」开关。**默认开启**：未设置过时一律视为禁止，
 * 只有用户在设置里手动关闭后才允许截屏 / 录屏拍到 App 内容。
 *
 * 开启时各窗口持有者监听 [blockedFlow] 给窗口加
 * [android.view.WindowManager.LayoutParams.FLAG_SECURE]（主窗口、插件浮层、
 * 小狐狸悬浮窗），关闭时立即清除、不用重启 App 或重开浮层。
 *
 * 另维护一份 SharedPreferences 同步镜像：冷启动首帧前、独立子进程的崩溃页
 * 都要在 DataStore 异步读出前就决定窗口标志，不能先露一帧再遮。
 * DataStore 用法与 [ScreenOnSettingsRepository] 一致。
 */
@Singleton
class ScreenCaptureSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {

    /** 当前持久化的开关流；未设置时回退到 true（默认禁止截屏录屏）。 */
    val blockedFlow: Flow<Boolean> = context.screenCaptureDataStore.data.map { it[BLOCKED_KEY] ?: true }

    /** 写入开关：先落同步镜像（冷启动 / 崩溃页立即可读），再写 DataStore 触发各窗口即时增删标志。 */
    suspend fun setBlocked(blocked: Boolean) {
        context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(SYNC_KEY, blocked).apply()
        context.screenCaptureDataStore.edit { it[BLOCKED_KEY] = blocked }
    }

    /** 备份快照：当前是否禁止截屏录屏。 */
    suspend fun snapshot(): Boolean = blockedFlow.first()

    /** 从备份还原禁止截屏录屏开关。 */
    suspend fun restore(blocked: Boolean) = setBlocked(blocked)

    companion object {
        private val BLOCKED_KEY = booleanPreferencesKey("screen_capture_blocked")
        private const val SYNC_PREFS = "screen_capture_prefs_sync"
        private const val SYNC_KEY = "screen_capture_blocked"

        /**
         * 同步读取当前是否禁止截屏录屏（默认 true），供首帧前与独立子进程使用；
         * 正式状态以 [blockedFlow] 为准，镜像只在写入时同步更新。
         */
        fun isBlockedSync(context: Context): Boolean =
            context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
                .getBoolean(SYNC_KEY, true)
    }
}
