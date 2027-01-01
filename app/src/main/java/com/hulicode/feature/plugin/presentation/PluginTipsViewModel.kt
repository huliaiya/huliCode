package com.hulicode.feature.plugin.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.plugin.runtime.PluginTip
import com.hulicode.feature.plugin.runtime.PluginTipManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** 对话内插件提示的展示与动作分发。 */
@HiltViewModel
class PluginTipsViewModel @Inject constructor(
    private val tipManager: PluginTipManager
) : ViewModel() {

    val tips: StateFlow<List<PluginTip>> = tipManager.tips

    fun dismiss(tipId: String) {
        runCatching { tipManager.dismiss(tipId) }
            .onFailure { FileLogger.w("PluginTipsViewModel", "关闭插件提示失败: $tipId", it) }
    }

    fun invokeAction(tipId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                tipManager.invokeAction(tipId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                FileLogger.w("PluginTipsViewModel", "执行插件提示动作失败: $tipId", e)
            }
        }
    }
}
