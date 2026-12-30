package com.hulicode.feature.settings.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hulicode.feature.imbridge.domain.ChannelKind
import com.hulicode.feature.imbridge.domain.ImBridgeSnapshot
import com.hulicode.feature.imbridge.domain.ReplyMode
import com.hulicode.feature.imbridge.domain.SessionChoice
import com.hulicode.feature.imbridge.runtime.ImBridgeManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@HiltViewModel
class ImBridgeViewModel @Inject constructor(
    private val manager: ImBridgeManager
) : ViewModel() {
    val snapshot: StateFlow<ImBridgeSnapshot> = manager.snapshot

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _sessions = MutableStateFlow<List<SessionChoice>>(emptyList())
    val sessions: StateFlow<List<SessionChoice>> = _sessions.asStateFlow()

    init {
        viewModelScope.launch { manager.initialize() }
    }

    private fun action(block: suspend () -> Pair<Boolean, String>) {
        viewModelScope.launch {
            val result = runCatching { block() }.getOrElse { false to (it.message ?: "操作失败") }
            _message.value = result.second
        }
    }

    fun clearMessage() {
        _message.value = null
    }

    fun addAccount(kind: ChannelKind) = action { manager.addAccount(kind) }

    fun renameAccount(accountId: String, label: String) = action { manager.renameAccount(accountId, label) }

    fun removeAccount(accountId: String) = action { manager.removeAccount(accountId) }

    fun setEnabled(accountId: String, enabled: Boolean) = action { manager.setAccountEnabled(accountId, enabled) }

    fun connectAccount(accountId: String) = action { manager.connectAccount(accountId) }

    fun disconnectAccount(accountId: String) {
        viewModelScope.launch { manager.disconnectAccount(accountId) }
    }

    fun startLogin(accountId: String) = action { manager.startLogin(accountId) }

    fun cancelLogin(accountId: String) = manager.cancelLogin(accountId)

    /** 机主确认扫码凭据后才保存/覆盖/加白名单/启用。 */
    fun confirmQrLogin(accountId: String) = action { manager.confirmQrLogin(accountId) }

    /** 机主取消扫码确认：丢弃新凭据，旧配置不动。 */
    fun rejectQrLogin(accountId: String) = action { manager.rejectQrLogin(accountId) }

    fun logoutAccount(accountId: String) = action { manager.logoutAccount(accountId) }

    fun saveQqCredential(accountId: String, appId: String, appSecret: String) =
        action { manager.saveQqCredential(accountId, appId, appSecret) }

    fun saveWecomCredential(accountId: String, corpId: String, corpSecret: String, agentId: String, target: String, webhookUrl: String) =
        action { manager.saveWecomCredential(accountId, corpId, corpSecret, agentId, target, webhookUrl) }

    fun saveTelegramToken(accountId: String, token: String) =
        action { manager.saveTelegramToken(accountId, token) }

    fun saveDiscordToken(accountId: String, token: String) =
        action { manager.saveDiscordToken(accountId, token) }

    fun saveSlackTokens(accountId: String, appToken: String, botToken: String) =
        action { manager.saveSlackTokens(accountId, appToken, botToken) }
    fun saveDingTalk(accountId: String, clientId: String, clientSecret: String) =
        action { manager.saveDingTalk(accountId, clientId, clientSecret) }
    fun saveWecomBot(accountId: String, botId: String, secret: String) =
        action { manager.saveWecomBot(accountId, botId, secret) }
    fun saveMatrix(accountId: String, homeserver: String, user: String, password: String, token: String) =
        action { manager.saveMatrix(accountId, homeserver, user, password, token) }

    fun saveFeishu(accountId: String, appId: String, appSecret: String) =
        action { manager.saveFeishu(accountId, appId, appSecret) }

    fun saveWhatsApp(accountId: String, apiVersion: String, phoneNumberId: String, accessToken: String, templateName: String, templateLanguage: String) =
        action { manager.saveWhatsApp(accountId, apiVersion, phoneNumberId, accessToken, templateName, templateLanguage) }

    fun loadSessions() {
        viewModelScope.launch { _sessions.value = runCatching { manager.listSessionsForBinding() }.getOrDefault(emptyList()) }
    }

    fun bindSession(accountId: String, sessionId: String, sessionTitle: String) {
        action {
            val result = manager.bindAccountSession(accountId, sessionId, sessionTitle)
            if (result.first) loadSessions()
            result
        }
    }

    fun saveAllowList(allowAll: Boolean, qqUsersText: String, channelUsersText: String = "") {
        viewModelScope.launch {
            manager.saveAllowList(allowAll, qqUsersText, channelUsersText)
            _message.value = "已保存"
        }
    }

    fun setTypingHint(enabled: Boolean) {
        viewModelScope.launch { manager.setTypingHint(enabled) }
    }

    fun cycleReplyMode(kind: ChannelKind) {
        viewModelScope.launch {
            val current = when (kind) {
                ChannelKind.QQ -> snapshot.value.replyMode.qq
                ChannelKind.WEIXIN -> snapshot.value.replyMode.weixin
                ChannelKind.WECOM -> snapshot.value.replyMode.wecom
                ChannelKind.TELEGRAM -> snapshot.value.replyMode.telegram
                ChannelKind.DISCORD -> snapshot.value.replyMode.discord
                ChannelKind.SLACK -> snapshot.value.replyMode.slack
                ChannelKind.DINGTALK -> snapshot.value.replyMode.dingtalk
                ChannelKind.WECOMBOT -> snapshot.value.replyMode.wecombots
                ChannelKind.MATRIX -> snapshot.value.replyMode.matrix
                ChannelKind.FEISHU -> snapshot.value.replyMode.feishu
                ChannelKind.WHATSAPP -> snapshot.value.replyMode.whatsapp
            }
            val next = when (current) {
                ReplyMode.COMPLETE -> ReplyMode.STREAM
                ReplyMode.STREAM -> ReplyMode.SUMMARY
                ReplyMode.SUMMARY -> ReplyMode.COMPLETE
            }
            manager.setReplyMode(kind, next)
        }
    }
}
