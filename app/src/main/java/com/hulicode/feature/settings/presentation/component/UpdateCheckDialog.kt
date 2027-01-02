package com.hulicode.feature.settings.presentation.component

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import com.hulicode.core.ui.AppTextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AppAlertDialog
import com.hulicode.core.ui.MarkdownContent
import com.hulicode.feature.settings.presentation.UpdateCheckUiState

/**
 * 检查更新结果弹窗（全局宿主渲染，自动/手动共用）。
 *
 * 新版本弹窗直接列出从当前版本到最新版本的更新日志，可滚动；主按钮在应用内下载安装
 * （默认走镜像源，失败自动回退直连），次按钮保留「浏览器下载」作为兜底——镜像与直连都
 * 不通、或安装包签名与当前应用不一致时，用户仍能自己拿包。
 *
 * [canInstallInApp] 为 false（beta/debug 变体）时不显示应用内安装入口，只留浏览器下载。
 */
@Composable
internal fun UpdateCheckDialog(
    state: UpdateCheckUiState,
    currentVersion: String,
    canInstallInApp: Boolean,
    onDismiss: () -> Unit,
    onOpenRelease: (tag: String) -> Unit,
    onDownload: () -> Unit
) {
    when (state) {
        UpdateCheckUiState.Checking -> AppAlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.about_check_update)) },
            text = { Text(stringResource(R.string.about_checking_update)) },
            confirmButton = {}
        )
        is UpdateCheckUiState.UpToDate -> AppAlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.about_up_to_date)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(stringResource(R.string.about_up_to_date_detail, currentVersion))
                    if (state.usedDirectFallback) {
                        Text(
                            text = stringResource(R.string.about_update_used_direct_fallback),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.common_got_it)) } }
        )
        is UpdateCheckUiState.NewVersion -> AppAlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.about_new_version_found)) },
            text = {
                val maxContentHeight = (
                    LocalConfiguration.current.screenHeightDp.dp * 0.7f - 170.dp
                    ).coerceAtLeast(120.dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = maxContentHeight)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    // 版本号只在「当前 → 新版本」这一行出现一次。
                    Text(
                        text = "${displayVersionName(currentVersion)} → ${state.latestTag}",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (state.usedDirectFallback) {
                        Text(
                            text = stringResource(R.string.about_update_used_direct_fallback),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    val metaLine = updateMetaLine(state.publishedAt, state.asset?.size)
                    if (metaLine != null) {
                        Text(
                            text = metaLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (state.notes.isBlank()) {
                        Text(
                            text = stringResource(R.string.about_update_no_notes),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        MarkdownContent(
                            text = state.notes,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.fillMaxWidth(),
                            compact = true
                        )
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    AppTextButton(onClick = { onOpenRelease(state.latestTag) }) {
                        Text(stringResource(R.string.about_update_browser))
                    }
                    // 只有正式包才给应用内安装：beta/debug 变体的包名带后缀，装正式包会变成第二个 App
                    if (canInstallInApp) {
                        AppTextButton(onClick = onDownload) {
                            Text(stringResource(R.string.about_update_download_install))
                        }
                    }
                }
            },
            dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.about_later)) } }
        )
        is UpdateCheckUiState.Downloading -> AppAlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.about_new_version_found)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    LinearProgressIndicator(
                        progress = { state.percent / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = stringResource(R.string.about_update_downloading, state.percent),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(
                            R.string.about_update_download_size,
                            formatBytes(state.downloaded),
                            formatBytes(state.total)
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            // 关掉弹窗不打断下载：状态留在 ViewModel 里，再点「版本」行即可回到这个进度
            confirmButton = {},
            dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.about_update_background)) } }
        )
        is UpdateCheckUiState.ReadyToInstall -> AppAlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.about_new_version_found)) },
            text = {
                Text(
                    text = stringResource(
                        if (state.needPermission) R.string.about_update_need_permission
                        else R.string.about_update_apk_ready
                    )
                )
            },
            confirmButton = {
                AppTextButton(onClick = onDownload) { Text(stringResource(R.string.about_update_install)) }
            },
            dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.about_later)) } }
        )
        is UpdateCheckUiState.Installing -> AppAlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.about_new_version_found)) },
            text = { Text(stringResource(R.string.about_update_installing)) },
            confirmButton = {},
            dismissButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.about_update_background)) } }
        )
        is UpdateCheckUiState.DownloadFailed -> AppAlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.about_update_download_failed)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(state.message)
                    if (state.showMirrorHint) {
                        Text(
                            text = stringResource(R.string.about_update_download_failed_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                AppTextButton(onClick = onDownload) { Text(stringResource(R.string.about_update_retry)) }
            },
            dismissButton = {
                AppTextButton(onClick = { onOpenRelease(state.previous.latestTag) }) {
                    Text(stringResource(R.string.about_update_browser))
                }
            }
        )
        is UpdateCheckUiState.Error -> AppAlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.about_check_failed)) },
            text = { Text(state.message) },
            confirmButton = { AppTextButton(onClick = onDismiss) { Text(stringResource(R.string.about_ok)) } }
        )
        UpdateCheckUiState.Idle -> {}
    }
}

/** 版本号统一带 v 前缀展示（系统 versionName 不带 v，tag 带 v）。 */
internal fun displayVersionName(raw: String): String {
    val text = raw.trim()
    if (text.isEmpty() || text == "unknown") return text
    return if (text.startsWith("v", ignoreCase = true)) text else "v$text"
}

/** 发布日期与安装包大小的小字行；两项都没有时返回 null（不编造）。 */
internal fun updateMetaLine(publishedAt: String?, apkSize: Long?): String? {
    val parts = ArrayList<String>()
    val date = formatPublishedDate(publishedAt)
    if (date != null) parts += date
    if (apkSize != null && apkSize > 0) parts += formatBytes(apkSize)
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/** ISO-8601 发布时间 → 本地日期（yyyy-MM-dd）；解析失败返回 null。 */
internal fun formatPublishedDate(raw: String?): String? {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return runCatching {
        java.time.OffsetDateTime.parse(value).atZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalDate().toString()
    }.recoverCatching {
        java.time.Instant.parse(value).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString()
    }.getOrNull()
}

/**
 * 指定版本 tag 的 GitHub Release 页面地址；tag 为空时回退到最新正式版页面。
 *
 * GitHub 的 `releases/latest` 只解析到最新的**正式** release（预发布不计入），最新版通道
 * 检测到 RC 时跳过去会看到旧的稳定版，因此必须按 tag 直达对应版本页面。
 */
internal fun githubReleaseUrl(tag: String?): String = when {
    tag.isNullOrBlank() -> "$GITHUB_RELEASES_URL/latest"
    else -> "$GITHUB_RELEASES_URL/tag/${Uri.encode(tag)}"
}

private const val GITHUB_RELEASES_URL = "https://github.com/huliaiya/huliCode/releases"
