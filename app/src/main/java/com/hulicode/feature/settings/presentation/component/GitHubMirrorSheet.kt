package com.hulicode.feature.settings.presentation.component

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import com.hulicode.core.ui.AppPrimaryButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.hulicode.core.ui.AppTextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.net.DEFAULT_GITHUB_MIRROR
import com.hulicode.core.net.GitHubMirrorMode
import com.hulicode.core.net.isValidGitHubMirror
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import com.hulicode.core.ui.AppTextField
import com.hulicode.feature.settings.data.repository.MirrorSpeedTestState
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check

/**
 * GitHub 加速镜像设置弹层：自动测速（默认）、自定义镜像、跟随当前代理、直连四种模式。
 * 自动模式每次启动测速选最快免费节点；自定义模式只使用用户填写的镜像。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GitHubMirrorSheet(
    current: String,
    mode: GitHubMirrorMode,
    speedTestState: MirrorSpeedTestState,
    onSelectAuto: () -> Unit,
    onSelectCustom: (String) -> Unit,
    onSelectDirect: () -> Unit,
    onSelectProxy: () -> Unit,
    onRetest: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState()
    var text by remember(current, mode) {
        mutableStateOf(if (mode == GitHubMirrorMode.CUSTOM) current else "")
    }
    var customMode by remember(mode) { mutableStateOf(mode == GitHubMirrorMode.CUSTOM) }
    var focusInput by remember { mutableStateOf(false) }
    val trimmed = text.trim()
    val customValid = trimmed.isNotEmpty() && isValidGitHubMirror(trimmed)
    val inputFocus = remember { FocusRequester() }

    fun saveCustom() {
        if (!customValid) return
        onSelectCustom(trimmed)
        onDismiss()
    }

    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 620.dp)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(bottom = Spacing.xl)
        ) {
            Text(
                text = stringResource(R.string.settings_github_mirror),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(horizontal = Spacing.lg)
                    .padding(bottom = Spacing.md)
            )

            SelectionRow(
                label = stringResource(R.string.github_mirror_mode_auto),
                selected = mode == GitHubMirrorMode.AUTO,
                onClick = {
                    customMode = false
                    onSelectAuto()
                }
            )
            if (mode == GitHubMirrorMode.AUTO) {
                Column(
                    modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs)
                ) {
                    // 测速全失败已自动直连时 current 为空，如实显示直连，不假装默认镜像。
                    val currentMirror = speedTestState.selectedMirror.ifBlank { current }
                    Text(
                        text = stringResource(
                            R.string.github_mirror_current,
                            currentMirror.ifBlank { stringResource(R.string.github_mirror_mode_direct) }
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    speedTestState.latencyMs?.let { latency ->
                        Text(
                            text = stringResource(R.string.github_mirror_latency, latency),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    if (speedTestState.testing) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(top = Spacing.xs)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.height(Spacing.xs))
                            Text(
                                text = stringResource(R.string.github_mirror_testing),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = Spacing.xs)
                            )
                        }
                    } else {
                        speedTestState.error?.takeIf { it.isNotBlank() }?.let { error ->
                            Text(
                                text = error,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        AppTextButton(onClick = onRetest) {
                            Text(stringResource(R.string.github_mirror_retest))
                        }
                    }
                }
            }

            SelectionRow(
                label = stringResource(R.string.github_mirror_mode_custom),
                selected = mode == GitHubMirrorMode.CUSTOM,
                onClick = if (customMode) {
                    null
                } else {
                    {
                        customMode = true
                        if (text.isBlank() && current.isNotBlank() && current != DEFAULT_GITHUB_MIRROR) text = current
                        focusInput = true
                    }
                }
            )
            if (customMode) {
                Column(
                    modifier = Modifier
                        .padding(horizontal = Spacing.lg)
                        .padding(top = Spacing.xs)
                ) {
                    AppTextField(
                        value = text,
                        onValueChange = { text = it },
                        placeholder = stringResource(R.string.github_mirror_input_hint),
                        isError = text.isNotEmpty() && !isValidGitHubMirror(text),
                        supportingText = if (text.isNotEmpty() && !isValidGitHubMirror(text)) {
                            { Text(stringResource(R.string.github_mirror_invalid)) }
                        } else {
                            null
                        },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(onDone = { saveCustom() }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(inputFocus)
                    )
                    if (trimmed.isEmpty()) {
                        Text(
                            text = stringResource(R.string.github_mirror_custom_required),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = Spacing.xs)
                        )
                    }
                    Spacer(modifier = Modifier.height(Spacing.sm))
                    AppPrimaryButton(
                        onClick = { saveCustom() },
                        enabled = customValid,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(stringResource(R.string.common_save))
                    }
                }
                androidx.compose.runtime.LaunchedEffect(focusInput) {
                    if (focusInput) inputFocus.requestFocus()
                }
            }

            SelectionRow(
                label = stringResource(R.string.github_mirror_mode_proxy),
                selected = mode == GitHubMirrorMode.PROXY,
                onClick = {
                    onSelectProxy()
                    onDismiss()
                }
            )

            SelectionRow(
                label = stringResource(R.string.github_mirror_mode_direct),
                selected = mode == GitHubMirrorMode.DIRECT,
                onClick = {
                    onSelectDirect()
                    onDismiss()
                }
            )
        }
    }
}

/** 单选行：选中项主题色加粗并打勾；[onClick] 为 null 时不可点。 */
@Composable
private fun SelectionRow(
    label: String,
    selected: Boolean,
    onClick: (() -> Unit)?
) {
    val row: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                modifier = Modifier.weight(1f)
            )
            if (selected) {
                Icon(
                    imageVector = FeatherIcons.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
    if (onClick != null) {
        Surface(onClick = onClick, color = Color.Transparent, content = row)
    } else {
        Surface(color = Color.Transparent, content = row)
    }
}
