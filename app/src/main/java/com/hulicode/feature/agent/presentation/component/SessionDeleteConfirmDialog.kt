package com.hulicode.feature.agent.presentation.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.hulicode.R
import com.hulicode.core.ui.AppSwitch
import com.hulicode.feature.agent.domain.model.ChatSession

/** 删除会话的最终确认：若包含会话专属仓库，询问是否同时删除仓库目录（默认不删，只解除绑定）。 */
@Composable
internal fun SessionDeleteFinalConfirmDialog(
    sessions: List<ChatSession>,
    onConfirm: (deleteRepo: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val ownedRepos = sessions.filter {
        it.parentId == null && it.repoOwnerSessionId == it.id && !it.repoPath.isNullOrBlank()
    }
    val single = sessions.singleOrNull()
    val message = when {
        single != null && ownedRepos.isNotEmpty() -> stringResource(
            R.string.chat_delete_repo_final_message,
            single.title,
            single.repoPath.orEmpty()
        )
        single != null -> stringResource(R.string.chat_delete_final_message, single.title)
        ownedRepos.isNotEmpty() -> stringResource(R.string.chat_delete_batch_repo_final_message, ownedRepos.size)
        else -> stringResource(R.string.chat_batch_delete_confirm, sessions.size)
    }
    var deleteRepo by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chat_delete_final_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(com.hulicode.core.theme.Spacing.sm)) {
                Text(message)
                if (ownedRepos.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.chat_delete_repo_toggle),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        AppSwitch(checked = deleteRepo, onCheckedChange = { deleteRepo = it })
                    }
                    Text(
                        text = stringResource(R.string.chat_delete_repo_keep_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(deleteRepo) }) {
                Text(stringResource(R.string.chat_delete_final_action), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}
