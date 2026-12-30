package com.hulicode.feature.credentials.presentation.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AppTextField
import com.hulicode.core.ui.SecureOverlayWindowEffect
import com.hulicode.core.ui.dialogTextFieldColors
import com.hulicode.feature.credentials.domain.model.GenericCredential
import com.hulicode.feature.credentials.domain.model.GenericCredentialType
import compose.icons.FeatherIcons
import compose.icons.feathericons.Eye
import compose.icons.feathericons.EyeOff
import java.util.UUID

@Composable
fun genericCredentialTypeLabel(type: GenericCredentialType): String = stringResource(
    when (type) {
        GenericCredentialType.PASSWORD -> R.string.generic_credential_type_password
        GenericCredentialType.TOKEN -> R.string.generic_credential_type_token
        GenericCredentialType.API_KEY -> R.string.generic_credential_type_api_key
        GenericCredentialType.SSH_KEY -> R.string.generic_credential_type_ssh_key
        GenericCredentialType.OTHER -> R.string.generic_credential_type_other
    }
)

/**
 * 通用凭据添加/编辑/请求填写表单：名称、服务器地址、用户名（可选）、密码/密钥、备注、类型。
 * [initial] 非空为编辑；[requestReason] 非空为 AI 请求添加（标题与原因提示不同）。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun GenericCredentialDialog(
    initial: GenericCredential?,
    requestReason: String? = null,
    onConfirm: (GenericCredential) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember(initial?.id) { mutableStateOf(initial?.name.orEmpty()) }
    var server by remember(initial?.id) { mutableStateOf(initial?.server.orEmpty()) }
    var username by remember(initial?.id) { mutableStateOf(initial?.username.orEmpty()) }
    var secret by remember(initial?.id) { mutableStateOf(initial?.secret.orEmpty()) }
    var note by remember(initial?.id) { mutableStateOf(initial?.note.orEmpty()) }
    var type by remember(initial?.id) { mutableStateOf(initial?.type ?: GenericCredentialType.PASSWORD) }
    var secretVisible by remember { mutableStateOf(false) }
    val canSave = GenericCredential.validate(name, secret) == null

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    when {
                        requestReason != null -> R.string.generic_credential_request_title
                        initial != null -> R.string.generic_credential_edit
                        else -> R.string.generic_credential_add
                    }
                )
            )
        },
        text = {
            // AlertDialog 独立窗口不继承主窗口 FLAG_SECURE：凭据明文必须跟随开关。
            SecureOverlayWindowEffect()
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.md)
            ) {
                if (!requestReason.isNullOrBlank()) {
                    Text(
                        text = stringResource(R.string.generic_credential_request_reason, requestReason),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                AppTextField(
                    value = name, onValueChange = { name = it },
                    label = stringResource(R.string.generic_credential_name),
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    colors = dialogTextFieldColors()
                )
                AppTextField(
                    value = server, onValueChange = { server = it },
                    label = stringResource(R.string.generic_credential_server),
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    colors = dialogTextFieldColors()
                )
                AppTextField(
                    value = username, onValueChange = { username = it },
                    label = stringResource(R.string.generic_credential_username_optional),
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    colors = dialogTextFieldColors()
                )
                AppTextField(
                    value = secret, onValueChange = { secret = it },
                    label = stringResource(R.string.generic_credential_secret),
                    singleLine = type != GenericCredentialType.SSH_KEY,
                    visualTransformation = if (secretVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(onClick = { secretVisible = !secretVisible }) {
                            Icon(
                                if (secretVisible) FeatherIcons.EyeOff else FeatherIcons.Eye,
                                contentDescription = stringResource(
                                    if (secretVisible) R.string.common_hide else R.string.common_show
                                )
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = dialogTextFieldColors()
                )
                Text(
                    text = stringResource(R.string.generic_credential_type),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    GenericCredentialType.entries.forEach { candidate ->
                        FilterChip(
                            selected = type == candidate,
                            onClick = { type = candidate },
                            label = { Text(genericCredentialTypeLabel(candidate)) }
                        )
                    }
                }
                AppTextField(
                    value = note, onValueChange = { note = it },
                    label = stringResource(R.string.generic_credential_note),
                    singleLine = false, modifier = Modifier.fillMaxWidth(),
                    colors = dialogTextFieldColors()
                )
                Text(
                    text = stringResource(R.string.generic_credential_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = canSave,
                onClick = {
                    onConfirm(
                        GenericCredential(
                            id = initial?.id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
                            name = name.trim(),
                            server = server.trim(),
                            username = username.trim(),
                            secret = secret,
                            note = note.trim(),
                            type = type,
                            createdAt = initial?.createdAt ?: System.currentTimeMillis()
                        )
                    )
                }
            ) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}
