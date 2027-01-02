package com.hulicode.feature.agent.presentation.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import com.hulicode.core.ui.AppTextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.hulicode.R
import com.hulicode.core.ui.AppAlertDialog
import com.hulicode.core.ui.AppSwitch
import com.hulicode.feature.agent.domain.model.ChatSession

/** 删除会话的最终确认：默认级联删除本会话产物与专属仓库，可关闭只删会话。 */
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
    var deleteRepo by remember { mutableStateOf(true) }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chat_delete_final_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(com.hulicode.core.theme.Spacing.sm)) {
                Text(message)
                sessions.take(5).forEach { Text("• " + it.title, style = MaterialTheme.typography.bodySmall) }
                ownedRepos.forEach { session ->
                    Text(session.repoPath.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val stats by produceState<Pair<Int, Long>?>(null, session.repoPath) {
                        value = withContext(Dispatchers.IO) {
                            runCatching {
                                val dir = File(session.repoPath.orEmpty())
                                var count = 0; var bytes = 0L
                                if (dir.exists()) dir.walkTopDown().forEach { if (it.isFile) { count++; bytes += it.length() } }
                                count to bytes
                            }.getOrNull()
                        }
                    }
                    stats?.let { (count, bytes) ->
                        Text(
                            stringResource(R.string.chat_delete_repo_stats, count, formatDeleteBytes(bytes)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (ownedRepos.isNotEmpty() || single != null) {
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
            AppTextButton(onClick = { onConfirm(deleteRepo) }) {
                Text(stringResource(R.string.chat_delete_final_action), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            AppTextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}

private fun formatDeleteBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    else -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
}
