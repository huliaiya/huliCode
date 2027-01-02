package com.hulicode.feature.settings.presentation.component

import android.graphics.Bitmap
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import com.hulicode.core.ui.AppTextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AppAlertDialog
import com.hulicode.core.ui.AppSwitch
import com.hulicode.core.ui.AppTextField
import com.hulicode.core.ui.LocalBottomBarClearance
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsGroupHeader
import com.hulicode.core.ui.SettingsRow
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import com.hulicode.core.ui.SecureOverlayWindowEffect
import com.hulicode.core.ui.dialogTextFieldColors
import com.hulicode.feature.imbridge.domain.AccountStatus
import com.hulicode.feature.imbridge.domain.AccountView
import com.hulicode.feature.imbridge.domain.AllowList
import com.hulicode.feature.imbridge.domain.ChannelAccount
import com.hulicode.feature.imbridge.domain.ChannelKind
import com.hulicode.feature.imbridge.domain.ImBridgeSnapshot
import com.hulicode.feature.imbridge.domain.PendingQrConfirmation
import com.hulicode.feature.imbridge.domain.ReplyMode
import com.hulicode.feature.imbridge.domain.SessionChoice
import com.hulicode.feature.settings.presentation.ImBridgeViewModel
import compose.icons.FeatherIcons
import compose.icons.feathericons.Bell
import compose.icons.feathericons.Key
import compose.icons.feathericons.Lock
import compose.icons.feathericons.MessageSquare
import compose.icons.feathericons.Briefcase
import compose.icons.feathericons.Grid
import compose.icons.feathericons.Slack
import compose.icons.feathericons.Play
import compose.icons.feathericons.Send
import compose.icons.feathericons.Shield
import compose.icons.feathericons.Smartphone
import compose.icons.feathericons.Zap
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Trash
import compose.icons.feathericons.LogOut
import compose.icons.feathericons.Edit
import androidx.compose.material3.Icon
import androidx.compose.ui.graphics.Color

