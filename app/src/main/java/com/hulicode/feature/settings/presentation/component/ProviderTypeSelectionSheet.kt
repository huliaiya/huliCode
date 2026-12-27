package com.hulicode.feature.settings.presentation.component

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hulicode.core.theme.Spacing
import com.hulicode.R
import com.hulicode.feature.agent.domain.provider.model.ProviderCatalog
import com.hulicode.feature.agent.domain.provider.model.ProviderGroup
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check

/** 上游格式选项：协议层 + 厂商适配层，选中后自动填默认 Base URL（用户仍可手动改）。 */
data class UpstreamFormatOption(
    val id: String,
    val label: String,
    val description: String,
    val type: ProviderType,
    val baseUrl: String,
    val profileId: String? = null,
    /** 本地化描述资源；非空时优先于 [description]（厂商项的 description 是 baseUrl）。放末尾避免位置参数错位。 */
    val descriptionRes: Int? = null
)

/** 通用协议、国内厂商与国外厂商的格式清单，按分组展示。 */
object UpstreamFormats {
    val general: List<UpstreamFormatOption> = listOf(
        UpstreamFormatOption("openai-chat", "OpenAI Chat Completions", "", ProviderType.OPENAI, "https://api.openai.com/v1", descriptionRes = R.string.provider_format_openai_chat_desc),
        UpstreamFormatOption("openai-responses", "OpenAI Responses", "", ProviderType.OPENAI, "https://api.openai.com/v1", null, R.string.provider_format_openai_responses_desc),
        UpstreamFormatOption("anthropic-messages", "Anthropic Messages", "", ProviderType.ANTHROPIC, "https://api.anthropic.com/v1/", descriptionRes = R.string.provider_format_anthropic_desc),
        UpstreamFormatOption("gemini-generate", "Gemini generateContent", "", ProviderType.GEMINI, "https://generativelanguage.googleapis.com/v1beta", descriptionRes = R.string.provider_format_gemini_desc)
    )

    val domestic: List<UpstreamFormatOption> = ProviderCatalog.byGroup(ProviderGroup.DOMESTIC).map {
        UpstreamFormatOption(it.id, it.displayName, it.baseUrl, it.type, it.baseUrl, it.id)
    }

    val international: List<UpstreamFormatOption> = ProviderCatalog.byGroup(ProviderGroup.INTERNATIONAL).map {
        UpstreamFormatOption(it.id, it.displayName, it.baseUrl, it.type, it.baseUrl, it.id)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProviderTypeSelectionSheet(
    selected: ProviderType,
    selectedProfileId: String? = null,
    onSelected: (ProviderType) -> Unit,
    onSelectedFormat: (UpstreamFormatOption) -> Unit = {},
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState()
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = Spacing.xl)
        ) {
            Text(
                text = stringResource(R.string.provider_section_type),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(horizontal = Spacing.lg)
                    .padding(bottom = Spacing.md)
            )
            val groups = listOf(
                stringResource(R.string.provider_format_general) to UpstreamFormats.general,
                stringResource(R.string.provider_group_domestic) to UpstreamFormats.domestic,
                stringResource(R.string.provider_group_international) to UpstreamFormats.international
            )
            groups.forEach { (title, options) ->
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs)
                )
                options.forEach { option ->
                    val isSelected = option.type == selected &&
                        (option.profileId == null || option.profileId == selectedProfileId)
                    Surface(
                        onClick = {
                            onDismiss()
                            onSelected(option.type)
                            onSelectedFormat(option)
                        },
                        color = Color.Transparent
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = option.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                                )
                                Text(
                                    text = option.descriptionRes?.let { stringResource(it) } ?: option.description,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (isSelected) {
                                Icon(
                                    imageVector = FeatherIcons.Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
