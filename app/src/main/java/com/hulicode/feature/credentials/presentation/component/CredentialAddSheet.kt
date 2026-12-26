package com.hulicode.feature.credentials.presentation.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import com.hulicode.core.ui.GitPlatformIcon
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.feature.git.domain.model.GitPlatform
import compose.icons.FeatherIcons
import compose.icons.feathericons.ChevronRight

/**
 * 「添加凭据」底部弹层：按平台分组列出可添加的 Git 托管平台，每个平台带图标、名称与一句话说明。
 * 选中后进入对应平台的凭据表单（快捷授权 / 令牌步骤 / 自建域名）。
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun CredentialAddSheet(
    onPickPlatform: (GitPlatform) -> Unit,
    onDismiss: () -> Unit
) {
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            Text(
                text = stringResource(R.string.credential_add_sheet_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = stringResource(R.string.credential_add_by_platform),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            SettingsGroup {
                GitPlatform.entries.forEachIndexed { index, platform ->
                    if (index > 0) SettingsDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPickPlatform(platform) }
                            .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        GitPlatformIcon(platformId = platform.id, boxSize = 36, modifier = Modifier.size(36.dp))
                        Column(
                            modifier = Modifier.weight(1f).padding(start = Spacing.sm),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = platform.displayName,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(platformDescriptionRes(platform)),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Icon(
                            FeatherIcons.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

internal fun platformDescriptionRes(platform: GitPlatform): Int = when (platform) {
    GitPlatform.GITHUB -> R.string.credential_add_platform_desc_github
    GitPlatform.GITEE -> R.string.credential_add_platform_desc_gitee
    GitPlatform.GITLAB -> R.string.credential_add_platform_desc_gitlab
    GitPlatform.GITCODE -> R.string.credential_add_platform_desc_gitcode
    GitPlatform.BITBUCKET -> R.string.credential_add_platform_desc_bitbucket
    GitPlatform.CODING -> R.string.credential_add_platform_desc_coding
    GitPlatform.GITEA -> R.string.credential_add_platform_desc_gitea
    GitPlatform.GENERIC -> R.string.credential_add_platform_desc_generic
}

internal fun platformTokenStepsRes(platform: GitPlatform): Int = when (platform) {
    GitPlatform.GITHUB -> R.string.credential_token_steps_github
    GitPlatform.GITEE -> R.string.credential_token_steps_gitee
    GitPlatform.GITLAB -> R.string.credential_token_steps_gitlab
    GitPlatform.GITCODE -> R.string.credential_token_steps_gitcode
    GitPlatform.BITBUCKET -> R.string.credential_token_steps_bitbucket
    GitPlatform.CODING -> R.string.credential_token_steps_coding
    GitPlatform.GITEA -> R.string.credential_token_steps_gitea
    GitPlatform.GENERIC -> R.string.credential_token_steps_generic
}