@Composable
internal fun ImBridgeSection() {
    val viewModel: ImBridgeViewModel = hiltViewModel()
    val snapshot by viewModel.snapshot.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val sessions by viewModel.sessions.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var credentialAccount by remember { mutableStateOf<AccountView?>(null) }
    var wecomAccount by remember { mutableStateOf<AccountView?>(null) }
    var telegramAccount by remember { mutableStateOf<AccountView?>(null) }
    var discordAccount by remember { mutableStateOf<AccountView?>(null) }
    var slackAccount by remember { mutableStateOf<AccountView?>(null) }
    var dingTalkAccount by remember { mutableStateOf<AccountView?>(null) }
    var wecomBotAccount by remember { mutableStateOf<AccountView?>(null) }
    var matrixAccount by remember { mutableStateOf<AccountView?>(null) }
    var feishuAccount by remember { mutableStateOf<AccountView?>(null) }
    var whatsappAccount by remember { mutableStateOf<AccountView?>(null) }
    var renameAccount by remember { mutableStateOf<AccountView?>(null) }
    var showChannelPicker by remember { mutableStateOf(false) }
    var showReplyModes by remember { mutableStateOf(false) }
    var manageAccount by remember { mutableStateOf<AccountView?>(null) }
    var deleteAccount by remember { mutableStateOf<AccountView?>(null) }
    var sessionAccount by remember { mutableStateOf<AccountView?>(null) }
    var showAllowList by remember { mutableStateOf(false) }
    var qrAccountId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(message) {
        message?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.clearMessage()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl + LocalBottomBarClearance.current),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        if (snapshot.error.isNotBlank()) {
            SettingsGroup {
                SettingsRow(
                    icon = FeatherIcons.Shield,
                    title = stringResource(R.string.im_bridge_error_title),
                    subtitle = snapshot.error
                )
            }
        }
        SettingsGroupHeader(text = stringResource(R.string.im_bridge_accounts_title))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Plus,
                title = stringResource(R.string.im_bridge_add_account),
                subtitle = stringResource(R.string.im_bridge_add_account_hint),
                onClick = { showChannelPicker = true }
            )
        }
        if (snapshot.accounts.isEmpty()) {
            SettingsGroup {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(Spacing.lg),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.im_bridge_no_accounts),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            snapshot.accounts.forEach { item ->
                AccountCard(
                    item = item,
                    viewModel = viewModel,
                    onManage = { manageAccount = item }
                )
            }
        }
        SettingsGroupHeader(text = stringResource(R.string.im_bridge_general_title))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Shield,
                title = stringResource(R.string.im_bridge_allowlist_title),
                subtitle = allowListSummary(snapshot.allowList),
                onClick = { showAllowList = true }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.MessageSquare,
                title = stringResource(R.string.im_bridge_reply_modes_title),
                subtitle = stringResource(R.string.im_bridge_reply_modes_hint),
                onClick = { showReplyModes = true }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Zap,
                title = stringResource(R.string.im_bridge_typing_hint),
                trailing = {
                    AppSwitch(
                        checked = snapshot.typingHint,
                        onCheckedChange = { viewModel.setTypingHint(it) }
                    )
                }
            )
        }
        Text(
            text = stringResource(R.string.im_bridge_footer_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = Spacing.xs)
        )
    }

    slackAccount?.let { item ->
        SlackTokensDialog(
            account = item.account,
            onDismiss = { slackAccount = null },
            onSave = { app, bot ->
                viewModel.saveSlackTokens(item.account.id, app, bot)
                slackAccount = null
            }
        )
    }
    dingTalkAccount?.let { item ->
        DingTalkDialog(
            account = item.account,
            onDismiss = { dingTalkAccount = null },
            onSave = { id, secret ->
                viewModel.saveDingTalk(item.account.id, id, secret)
                dingTalkAccount = null
            }
        )
    }
    wecomBotAccount?.let { item ->
        WecomBotDialog(
            account = item.account,
            onDismiss = { wecomBotAccount = null },
            onSave = { id, secret ->
                viewModel.saveWecomBot(item.account.id, id, secret)
                wecomBotAccount = null
            }
        )
    }
    whatsappAccount?.let { item ->
        WhatsAppDialog(
            account = item.account,
            onDismiss = { whatsappAccount = null },
            onSave = { v, phone, token, tpl, lang ->
                viewModel.saveWhatsApp(item.account.id, v, phone, token, tpl, lang)
                whatsappAccount = null
            }
        )
    }
    feishuAccount?.let { item ->
        FeishuDialog(
            account = item.account,
            onDismiss = { feishuAccount = null },
            onSave = { id, secret ->
                viewModel.saveFeishu(item.account.id, id, secret)
                feishuAccount = null
            }
        )
    }
    matrixAccount?.let { item ->
        MatrixDialog(
            account = item.account,
            onDismiss = { matrixAccount = null },
            onSave = { hs, user, password, token ->
                viewModel.saveMatrix(item.account.id, hs, user, password, token)
                matrixAccount = null
            }
        )
    }
    discordAccount?.let { item ->
        DiscordTokenDialog(
            account = item.account,
            onDismiss = { discordAccount = null },
            onSave = { token ->
                viewModel.saveDiscordToken(item.account.id, token)
                discordAccount = null
            }
        )
    }
    telegramAccount?.let { item ->
        TelegramTokenDialog(
            account = item.account,
            onDismiss = { telegramAccount = null },
            onSave = { token ->
                viewModel.saveTelegramToken(item.account.id, token)
                telegramAccount = null
            }
        )
    }
    wecomAccount?.let { item ->
        WecomCredentialDialog(
            account = item.account,
            onDismiss = { wecomAccount = null },
            onSave = { corpId, secret, agentId, target, webhook ->
                viewModel.saveWecomCredential(item.account.id, corpId, secret, agentId, target, webhook)
                wecomAccount = null
            }
        )
    }
    credentialAccount?.let { item ->
        QqCredentialDialog(
            account = item.account,
            hasSecret = item.runtime.hasSecret,
            onDismiss = { credentialAccount = null },
            onSave = { appId, secret ->
                viewModel.saveQqCredential(item.account.id, appId, secret)
                credentialAccount = null
            }
        )
    }
    if (showChannelPicker) {
        ChannelPickerSheet(
            onDismiss = { showChannelPicker = false },
            onPick = { kind ->
                showChannelPicker = false
                viewModel.addAccount(kind)
            }
        )
    }
    if (showReplyModes) {
        ReplyModesSheet(
            snapshot = snapshot,
            onDismiss = { showReplyModes = false },
            onCycle = { viewModel.cycleReplyMode(it) }
        )
    }
    manageAccount?.let { item ->
        AccountManageSheet(
            item = item,
            onDismiss = { manageAccount = null },
            onEditCredential = {
                manageAccount = null
                when (item.account.kind) {
                    ChannelKind.WECOM -> wecomAccount = item
                    ChannelKind.TELEGRAM -> telegramAccount = item
                    ChannelKind.DISCORD -> discordAccount = item
                    ChannelKind.SLACK -> slackAccount = item
                    ChannelKind.DINGTALK -> dingTalkAccount = item
                    ChannelKind.WECOMBOT -> wecomBotAccount = item
                    ChannelKind.MATRIX -> matrixAccount = item
                    ChannelKind.FEISHU -> feishuAccount = item
                    ChannelKind.WHATSAPP -> whatsappAccount = item
                    else -> credentialAccount = item
                }
            },
            onPickSession = {
                manageAccount = null
                sessionAccount = item
                viewModel.loadSessions()
            },
            onLogin = {
                manageAccount = null
                viewModel.startLogin(item.account.id)
                qrAccountId = item.account.id
            },
            onConnect = {
                manageAccount = null
                viewModel.connectAccount(item.account.id)
            },
            onDisconnect = {
                manageAccount = null
                viewModel.disconnectAccount(item.account.id)
            },
            onLogout = {
                manageAccount = null
                viewModel.logoutAccount(item.account.id)
                viewModel.cancelLogin(item.account.id)
            },
            onRename = {
                manageAccount = null
                renameAccount = item
            },
            onDelete = {
                manageAccount = null
                deleteAccount = item
            }
        )
    }
    renameAccount?.let { item ->
        RenameAccountDialog(
            account = item.account,
            onDismiss = { renameAccount = null },
            onSave = { label ->
                viewModel.renameAccount(item.account.id, label)
                renameAccount = null
            }
        )
    }
    deleteAccount?.let { item ->
        AppAlertDialog(
            onDismissRequest = { deleteAccount = null },
            title = { Text(stringResource(R.string.im_bridge_confirm_delete_title)) },
            text = { Text(stringResource(R.string.im_bridge_confirm_delete_message, item.account.label)) },
            confirmButton = {
                AppTextButton(onClick = {
                    viewModel.removeAccount(item.account.id)
                    deleteAccount = null
                }) {
                    Text(stringResource(R.string.im_bridge_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                AppTextButton(onClick = { deleteAccount = null }) {
                    Text(stringResource(R.string.im_bridge_cancel))
                }
            }
        )
    }
    if (showAllowList) {
        AllowListDialog(
            allowList = snapshot.allowList,
            onDismiss = { showAllowList = false },
            onSave = { allowAll, users, channelUsers ->
                viewModel.saveAllowList(allowAll, users, channelUsers)
                showAllowList = false
            }
        )
    }
    sessionAccount?.let { item ->
        SessionPickerDialog(
            account = item.account,
            sessions = sessions,
            onDismiss = { sessionAccount = null },
            onPick = { session ->
                viewModel.bindSession(item.account.id, session.id, session.title)
                sessionAccount = null
            },
            onClear = {
                viewModel.bindSession(item.account.id, "", "")
                sessionAccount = null
            }
        )
    }
    val qrAccount = qrAccountId?.let { id -> snapshot.accounts.firstOrNull { it.account.id == id } }
    if (qrAccount != null) {
        QrLoginDialog(
            item = qrAccount,
            onCancel = { viewModel.cancelLogin(qrAccount.account.id) },
            onDismiss = { qrAccountId = null }
        )
    }
    // 扫码拿到凭据后必须机主确认才生效；确认框独立于扫码框，
    // 关掉扫码框也不会绕过确认，未确认凭据过期自动丢弃。
    snapshot.pendingQrConfirmation?.let { pending ->
        QrConfirmDialog(
            pending = pending,
            onConfirm = { viewModel.confirmQrLogin(pending.accountId) },
            onReject = { viewModel.rejectQrLogin(pending.accountId) }
        )
    }
}

@Composable
private fun qrPlatformLabel(kind: ChannelKind): String = stringResource(
    when (kind) {
        ChannelKind.QQ -> R.string.im_bridge_kind_qq
        ChannelKind.WEIXIN -> R.string.im_bridge_kind_weixin
        ChannelKind.WECOMBOT -> R.string.im_bridge_kind_wecombots
        ChannelKind.FEISHU -> R.string.im_bridge_kind_feishu
        else -> R.string.im_bridge_accounts_title
    }
)

/**
 * 扫码授权机主确认：显示平台、账号名、机器人 ID 与创建者 open_id
 * （均脱敏）、是否覆盖已有凭据、是否加入白名单并启用。
 * 确认前凭据不保存/不覆盖/不加白/不启用；取消丢弃新凭据。
 * 凭据相关弹层接禁止截屏保护。
 */
@Composable
private fun QrConfirmDialog(
    pending: PendingQrConfirmation,
    onConfirm: () -> Unit,
    onReject: () -> Unit
) {
    AppAlertDialog(
        onDismissRequest = onReject,
        title = { Text(stringResource(R.string.im_bridge_qr_confirm_title)) },
        text = {
            SecureOverlayWindowEffect()
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(
                    text = stringResource(
                        R.string.im_bridge_qr_confirm_platform,
                        qrPlatformLabel(pending.kind),
                        pending.accountLabel
                    ),
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = stringResource(R.string.im_bridge_qr_confirm_bot_id, pending.botIdMasked),
                    style = MaterialTheme.typography.bodyMedium
                )
                if (pending.ownerIdMasked.isNotBlank()) {
                    Text(
                        text = stringResource(
                            R.string.im_bridge_qr_confirm_owner_id,
                            pending.ownerIdMasked
                        ),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                if (pending.willOverwrite) {
                    Text(
                        text = stringResource(R.string.im_bridge_qr_confirm_overwrite),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Text(
                    text = stringResource(
                        when {
                            pending.willAllowList -> R.string.im_bridge_qr_confirm_allowlist
                            pending.kind == ChannelKind.WEIXIN ->
                                R.string.im_bridge_qr_confirm_weixin_owner
                            else -> R.string.im_bridge_qr_confirm_enable_only
                        }
                    ),
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = stringResource(R.string.im_bridge_qr_confirm_cancel_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            AppTextButton(onClick = onConfirm) {
                Text(stringResource(R.string.im_bridge_qr_confirm_action))
            }
        },
        dismissButton = {
            AppTextButton(onClick = onReject) {
                Text(stringResource(R.string.im_bridge_cancel))
            }
        }
    )
}

@Composable
private fun channelIcon(kind: ChannelKind) = when (kind) {
    ChannelKind.QQ -> FeatherIcons.MessageSquare
    ChannelKind.WEIXIN -> FeatherIcons.Smartphone
    ChannelKind.WECOM -> FeatherIcons.Bell
    ChannelKind.TELEGRAM -> FeatherIcons.Send
    ChannelKind.DISCORD -> FeatherIcons.Play
    ChannelKind.SLACK -> FeatherIcons.Slack
    ChannelKind.DINGTALK -> FeatherIcons.Briefcase
    ChannelKind.WECOMBOT -> FeatherIcons.MessageSquare
    ChannelKind.MATRIX -> FeatherIcons.Grid
    ChannelKind.FEISHU -> FeatherIcons.MessageSquare
    ChannelKind.WHATSAPP -> FeatherIcons.MessageSquare
}

@Composable
private fun statusDotColor(status: AccountStatus): Color = when (status) {
    AccountStatus.CONNECTED -> Color(0xFF34A853)
    AccountStatus.CONNECTING -> Color(0xFFFBBC05)
    AccountStatus.ERROR -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

/** 紧凑账号行：状态点 + 名称 + 单行副标题，点行弹出管理面板；开关保留就地。 */
@Composable
private fun AccountCard(
    item: AccountView,
    viewModel: ImBridgeViewModel,
    onManage: () -> Unit
) {
    val account = item.account
    val runtime = item.runtime
    SettingsGroup {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onManage)
                .padding(horizontal = Spacing.md, vertical = Spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = channelIcon(account.kind),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = account.label,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
                val errorLine = runtime.error.takeIf { it.isNotBlank() }
                Text(
                    text = errorLine
                        ?: (kindLabel(account.kind) + " · " + statusLabel(runtime.status)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
            }
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .background(statusDotColor(runtime.status), CircleShape)
            )
            AppSwitch(
                checked = account.enabled,
                onCheckedChange = { viewModel.setEnabled(account.id, it) }
            )
        }
    }
}

/** 统一的通道选择底部面板：11 种通道单列列表。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChannelPickerSheet(
    onDismiss: () -> Unit,
    onPick: (ChannelKind) -> Unit
) {
    AdaptiveModalBottomSheet(onDismissRequest = onDismiss) {
        // 11 行渠道小屏/横屏够不着底部，整列可滚。
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(bottom = Spacing.lg)
        ) {
            Text(
                text = stringResource(R.string.im_bridge_add_account),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
            )
            ChannelKind.entries.forEach { kind ->
                SettingsRow(
                    icon = channelIcon(kind),
                    title = kindLabel(kind),
                    subtitle = when (kind) {
                        ChannelKind.WECOM -> stringResource(R.string.im_bridge_wecom_outbound_only)
                        ChannelKind.WHATSAPP -> stringResource(R.string.im_bridge_whatsapp_outbound_only)
                        else -> null
                    },
                    onClick = { onPick(kind) }
                )
            }
        }
    }
}

/** 账号管理面板：连接/凭据/会话/登录/改名/登出/删除全部保留。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AccountManageSheet(
    item: AccountView,
    onDismiss: () -> Unit,
    onEditCredential: () -> Unit,
    onPickSession: () -> Unit,
    onLogin: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onLogout: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    val account = item.account
    val runtime = item.runtime
    AdaptiveModalBottomSheet(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.padding(bottom = Spacing.lg)) {
            Text(
                text = account.label,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
            )
            if (runtime.running || runtime.connected) {
                SettingsRow(
                    icon = FeatherIcons.Shield,
                    title = stringResource(R.string.im_bridge_disconnect),
                    onClick = onDisconnect
                )
            } else {
                SettingsRow(
                    icon = FeatherIcons.Play,
                    title = stringResource(R.string.im_bridge_connect),
                    onClick = onConnect
                )
            }
            when (account.kind) {
                ChannelKind.QQ -> SettingsRow(
                    icon = FeatherIcons.Key,
                    title = stringResource(R.string.im_bridge_qq_credentials),
                    onClick = onEditCredential
                )
                ChannelKind.WECOM -> SettingsRow(
                    icon = FeatherIcons.Key,
                    title = stringResource(R.string.im_bridge_wecom_config),
                    onClick = onEditCredential
                )
                ChannelKind.TELEGRAM -> SettingsRow(
                    icon = FeatherIcons.Key,
                    title = stringResource(R.string.im_bridge_telegram_config),
                    onClick = onEditCredential
                )
                ChannelKind.DISCORD -> SettingsRow(
                    icon = FeatherIcons.Key,
                    title = stringResource(R.string.im_bridge_discord_config),
                    onClick = onEditCredential
                )
                ChannelKind.SLACK -> SettingsRow(
                    icon = FeatherIcons.Key,
                    title = stringResource(R.string.im_bridge_slack_credentials),
                    onClick = onEditCredential
                )
                ChannelKind.DINGTALK -> SettingsRow(
                    icon = FeatherIcons.Key,
                    title = stringResource(R.string.im_bridge_dingtalk_credentials),
                    onClick = onEditCredential
                )
                ChannelKind.WECOMBOT -> SettingsRow(
                    icon = FeatherIcons.Key,
                    title = stringResource(R.string.im_bridge_wecombots_credentials),
                    onClick = onEditCredential
                )
                ChannelKind.MATRIX -> SettingsRow(
                    icon = FeatherIcons.Key,
                    title = stringResource(R.string.im_bridge_matrix_credentials),
                    onClick = onEditCredential
                )
                ChannelKind.FEISHU -> SettingsRow(
                    icon = FeatherIcons.Key,
                    title = stringResource(R.string.im_bridge_feishu_credentials),
                    onClick = onEditCredential
                )
                ChannelKind.WHATSAPP -> SettingsRow(
                    icon = FeatherIcons.Key,
                    title = stringResource(R.string.im_bridge_whatsapp_credentials),
                    onClick = onEditCredential
                )
                ChannelKind.WEIXIN -> SettingsRow(
                    icon = FeatherIcons.Smartphone,
                    title = stringResource(R.string.im_bridge_weixin_login_qr),
                    onClick = onLogin
                )
            }
            SettingsRow(
                icon = FeatherIcons.Lock,
                title = stringResource(R.string.im_bridge_fixed_session),
                subtitle = if (account.sessionId.isBlank()) {
                    stringResource(R.string.im_bridge_fixed_session_none)
                } else {
                    account.sessionTitle.ifBlank { account.sessionId }
                },
                onClick = onPickSession
            )
            if (account.kind == ChannelKind.QQ) {
                SettingsRow(
                    icon = FeatherIcons.Smartphone,
                    title = stringResource(R.string.im_bridge_qq_bind_qr),
                    subtitle = item.qqBind.message.takeIf { it.isNotBlank() },
                    onClick = onLogin
                )
            }
            if (account.kind == ChannelKind.WECOMBOT || account.kind == ChannelKind.FEISHU) {
                SettingsRow(
                    icon = FeatherIcons.Smartphone,
                    title = stringResource(
                        if (account.kind == ChannelKind.WECOMBOT) {
                            R.string.im_bridge_wecombots_create_qr
                        } else {
                            R.string.im_bridge_feishu_create_qr
                        }
                    ),
                    subtitle = item.botQr.message.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.im_bridge_bot_create_qr_hint),
                    onClick = onLogin
                )
            }
            SettingsRow(
                icon = FeatherIcons.Edit,
                title = stringResource(R.string.im_bridge_rename),
                onClick = onRename
            )
            SettingsRow(
                icon = FeatherIcons.LogOut,
                title = stringResource(R.string.im_bridge_logout),
                onClick = onLogout
            )
            SettingsRow(
                icon = FeatherIcons.Trash,
                title = stringResource(R.string.im_bridge_delete),
                onClick = onDelete
            )
        }
    }
}

/** 回复方式统一面板：每个已接入通道一行，点击循环切换。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReplyModesSheet(
    snapshot: ImBridgeSnapshot,
    onDismiss: () -> Unit,
    onCycle: (ChannelKind) -> Unit
) {
    AdaptiveModalBottomSheet(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.padding(bottom = Spacing.lg)) {
            Text(
                text = stringResource(R.string.im_bridge_reply_modes_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
            )
            ChannelKind.entries.forEach { kind ->
                SettingsRow(
                    icon = channelIcon(kind),
                    title = kindLabel(kind),
                    subtitle = replyModeLabel(snapshot.replyMode.forKind(kind)),
                    onClick = { onCycle(kind) }
                )
            }
        }
    }
}

/** ReplyMode 逐通道取值（snapshot.replyMode 是聚合对象）。 */
private fun com.hulicode.feature.imbridge.domain.ReplyModeConfig.forKind(kind: ChannelKind): ReplyMode = when (kind) {
    ChannelKind.QQ -> qq
    ChannelKind.WEIXIN -> weixin
    ChannelKind.WECOM -> wecom
    ChannelKind.TELEGRAM -> telegram
    ChannelKind.DISCORD -> discord
    ChannelKind.SLACK -> slack
    ChannelKind.DINGTALK -> dingtalk
    ChannelKind.WECOMBOT -> wecombots
    ChannelKind.MATRIX -> matrix
    ChannelKind.FEISHU -> feishu
    ChannelKind.WHATSAPP -> whatsapp
}

@Composable
private fun kindLabel(kind: ChannelKind): String = stringResource(when (kind) {
    ChannelKind.QQ -> R.string.im_bridge_kind_qq
    ChannelKind.WEIXIN -> R.string.im_bridge_kind_weixin
    ChannelKind.WECOM -> R.string.im_bridge_kind_wecom
    ChannelKind.TELEGRAM -> R.string.im_bridge_kind_telegram
    ChannelKind.DISCORD -> R.string.im_bridge_kind_discord
    ChannelKind.SLACK -> R.string.im_bridge_kind_slack
    ChannelKind.DINGTALK -> R.string.im_bridge_kind_dingtalk
    ChannelKind.WECOMBOT -> R.string.im_bridge_kind_wecombots
    ChannelKind.MATRIX -> R.string.im_bridge_kind_matrix
    ChannelKind.FEISHU -> R.string.im_bridge_kind_feishu
    ChannelKind.WHATSAPP -> R.string.im_bridge_kind_whatsapp
})

@Composable
private fun statusLabel(status: AccountStatus): String = stringResource(
    when (status) {
        AccountStatus.CONNECTED -> R.string.im_bridge_status_connected
        AccountStatus.CONNECTING -> R.string.im_bridge_status_connecting
        AccountStatus.ERROR -> R.string.im_bridge_status_error
        AccountStatus.DISCONNECTED -> R.string.im_bridge_status_disconnected
        AccountStatus.STOPPED -> R.string.im_bridge_status_stopped
        AccountStatus.IDLE -> R.string.im_bridge_status_idle
    }
)

@Composable
private fun replyModeLabel(mode: ReplyMode): String = stringResource(
    when (mode) {
        ReplyMode.COMPLETE -> R.string.im_bridge_reply_mode_complete
        ReplyMode.STREAM -> R.string.im_bridge_reply_mode_stream
        ReplyMode.SUMMARY -> R.string.im_bridge_reply_mode_summary
    }
)

@Composable
private fun allowListSummary(allowList: AllowList): String {
    val total = allowList.qqUsers.size + allowList.channelUsers.values.sumOf { it.size }
    return when {
        allowList.allowAll -> stringResource(R.string.im_bridge_allowlist_desc_allow_all)
        total == 0 -> stringResource(R.string.im_bridge_allowlist_desc_empty)
        else -> stringResource(R.string.im_bridge_allowlist_desc_custom, total)
    }
}

@Composable
private fun QqCredentialDialog(
    account: ChannelAccount,
    hasSecret: Boolean,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit
) {
    var appId by rememberSaveable(account.id) { mutableStateOf(account.externalId) }
    var secret by rememberSaveable(account.id) { mutableStateOf("") }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.im_bridge_qq_credentials)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                AppTextField(
                    value = appId,
                    onValueChange = { appId = it },
                    label = stringResource(R.string.im_bridge_app_id),
                    colors = dialogTextFieldColors()
                )
                AppTextField(
                    value = secret,
                    onValueChange = { secret = it },
                    label = stringResource(R.string.im_bridge_app_secret),
                    placeholder = stringResource(
                        if (hasSecret) R.string.im_bridge_secret_set else R.string.im_bridge_secret_missing
                    ),
                    colors = dialogTextFieldColors()
                )
            }
        },
        confirmButton = {
            AppTextButton(onClick = { onSave(appId, secret) }) {
                Text(stringResource(R.string.im_bridge_save))
            }
        },
        dismissButton = {
            AppTextButton(onClick = onDismiss) {
                Text(stringResource(R.string.im_bridge_cancel))
            }
        }
    )
}

@Composable
private fun RenameAccountDialog(
    account: ChannelAccount,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var label by rememberSaveable(account.id) { mutableStateOf(account.label) }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.im_bridge_rename_title)) },
        text = {
            AppTextField(
                value = label,
                onValueChange = { label = it },
                label = stringResource(R.string.im_bridge_account_name),
                colors = dialogTextFieldColors()
            )
        },
        confirmButton = {
            AppTextButton(onClick = { onSave(label) }) {
                Text(stringResource(R.string.im_bridge_save))
            }
        },
        dismissButton = {
            AppTextButton(onClick = onDismiss) {
                Text(stringResource(R.string.im_bridge_cancel))
            }
        }
    )
}

