package com.hulicode.feature.agent.presentation.component

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.hulicode.R
import com.hulicode.feature.agent.domain.model.ChatSession

/** 删除会话的第二次确认：若包含会话专属仓库，明确提示仓库文件也会一并删除。 */
@Composable
internal fun SessionDeleteFinalConfirmDialog(
    sessions: List<ChatSession>,
    onConfirm: () -> Unit,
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
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chat_delete_final_title)) },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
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
