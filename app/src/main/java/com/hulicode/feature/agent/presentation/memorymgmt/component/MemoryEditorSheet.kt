package com.hulicode.feature.agent.presentation.memorymgmt.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import com.hulicode.core.ui.AppTextField
import com.hulicode.feature.agent.domain.memory.Memory
import com.hulicode.feature.agent.domain.memory.MemoryScope
import com.hulicode.feature.agent.presentation.memorymgmt.MemoryDraft
import com.hulicode.feature.agent.presentation.memorymgmt.MemoryDraftError
import com.hulicode.feature.agent.presentation.memorymgmt.MemoryManagementLogic
import com.hulicode.feature.agent.presentation.memorymgmt.MemoryTarget

/**
 * 记忆查看 / 新增 / 编辑底栏。[initial] 为 null 表示新增；
 * 校验在本地先行（空字段、同作用域重名），通过后回调 [onSave] 落盘，成功才关闭。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MemoryEditorSheet(
    target: MemoryTarget,
    initial: Memory?,
    existingNames: List<String>,
    onDismiss: () -> Unit,
    onSave: (MemoryDraft, (Boolean) -> Unit) -> Unit,
    onDelete: (() -> Unit)?
) {
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var description by remember(initial) { mutableStateOf(initial?.description.orEmpty()) }
    var content by remember(initial) { mutableStateOf(initial?.content.orEmpty()) }
    var error by remember { mutableStateOf<MemoryDraftError?>(null) }
    var saving by remember { mutableStateOf(false) }

    val scopeLabel = when (target.scope) {
        MemoryScope.GLOBAL -> stringResource(R.string.memory_mgmt_global_title)
        MemoryScope.PROJECT -> stringResource(
            R.string.memory_mgmt_scope_session,
            target.sessionTitle ?: stringResource(R.string.storage_untitled_session)
        )
    }

    AdaptiveModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            Text(
                text = stringResource(
                    if (initial == null) R.string.memory_mgmt_new_title else R.string.memory_mgmt_edit_title
                ),
                style = MaterialTheme.typography.titleLarge
            )
            Text(
                text = scopeLabel,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            AppTextField(
                value = name,
                onValueChange = { name = it; error = null },
                label = stringResource(R.string.memory_mgmt_field_name),
                placeholder = stringResource(R.string.memory_mgmt_field_name_hint),
                isError = error == MemoryDraftError.NAME_REQUIRED || error == MemoryDraftError.DUPLICATE_NAME
            )
            AppTextField(
                value = description,
                onValueChange = { description = it; error = null },
                label = stringResource(R.string.memory_mgmt_field_description),
                isError = error == MemoryDraftError.DESCRIPTION_REQUIRED
            )
            AppTextField(
                value = content,
                onValueChange = { content = it; error = null },
                label = stringResource(R.string.memory_mgmt_field_content),
                singleLine = false,
                modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp),
                isError = error == MemoryDraftError.CONTENT_REQUIRED
            )
            error?.let {
                Text(
                    text = stringResource(
                        when (it) {
                            MemoryDraftError.NAME_REQUIRED -> R.string.memory_mgmt_error_name_required
                            MemoryDraftError.DESCRIPTION_REQUIRED -> R.string.memory_mgmt_error_description_required
                            MemoryDraftError.CONTENT_REQUIRED -> R.string.memory_mgmt_error_content_required
                            MemoryDraftError.DUPLICATE_NAME -> R.string.memory_mgmt_error_duplicate
                        }
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                if (onDelete != null) {
                    TextButton(onClick = onDelete, enabled = !saving) {
                        Text(
                            text = stringResource(R.string.common_delete),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss, enabled = !saving) {
                        Text(stringResource(R.string.common_cancel))
                    }
                    Button(
                        onClick = {
                            val draft = MemoryDraft(initial?.name, name, description, content)
                            val validation = MemoryManagementLogic.validate(draft, existingNames)
                            if (validation != null) {
                                error = validation
                            } else {
                                saving = true
                                onSave(draft) { ok ->
                                    saving = false
                                    if (ok) onDismiss()
                                }
                            }
                        },
                        enabled = !saving
                    ) {
                        Text(stringResource(R.string.common_save))
                    }
                }
            }
        }
    }
}