@Composable
private fun AllowListDialog(
    allowList: AllowList,
    onDismiss: () -> Unit,
    onSave: (Boolean, String, String) -> Unit
) {
    var allowAll by rememberSaveable { mutableStateOf(allowList.allowAll) }
    var users by rememberSaveable { mutableStateOf(allowList.qqUsers.joinToString("\n")) }
    var channelUsers by rememberSaveable {
        mutableStateOf(
            com.hulicode.feature.imbridge.domain.BridgeSenderPolicy
                .formatChannelUsers(allowList.channelUsers)
        )
    }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.im_bridge_allowlist_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.im_bridge_allow_all),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    AppSwitch(checked = allowAll, onCheckedChange = { allowAll = it })
                }
                if (allowAll) {
                    Text(
                        text = stringResource(R.string.im_bridge_allow_all_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                AppTextField(
                    value = users,
                    onValueChange = { users = it },
                    label = stringResource(R.string.im_bridge_qq_users_label),
                    singleLine = false,
                    maxLines = 5,
                    colors = dialogTextFieldColors()
                )
                AppTextField(
                    value = channelUsers,
                    onValueChange = { channelUsers = it },
                    label = stringResource(R.string.im_bridge_channel_users_label),
                    singleLine = false,
                    maxLines = 5,
                    colors = dialogTextFieldColors()
                )
                Text(
                    text = stringResource(R.string.im_bridge_allowlist_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            AppTextButton(onClick = { onSave(allowAll, users, channelUsers) }) {
                Text(stringResource(R.string.im_bridge_save))
            }
        },
        dismissButton = {
            AppTextButton(onClick = onDismiss) {
                Text(stringResource(R.string.im_bridge_cancel))
            }
        }
    )
}

@Composable
private fun SessionPickerDialog(
    account: ChannelAccount,
    sessions: List<SessionChoice>,
    onDismiss: () -> Unit,
    onPick: (SessionChoice) -> Unit,
    onClear: () -> Unit
) {
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.im_bridge_choose_session)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                if (sessions.isEmpty()) {
                    Text(
                        text = stringResource(R.string.im_bridge_no_sessions),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    SettingsGroup {
                        sessions.forEachIndexed { index, session ->
                            if (index > 0) SettingsDivider()
                            SettingsRow(
                                title = session.title,
                                subtitle = session.occupiedBy.takeIf { it.isNotBlank() }?.let {
                                    stringResource(R.string.im_bridge_fixed_session_occupied, it)
                                },
                                onClick = {
                                    if (session.occupiedBy.isBlank()) onPick(session)
                                }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (account.sessionId.isNotBlank()) {
                AppTextButton(onClick = onClear) {
                    Text(stringResource(R.string.im_bridge_clear_fixed_session))
                }
            }
        },
        dismissButton = {
            AppTextButton(onClick = onDismiss) {
                Text(stringResource(R.string.im_bridge_cancel))
            }
        }
    )
}

@Composable
private fun QrLoginDialog(
    item: AccountView,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    if (item.account.kind == ChannelKind.WECOM || item.account.kind == ChannelKind.TELEGRAM || item.account.kind == ChannelKind.DISCORD || item.account.kind == ChannelKind.SLACK || item.account.kind == ChannelKind.DINGTALK || item.account.kind == ChannelKind.MATRIX || item.account.kind == ChannelKind.WHATSAPP) return
    val flow = when (item.account.kind) {
        ChannelKind.QQ -> item.qqBind
        ChannelKind.WECOMBOT, ChannelKind.FEISHU -> item.botQr
        else -> item.weixinLogin
    }
    val title = stringResource(
        when (item.account.kind) {
            ChannelKind.QQ -> R.string.im_bridge_qq_bind_qr
            ChannelKind.WECOMBOT -> R.string.im_bridge_wecombots_create_qr
            ChannelKind.FEISHU -> R.string.im_bridge_feishu_create_qr
            else -> R.string.im_bridge_weixin_login_qr
        }
    )
    val bitmap = remember(flow.qrcode) {
        if (flow.qrcode.isNotBlank()) generateQrBitmap(flow.qrcode) else null
    }
    AppAlertDialog(
        onDismissRequest = { if (flow.active) onCancel() else onDismiss() },
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = null,
                        modifier = Modifier.size(240.dp)
                    )
                }
                Text(
                    text = flow.message.ifBlank { stringResource(R.string.im_bridge_login_waiting) },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = item.account.label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            AppTextButton(onClick = {
                if (flow.active) onCancel()
                onDismiss()
            }) {
                Text(stringResource(if (flow.active) R.string.im_bridge_cancel else R.string.im_bridge_close))
            }
        }
    )
}

private fun generateQrBitmap(content: String, size: Int = 720): androidx.compose.ui.graphics.ImageBitmap? =
    runCatching {
        val hints = mapOf(
            EncodeHintType.MARGIN to 1,
            EncodeHintType.CHARACTER_SET to "UTF-8"
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
        val pixels = IntArray(size * size)
        for (y in 0 until size) {
            val offset = y * size
            for (x in 0 until size) {
                pixels[offset + x] = if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
            }
        }
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, size, 0, 0, size, size)
        bitmap.asImageBitmap()
    }.getOrNull()

@Composable
private fun WecomCredentialDialog(
    account: ChannelAccount,
    onDismiss: () -> Unit,
    onSave: (String, String, String, String, String) -> Unit
) {
    var corpId by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var agentId by remember { mutableStateOf("") }
    var target by remember { mutableStateOf("@all") }
    var webhook by remember { mutableStateOf("") }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.im_bridge_wecom_credentials)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Text(
                    text = stringResource(R.string.im_bridge_wecom_outbound_only),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(value = corpId, onValueChange = { corpId = it }, label = { Text(stringResource(R.string.im_bridge_wecom_corp_id)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = secret, onValueChange = { secret = it }, label = { Text(stringResource(R.string.im_bridge_wecom_secret)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = agentId, onValueChange = { agentId = it }, label = { Text(stringResource(R.string.im_bridge_wecom_agent_id)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = target, onValueChange = { target = it }, label = { Text(stringResource(R.string.im_bridge_wecom_target)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = webhook, onValueChange = { webhook = it }, label = { Text(stringResource(R.string.im_bridge_wecom_webhook)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { AppTextButton(onClick = { onSave(corpId, secret, agentId, target, webhook) }) { Text(stringResource(R.string.im_bridge_save)) } },
        dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.im_bridge_cancel)) } }
    )
}

@Composable
private fun TelegramTokenDialog(
    account: ChannelAccount,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var token by remember { mutableStateOf("") }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.im_bridge_telegram_credentials)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Text(stringResource(R.string.im_bridge_telegram_token_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(value = token, onValueChange = { token = it }, label = { Text(stringResource(R.string.im_bridge_telegram_credentials)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { AppTextButton(onClick = { onSave(token) }) { Text(stringResource(R.string.im_bridge_save)) } },
        dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.im_bridge_cancel)) } }
    )
}

@Composable
private fun DiscordTokenDialog(
    account: ChannelAccount,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var token by remember { mutableStateOf("") }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.im_bridge_discord_credentials)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Text(stringResource(R.string.im_bridge_discord_token_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(value = token, onValueChange = { token = it }, label = { Text(stringResource(R.string.im_bridge_discord_credentials)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { AppTextButton(onClick = { onSave(token) }) { Text(stringResource(R.string.im_bridge_save)) } },
        dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.im_bridge_cancel)) } }
    )
}

@Composable
private fun SlackTokensDialog(
    account: ChannelAccount,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit
) {
    var app by remember { mutableStateOf("") }
    var bot by remember { mutableStateOf("") }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.im_bridge_slack_credentials)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            OutlinedTextField(value = app, onValueChange = { app = it }, label = { Text("App Token") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = bot, onValueChange = { bot = it }, label = { Text("Bot Token") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
        },
        confirmButton = { AppTextButton(onClick = { onSave(app, bot) }) { Text(stringResource(R.string.im_bridge_save)) } },
        dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.im_bridge_cancel)) } }
    )
}

@Composable
private fun DingTalkDialog(
    account: ChannelAccount,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit
) {
    var id by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.im_bridge_dingtalk_credentials)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            OutlinedTextField(value = id, onValueChange = { id = it }, label = { Text("ClientID") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = secret, onValueChange = { secret = it }, label = { Text("ClientSecret") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
        },
        confirmButton = { AppTextButton(onClick = { onSave(id, secret) }) { Text(stringResource(R.string.im_bridge_save)) } },
        dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.im_bridge_cancel)) } }
    )
}

