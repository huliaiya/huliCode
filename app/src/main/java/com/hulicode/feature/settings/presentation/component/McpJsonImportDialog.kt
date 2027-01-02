package com.hulicode.feature.settings.presentation.component

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import com.hulicode.core.ui.AppTextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AppAlertDialog
import com.hulicode.core.ui.AppTextField
import com.hulicode.core.ui.dialogTextFieldColors
import com.hulicode.feature.agent.domain.mcp.McpImportParser

/** 粘贴 JSON / 配置提示词 / 远程地址 / 本地命令导入 MCP，解析后先预览再确认。 */
@Composable
internal fun McpJsonImportDialog(
    inProgress: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var text by remember { mutableStateOf("") }
    val preview = remember(text) {
        if (text.isBlank()) emptyList() else McpImportParser.parseText(text)
    }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(text = stringResource(R.string.mcp_json_import_title))
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Spacer(modifier = Modifier.height(Spacing.xs))
                AppTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = stringResource(R.string.mcp_json_import_hint),
                    singleLine = false,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp, max = 280.dp),
                    textStyle = MaterialTheme.typography.bodySmall,
                    colors = dialogTextFieldColors()
                )
                preview.forEach { server ->
                    Spacer(modifier = Modifier.height(Spacing.xs))
                    Text(
                        text = if (server.isStdio) {
                            stringResource(
                                R.string.mcp_import_preview_stdio,
                                server.name,
                                listOf(server.command.orEmpty()).plus(server.args).joinToString(" ")
                            )
                        } else {
                            stringResource(R.string.mcp_import_preview_remote, server.name, server.url.orEmpty())
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                error?.let { message ->
                    Spacer(modifier = Modifier.height(Spacing.xs))
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            AppTextButton(
                onClick = { onConfirm(text) },
                enabled = preview.isNotEmpty() && !inProgress
            ) {
                Text(stringResource(R.string.mcp_json_import_action))
            }
        },
        dismissButton = {
            AppTextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}
