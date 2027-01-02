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
import com.hulicode.core.ui.AppPrimaryButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import com.hulicode.core.ui.AppTextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import com.hulicode.core.ui.AppAlertDialog
import com.hulicode.core.ui.AppTextField
import com.hulicode.feature.agent.domain.memory.Memory
import com.hulicode.feature.agent.domain.memory.MemoryIssue
import com.hulicode.feature.agent.domain.memory.MemoryScope
import com.hulicode.feature.agent.presentation.memorymgmt.MemoryDraft
import com.hulicode.feature.agent.presentation.memorymgmt.MemoryDraftError
import com.hulicode.feature.agent.presentation.memorymgmt.MemoryManagementLogic
import com.hulicode.feature.agent.presentation.memorymgmt.MemoryTarget

/**
 * 记忆查看 / 新增 / 编辑底栏。[initial] 为 null 表示新增；
 * [restoredDraft] 为上次未保存草稿，打开时优先恢复并标注。
 * 输入变化实时回调 [onDraftChange] 保存草稿，旋转/关闭重开不丢；
 * 有未保存修改时关闭先询问保留还是丢弃草稿。
 * 问题文件（链接/超限/坏编码）正文未加载，禁止编辑保存，只能删除；
 * frontmatter 损坏可保存修复并明确警告丢弃无法解析的字段。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MemoryEditorSheet(
    target: MemoryTarget,
    initial: Memory?,
    existingNames: List<String>,
    restoredDraft: MemoryDraft?,
    onDismiss: () -> Unit,
    onSave: (MemoryDraft, (Boolean) -> Unit) -> Unit,
    onDraftChange: (MemoryDraft) -> Unit,
    onDiscardDraft: () -> Unit,
    onDelete: (() -> Unit)?,
    onDeleteDuplicates: (() -> Unit)?
) {
    val draftKey = target.draftKey(initial?.name)
    var name by rememberSaveable(draftKey) {
        mutableStateOf(restoredDraft?.name ?: initial?.name.orEmpty())
    }
    var description by rememberSaveable(draftKey) {
        mutableStateOf(restoredDraft?.description ?: initial?.description.orEmpty())
    }
    var content by rememberSaveable(draftKey) {
        mutableStateOf(restoredDraft?.content ?: initial?.content.orEmpty())
    }
    var error by remember { mutableStateOf<MemoryDraftError?>(null) }
    var saving by remember { mutableStateOf(false) }
    var showDiscardDialog by remember { mutableStateOf(false) }

    val blocked = initial?.isContentBlocked == true
    val dirty = name != initial?.name.orEmpty() ||
        description != initial?.description.orEmpty() ||
        content != initial?.content.orEmpty()

    fun currentDraft(): MemoryDraft = MemoryDraft(
        originalName = initial?.name,
        name = name,
        description = description,
        content = content,
        expectedRevision = restoredDraft?.expectedRevision
            ?: initial?.revision?.takeIf { it.isNotEmpty() },
        extraFrontmatter = restoredDraft?.extraFrontmatter
            ?: initial?.extraFrontmatter.orEmpty(),
        repairFrontmatter = restoredDraft?.repairFrontmatter
            ?: (initial?.issue == MemoryIssue.INVALID_FRONTMATTER)
    )

    // 草稿实时落 VM 缓存；与原文一致时清掉，避免恢复出「假草稿」。
    LaunchedEffect(name, description, content) {
        if (dirty && !blocked) onDraftChange(currentDraft()) else onDiscardDraft()
    }

    fun requestDismiss() {
        if (saving) return
        if (dirty && !blocked) showDiscardDialog = true else onDismiss()
    }

    val scopeLabel = when (target.scope) {
        MemoryScope.GLOBAL -> stringResource(R.string.memory_mgmt_global_title)
        MemoryScope.PROJECT -> stringResource(
            R.string.memory_mgmt_scope_session_detail,
            target.sessionTitle ?: stringResource(R.string.storage_untitled_session),
            target.backendName.orEmpty(),
            target.projectRoot.orEmpty()
        )
    }

    AdaptiveModalBottomSheet(onDismissRequest = { requestDismiss() }) {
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
                    if (initial == null) {
                        R.string.memory_mgmt_new_title
                    } else {
                        R.string.memory_mgmt_edit_title
                    }
                ),
                style = MaterialTheme.typography.titleLarge
            )
            Text(
                text = scopeLabel,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (restoredDraft != null && dirty) {
                Text(
                    text = stringResource(R.string.memory_mgmt_draft_restored),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (blocked) {
                Text(
                    text = stringResource(R.string.memory_mgmt_editor_blocked),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }
            if (initial?.issue == MemoryIssue.INVALID_FRONTMATTER) {
                Text(
                    text = stringResource(R.string.memory_mgmt_editor_repair_warning),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }
            if (!initial?.duplicateFileNames.isNullOrEmpty()) {
                Text(
                    text = stringResource(
                        R.string.memory_mgmt_editor_duplicate_warning,
                        initial.duplicateFileNames.joinToString("、")
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
                if (onDeleteDuplicates != null) {
                    AppTextButton(onClick = onDeleteDuplicates, enabled = !saving) {
                        Text(stringResource(R.string.memory_mgmt_delete_duplicates))
                    }
                }
            }
            AppTextField(
                value = name,
                onValueChange = { name = it; error = null },
                label = stringResource(R.string.memory_mgmt_field_name),
                placeholder = stringResource(R.string.memory_mgmt_field_name_hint),
                isError = error == MemoryDraftError.NAME_REQUIRED ||
                    error == MemoryDraftError.NAME_INVALID ||
                    error == MemoryDraftError.DUPLICATE_NAME
            )
            AppTextField(
                value = description,
                onValueChange = { description = it; error = null },
                label = stringResource(R.string.memory_mgmt_field_description),
                isError = error == MemoryDraftError.DESCRIPTION_REQUIRED ||
                    error == MemoryDraftError.DESCRIPTION_TOO_LONG
            )
            AppTextField(
                value = content,
                onValueChange = { content = it; error = null },
                label = stringResource(R.string.memory_mgmt_field_content),
                singleLine = false,
                modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp),
                isError = error == MemoryDraftError.CONTENT_REQUIRED ||
                    error == MemoryDraftError.CONTENT_TOO_LARGE
            )
            error?.let {
                Text(
                    text = stringResource(
                        when (it) {
                            MemoryDraftError.NAME_REQUIRED ->
                                R.string.memory_mgmt_error_name_required
                            MemoryDraftError.NAME_INVALID ->
                                R.string.memory_mgmt_error_name_invalid
                            MemoryDraftError.DESCRIPTION_REQUIRED ->
                                R.string.memory_mgmt_error_description_required
                            MemoryDraftError.DESCRIPTION_TOO_LONG ->
                                R.string.memory_mgmt_error_description_too_long
                            MemoryDraftError.CONTENT_REQUIRED ->
                                R.string.memory_mgmt_error_content_required
                            MemoryDraftError.CONTENT_TOO_LARGE ->
                                R.string.memory_mgmt_error_content_too_large
                            MemoryDraftError.DUPLICATE_NAME ->
                                R.string.memory_mgmt_error_duplicate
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
                    AppTextButton(onClick = onDelete, enabled = !saving) {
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
                    AppTextButton(onClick = { requestDismiss() }, enabled = !saving) {
                        Text(stringResource(R.string.common_cancel))
                    }
                    AppPrimaryButton(
                        onClick = {
                            val draft = currentDraft()
                            val validation =
                                MemoryManagementLogic.validate(draft, existingNames)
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
                        enabled = !saving && !blocked
                    ) {
                        Text(stringResource(R.string.common_save))
                    }
                }
            }
        }
    }

    if (showDiscardDialog) {
        AppAlertDialog(
            onDismissRequest = { showDiscardDialog = false },
            title = { Text(stringResource(R.string.memory_mgmt_discard_draft_title)) },
            text = { Text(stringResource(R.string.memory_mgmt_discard_draft_message)) },
            confirmButton = {
                AppTextButton(onClick = {
                    showDiscardDialog = false
                    onDismiss()
                }) {
                    Text(stringResource(R.string.memory_mgmt_keep_draft))
                }
            },
            dismissButton = {
                AppTextButton(onClick = {
                    showDiscardDialog = false
                    onDiscardDraft()
                    onDismiss()
                }) {
                    Text(
                        text = stringResource(R.string.memory_mgmt_discard_draft),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        )
    }
}
