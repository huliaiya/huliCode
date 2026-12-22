package com.hulicode.feature.settings.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hulicode.feature.settings.data.repository.PushEmailSecurity
import com.hulicode.feature.settings.data.repository.PushNotificationConfig
import com.hulicode.feature.settings.data.repository.PushNotificationSettingsRepository
import com.hulicode.feature.settings.data.repository.PushWebhookType
import com.hulicode.feature.settings.domain.model.PushNotificationSender
import com.hulicode.feature.settings.domain.model.PushSendResult
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@HiltViewModel
class PushNotificationViewModel @Inject constructor(
    private val repository: PushNotificationSettingsRepository,
    private val dispatcher: PushNotificationSender
) : ViewModel() {

    sealed interface TestState {
        data object Idle : TestState
        data object Testing : TestState
        data class Success(val message: String) : TestState
        data class Error(val message: String) : TestState
    }

    val config: StateFlow<PushNotificationConfig> = repository.config.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        PushNotificationConfig()
    )

    private val _testState = MutableStateFlow<TestState>(TestState.Idle)
    val testState: StateFlow<TestState> = _testState.asStateFlow()

    private fun action(block: suspend () -> Unit) {
        viewModelScope.launch { runCatching { block() } }
    }

    fun setEnabled(enabled: Boolean) = action { repository.setEnabled(enabled) }
    fun setNotifyOnComplete(enabled: Boolean) = action { repository.setNotifyOnComplete(enabled) }
    fun setNotifyOnFailure(enabled: Boolean) = action { repository.setNotifyOnFailure(enabled) }
    fun setNotifyOnApproval(enabled: Boolean) = action { repository.setNotifyOnApproval(enabled) }
    fun setWebhookEnabled(enabled: Boolean) = action { repository.setWebhookEnabled(enabled) }
    fun setWebhookType(type: PushWebhookType) = action { repository.setWebhookType(type) }
    fun setWebhookUrl(url: String) = action { repository.setWebhookUrl(url) }
    fun setEmailEnabled(enabled: Boolean) = action { repository.setEmailEnabled(enabled) }
    fun setSmtpHost(host: String) = action { repository.setSmtpHost(host) }
    fun setSmtpPort(port: Int) = action { repository.setSmtpPort(port) }
    fun setSmtpUsername(username: String) = action { repository.setSmtpUsername(username) }
    fun setSmtpPassword(password: String) = action { repository.setSmtpPassword(password) }
    fun setSmtpFrom(from: String) = action { repository.setSmtpFrom(from) }
    fun setSmtpTo(to: String) = action { repository.setSmtpTo(to) }
    fun setSmtpSecurity(security: PushEmailSecurity) = action { repository.setSmtpSecurity(security) }

    fun cycleWebhookType() {
        val next = when (config.value.webhookType) {
            PushWebhookType.WECOM -> PushWebhookType.DINGTALK
            PushWebhookType.DINGTALK -> PushWebhookType.FEISHU
            PushWebhookType.FEISHU -> PushWebhookType.GENERIC
            PushWebhookType.GENERIC -> PushWebhookType.WECOM
        }
        setWebhookType(next)
    }

    fun cycleEmailSecurity() {
        val next = when (config.value.smtpSecurity) {
            PushEmailSecurity.SSL -> PushEmailSecurity.STARTTLS
            PushEmailSecurity.STARTTLS -> PushEmailSecurity.NONE
            PushEmailSecurity.NONE -> PushEmailSecurity.SSL
        }
        setSmtpSecurity(next)
    }

    fun sendTest() {
        if (_testState.value is TestState.Testing) return
        _testState.value = TestState.Testing
        viewModelScope.launch {
            val result = runCatching { dispatcher.sendTest() }.getOrElse {
                PushSendResult(false, it.message ?: "发送测试推送失败")
            }
            _testState.value = if (result.ok) {
                TestState.Success(result.message)
            } else {
                TestState.Error(result.message)
            }
        }
    }

    fun clearTestState() {
        _testState.value = TestState.Idle
    }
}