@Composable
private fun WecomBotDialog(
    account: ChannelAccount,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit
) {
    var id by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.im_bridge_wecombots_credentials)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            OutlinedTextField(value = id, onValueChange = { id = it }, label = { Text("BotID") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = secret, onValueChange = { secret = it }, label = { Text("Secret") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
        },
        confirmButton = { AppTextButton(onClick = { onSave(id, secret) }) { Text(stringResource(R.string.im_bridge_save)) } },
        dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.im_bridge_cancel)) } }
    )
}

@Composable
private fun MatrixDialog(
    account: ChannelAccount,
    onDismiss: () -> Unit,
    onSave: (String, String, String, String) -> Unit
) {
    var hs by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.im_bridge_matrix_credentials)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            OutlinedTextField(value = hs, onValueChange = { hs = it }, label = { Text("homeserver") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = user, onValueChange = { user = it }, label = { Text(stringResource(R.string.common_username)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = password, onValueChange = { password = it }, label = { Text(stringResource(R.string.im_bridge_matrix_password)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = token, onValueChange = { token = it }, label = { Text(stringResource(R.string.im_bridge_matrix_token_optional)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
        },
        confirmButton = { AppTextButton(onClick = { onSave(hs, user, password, token) }) { Text(stringResource(R.string.im_bridge_save)) } },
        dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.im_bridge_cancel)) } }
    )
}

@Composable
private fun FeishuDialog(
    account: ChannelAccount,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit
) {
    var id by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.im_bridge_feishu_credentials)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            OutlinedTextField(value = id, onValueChange = { id = it }, label = { Text("AppID") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = secret, onValueChange = { secret = it }, label = { Text("AppSecret") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
        },
        confirmButton = { AppTextButton(onClick = { onSave(id, secret) }) { Text(stringResource(R.string.im_bridge_save)) } },
        dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.im_bridge_cancel)) } }
    )
}

@Composable
private fun WhatsAppDialog(
    account: ChannelAccount,
    onDismiss: () -> Unit,
    onSave: (String, String, String, String, String) -> Unit
) {
    var version by remember { mutableStateOf("v23.0") }
    var phone by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var tpl by remember { mutableStateOf("") }
    var lang by remember { mutableStateOf("en_US") }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.im_bridge_whatsapp_credentials)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Text(stringResource(R.string.im_bridge_whatsapp_outbound_only), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(value = version, onValueChange = { version = it }, label = { Text("API Version") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = phone, onValueChange = { phone = it }, label = { Text("Phone Number ID") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = token, onValueChange = { token = it }, label = { Text("Access Token") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = tpl, onValueChange = { tpl = it }, label = { Text(stringResource(R.string.im_bridge_whatsapp_template_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = lang, onValueChange = { lang = it }, label = { Text(stringResource(R.string.im_bridge_whatsapp_template_language)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { AppTextButton(onClick = { onSave(version, phone, token, tpl, lang) }) { Text(stringResource(R.string.im_bridge_save)) } },
        dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.im_bridge_cancel)) } }
    )
}
