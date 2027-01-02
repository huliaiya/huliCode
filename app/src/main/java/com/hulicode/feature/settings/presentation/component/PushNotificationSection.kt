package com.hulicode.feature.settings.presentation.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import com.hulicode.core.ui.AppPrimaryButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AppSwitch
import com.hulicode.core.ui.AppTextField
import com.hulicode.core.ui.LocalBottomBarClearance
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsGroupHeader
import com.hulicode.core.ui.SettingsRow
import com.hulicode.feature.settings.data.repository.PushEmailSecurity
import com.hulicode.feature.settings.data.repository.PushWebhookType
import com.hulicode.feature.settings.presentation.PushNotificationViewModel
import compose.icons.FeatherIcons
import compose.icons.feathericons.Eye
import compose.icons.feathericons.EyeOff

@Composable
internal fun PushNotificationSection() {
    val viewModel: PushNotificationViewModel = hiltViewModel()
    val config by viewModel.config.collectAsStateWithLifecycle()
    val testState by viewModel.testState.collectAsStateWithLifecycle()
    var passwordVisible by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl + LocalBottomBarClearance.current),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_push_enable),
                subtitle = stringResource(R.string.settings_push_enable_desc),
                trailing = {
                    AppSwitch(
                        checked = config.enabled,
                        onCheckedChange = viewModel::setEnabled
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_push_events_title))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_push_on_complete),
                subtitle = stringResource(R.string.settings_push_on_complete_desc),
                trailing = {
                    AppSwitch(
                        checked = config.notifyOnComplete,
                        onCheckedChange = viewModel::setNotifyOnComplete
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_push_on_failure),
                subtitle = stringResource(R.string.settings_push_on_failure_desc),
                trailing = {
                    AppSwitch(
                        checked = config.notifyOnFailure,
                        onCheckedChange = viewModel::setNotifyOnFailure
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_push_on_approval),
                subtitle = stringResource(R.string.settings_push_on_approval_desc),
                trailing = {
                    AppSwitch(
                        checked = config.notifyOnApproval,
                        onCheckedChange = viewModel::setNotifyOnApproval
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_push_webhook_title))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_push_webhook_enable),
                subtitle = stringResource(R.string.settings_push_webhook_enable_desc),
                trailing = {
                    AppSwitch(
                        checked = config.webhookEnabled,
                        onCheckedChange = viewModel::setWebhookEnabled
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_push_webhook_type),
                onClick = viewModel::cycleWebhookType,
                trailing = {
                    Text(
                        text = webhookTypeLabel(config.webhookType),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            Column(modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md)) {
                AppTextField(
                    value = config.webhookUrl,
                    onValueChange = viewModel::setWebhookUrl,
                    label = stringResource(R.string.settings_push_webhook_url),
                    placeholder = stringResource(R.string.settings_push_webhook_url_hint),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = stringResource(R.string.settings_push_webhook_url_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = Spacing.xs)
                )
            }
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_push_email_title))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_push_email_enable),
                subtitle = stringResource(R.string.settings_push_email_enable_desc),
                trailing = {
                    AppSwitch(
                        checked = config.emailEnabled,
                        onCheckedChange = viewModel::setEmailEnabled
                    )
                }
            )
            Column(modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md)) {
                AppTextField(
                    value = config.smtpHost,
                    onValueChange = viewModel::setSmtpHost,
                    label = stringResource(R.string.settings_push_smtp_host),
                    placeholder = stringResource(R.string.settings_push_smtp_host_hint),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(Spacing.sm))
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    AppTextField(
                        value = if (config.smtpPort == 0) "" else config.smtpPort.toString(),
                        onValueChange = { text ->
                            viewModel.setSmtpPort(text.filter { it.isDigit() }.take(5).toIntOrNull() ?: 0)
                        },
                        label = stringResource(R.string.settings_push_smtp_port),
                        placeholder = "465",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    AppTextField(
                        value = config.smtpUsername,
                        onValueChange = viewModel::setSmtpUsername,
                        label = stringResource(R.string.settings_push_smtp_username),
                        singleLine = true,
                        modifier = Modifier.weight(1.4f)
                    )
                }
                Spacer(Modifier.height(Spacing.sm))
                AppTextField(
                    value = config.smtpPassword,
                    onValueChange = viewModel::setSmtpPassword,
                    label = stringResource(R.string.settings_push_smtp_password),
                    visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                    trailingIcon = {
                        Icon(
                            imageVector = if (passwordVisible) FeatherIcons.Eye else FeatherIcons.EyeOff,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .size(20.dp)
                                .clickable { passwordVisible = !passwordVisible }
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(Spacing.sm))
                AppTextField(
                    value = config.smtpFrom,
                    onValueChange = viewModel::setSmtpFrom,
                    label = stringResource(R.string.settings_push_smtp_from),
                    placeholder = stringResource(R.string.settings_push_smtp_from_hint),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(Spacing.sm))
                AppTextField(
                    value = config.smtpTo,
                    onValueChange = viewModel::setSmtpTo,
                    label = stringResource(R.string.settings_push_smtp_to),
                    placeholder = stringResource(R.string.settings_push_smtp_to_hint),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_push_smtp_security),
                onClick = viewModel::cycleEmailSecurity,
                trailing = {
                    Text(
                        text = emailSecurityLabel(config.smtpSecurity),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            Text(
                text = stringResource(R.string.settings_push_smtp_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md)
            )
        }

        AppPrimaryButton(
            onClick = viewModel::sendTest,
            enabled = testState !is PushNotificationViewModel.TestState.Testing,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (testState is PushNotificationViewModel.TestState.Testing) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(Spacing.sm))
            }
            Text(
                text = stringResource(
                    if (testState is PushNotificationViewModel.TestState.Testing) {
                        R.string.settings_push_testing
                    } else {
                        R.string.settings_push_test
                    }
                )
            )
        }
        when (val state = testState) {
            is PushNotificationViewModel.TestState.Success -> Text(
                text = "✓ ${state.message}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary
            )
            is PushNotificationViewModel.TestState.Error -> Text(
                text = state.message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error
            )
            else -> {}
        }
    }
}

@Composable
private fun webhookTypeLabel(type: PushWebhookType): String = stringResource(
    when (type) {
        PushWebhookType.WECOM -> R.string.settings_push_webhook_type_wecom
        PushWebhookType.DINGTALK -> R.string.settings_push_webhook_type_dingtalk
        PushWebhookType.FEISHU -> R.string.settings_push_webhook_type_feishu
        PushWebhookType.GENERIC -> R.string.settings_push_webhook_type_generic
    }
)

@Composable
private fun emailSecurityLabel(security: PushEmailSecurity): String = stringResource(
    when (security) {
        PushEmailSecurity.SSL -> R.string.settings_push_smtp_security_ssl
        PushEmailSecurity.STARTTLS -> R.string.settings_push_smtp_security_starttls
        PushEmailSecurity.NONE -> R.string.settings_push_smtp_security_none
    }
)
