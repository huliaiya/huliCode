package com.hulicode.feature.credentials.presentation.component

import androidx.compose.material3.Text
import com.hulicode.core.ui.AppTextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.R
import com.hulicode.core.ui.AppAlertDialog
import com.hulicode.feature.credentials.data.CredentialRequestBridge
import com.hulicode.feature.credentials.data.GenericCredentialRequestManager
import com.hulicode.feature.credentials.domain.model.GenericCredential

/**
 * 全局凭据弹窗宿主：覆盖所有页面。
 * - Git 命令行缺凭据 → [CredentialPromptDialog]
 * - AI 请求添加通用凭据 → [GenericCredentialDialog]（用户填密钥，AI 不接触明文）
 * - AI 请求使用通用凭据 → 批准/拒绝弹窗（批准后注入环境变量）
 */
@Composable
fun GlobalCredentialDialogHost(
    bridge: CredentialRequestBridge,
    genericRequestManager: GenericCredentialRequestManager? = null
) {
    val request by bridge.request.collectAsStateWithLifecycle()
    request?.let { req ->
        val savedUsername = req.savedUsername
        if (savedUsername != null) {
            AppAlertDialog(
                onDismissRequest = { bridge.cancel(req.requestId) },
                title = { Text(stringResource(R.string.git_credential_approve_title)) },
                text = {
                    Text(
                        stringResource(
                            R.string.git_credential_approve_body,
                            if (req.port != null && req.port != 443) "${req.host}:${req.port}" else req.host,
                            savedUsername
                        )
                    )
                },
                confirmButton = {
                    AppTextButton(onClick = { bridge.approve(req.requestId) }) {
                        Text(stringResource(R.string.git_credential_approve))
                    }
                },
                dismissButton = {
                    AppTextButton(onClick = { bridge.cancel(req.requestId) }) {
                        Text(stringResource(R.string.generic_credential_reject))
                    }
                }
            )
        } else {
            CredentialPromptDialog(
                host = if (req.port != null && req.port != 443) "${req.host}:${req.port}" else req.host,
                onConfirm = { username, token ->
                    bridge.respond(req.requestId, req.host, username, token)
                },
                onDismiss = { bridge.cancel(req.requestId) }
            )
        }
    }

    val manager = genericRequestManager ?: return
    val addRequest by manager.addRequest.collectAsStateWithLifecycle()
    addRequest?.let { req ->
        GenericCredentialDialog(
            initial = GenericCredential(
                id = "",
                name = req.name,
                server = req.server,
                username = req.username,
                secret = "",
                note = req.note,
                type = req.type
            ),
            requestReason = req.reason,
            onConfirm = { credential -> manager.resolveAdd(req.requestId, credential) },
            onDismiss = { manager.resolveAdd(req.requestId, null) }
        )
    }

    val useRequest by manager.useRequest.collectAsStateWithLifecycle()
    useRequest?.let { req ->
        AppAlertDialog(
            onDismissRequest = { manager.resolveUse(req.requestId, false) },
            title = { Text(stringResource(R.string.generic_credential_use_title)) },
            text = {
                Text(
                    buildString {
                        append(stringResource(R.string.generic_credential_use_body, req.name, req.maskedSecret))
                        if (req.server.isNotBlank()) append("\n").append(req.server)
                        if (req.username.isNotBlank()) append("\n").append(req.username)
                        if (req.purpose.isNotBlank()) {
                            append("\n").append(stringResource(R.string.generic_credential_use_purpose, req.purpose))
                        }
                    }
                )
            },
            confirmButton = {
                AppTextButton(onClick = { manager.resolveUse(req.requestId, true) }) {
                    Text(stringResource(R.string.generic_credential_approve))
                }
            },
            dismissButton = {
                AppTextButton(onClick = { manager.resolveUse(req.requestId, false) }) {
                    Text(stringResource(R.string.generic_credential_reject))
                }
            }
        )
    }
}
