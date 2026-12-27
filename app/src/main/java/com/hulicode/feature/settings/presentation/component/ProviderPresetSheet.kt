package com.hulicode.feature.settings.presentation.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.VisualTransformation
import com.hulicode.feature.agent.domain.provider.model.ProviderCatalog
import com.hulicode.feature.agent.domain.provider.model.ProviderGroup
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Radius
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import com.hulicode.core.ui.McpPill
import com.hulicode.feature.agent.domain.provider.model.ProviderProfile
import com.hulicode.feature.settings.data.local.ProviderPreset
import com.hulicode.feature.settings.data.local.ProviderPresetLibrary
import compose.icons.FeatherIcons
import compose.icons.feathericons.ExternalLink

internal const val HULI_PUBLIC_PRESET_ID = "hulicode"

// 预设搜索匹配：名称/地址/类型/标签/徽标任一包含查询词（公益站与自定义入口同样受筛）。
internal fun presetMatchesQuery(preset: ProviderPreset, query: String): Boolean {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return true
    val fields = listOf(preset.name, preset.baseUrl, preset.type, preset.badge.orEmpty()) +
        preset.tags + preset.models
    return fields.any { it.lowercase().contains(q) }
}

internal fun textMatchesQuery(text: String, query: String): Boolean {
    val q = query.trim().lowercase()
    return q.isEmpty() || text.lowercase().contains(q)
}
internal const val HULI_PUBLIC_BASE_URL = "https://aiapi.huliaiya.icu"
private const val HULI_PUBLIC_GET_KEY_URL = "https://qun.qq.com/universal-share/share?ac=1&authKey=Cpit7GJpN3qTc%2BtlfCdo2JkKJ5BJLeAjfzJCNLvL4s7DyuDNnohnh%2B853S6m9dlb&busi_data=eyJncm91cENvZGUiOiI5OTI5MTMzODIiLCJ0b2tlbiI6IlNKckV5a2JGZGdoTnpBZS81OTF1ZFR6eW11eDlVMEc2K1JSajZZOEV3bWEwR25RZ1l3MUJsY0E0VExaNCtUTlMiLCJ1aW4iOiIzODEyODA4NTI1In0%3D&data=3WVXpCJXb897kXAQbGDWxXOgx_RE68FxPpnq6W1PKDpv7PiJNUZoYXPTPVlx5j_wk3HaiqfZFO3j8wjFBcdrzg&svctype=4&tempid=h5_group_info"

/** Huli 公益站预设：名称、Base URL 与获取 Key 地址以本版本为准，兼容旧缓存中的旧预设。 */
@Composable
internal fun rememberHuliPublicPreset(): ProviderPreset? {
    val context = LocalContext.current
    val huliPublicName = stringResource(R.string.provider_huli_public_name)
    return remember(context, huliPublicName) {
        ProviderPresetLibrary.loadOfficial(context)
            .firstOrNull { it.id == HULI_PUBLIC_PRESET_ID }
            ?.copy(
                name = huliPublicName,
                baseUrl = HULI_PUBLIC_BASE_URL,
                websiteUrl = HULI_PUBLIC_GET_KEY_URL
            )
    }
}

/**
 * 供应商预设选择弹层：Huli 公益站预设（最上方）、自定义入口与厂商档案分组。
 * 高度随内容自适应，超出上限时列表内部滚动。
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun ProviderPresetSheet(
    title: String,
    onDismiss: () -> Unit,
    onSelectCustom: () -> Unit,
    onSelectOfficial: (ProviderPreset) -> Unit,
    onSelectProfile: (ProviderProfile) -> Unit,
    /** 公益站卡片上的账号登录入口；为 null 时不显示（未接登录弹层的调用处）。 */
    onHuliGatewayLogin: (() -> Unit)? = null
) {
    val uriHandler = LocalUriHandler.current
    val huliPublicPreset = rememberHuliPublicPreset()
    var query by remember { mutableStateOf("") }
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = screenHeight * 0.9f)
                .padding(bottom = Spacing.xl)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .padding(horizontal = Spacing.lg)
                    .padding(bottom = Spacing.md)
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Spacing.lg, vertical = Spacing.xs),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                androidx.compose.material3.OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(text = stringResource(R.string.provider_preset_search)) },
                    singleLine = true,
                    visualTransformation = VisualTransformation.None,
                    modifier = Modifier.fillMaxWidth()
                )

                // Huli 公益站（排在自定义供应商之前，列表最上方；搜索时同样受筛）
                huliPublicPreset?.takeIf { presetMatchesQuery(it, query) }?.let { preset ->
                    PresetEntryCard(onClick = { onSelectOfficial(preset) }) {
                        Column {
                            Row(
                                modifier = Modifier.padding(horizontal = Spacing.md, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                ModelLogoIcon(
                                    modelName = preset.name,
                                    size = 28.dp
                                )
                                Spacer(Modifier.width(Spacing.md))
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = preset.name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        if (!preset.badge.isNullOrBlank()) {
                                            Spacer(Modifier.width(Spacing.xs))
                                            McpPill(
                                                text = preset.badge,
                                                textColor = MaterialTheme.colorScheme.primary,
                                                backgroundColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                                            )
                                        }
                                    }
                                    Spacer(Modifier.height(2.dp))
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                                    ) {
                                        McpPill(
                                            text = preset.type.lowercase(),
                                            textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                            backgroundColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                                        )
                                        preset.tags.forEach { tag ->
                                            Box(
                                                modifier = Modifier
                                                    .border(
                                                        BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                                                        RoundedCornerShape(Radius.pill)
                                                    )
                                                    .background(
                                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.08f),
                                                        RoundedCornerShape(Radius.pill)
                                                    )
                                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                                            ) {
                                                Text(
                                                    text = tag,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                            }
                                        }
                                    }
                                }
                                if (!preset.websiteUrl.isNullOrBlank()) {
                                    Surface(
                                        onClick = {
                                            runCatching { uriHandler.openUri(preset.websiteUrl) }
                                        },
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                FeatherIcons.ExternalLink,
                                                contentDescription = null,
                                                modifier = Modifier.size(12.dp),
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                            Text(
                                                text = stringResource(R.string.provider_register_now),
                                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    }
                                }
                            }
                            if (onHuliGatewayLogin != null) {
                                Surface(
                                    onClick = onHuliGatewayLogin,
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = Spacing.md)
                                        .padding(bottom = 10.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.provider_huli_gateway_login_entry),
                                        style = MaterialTheme.typography.labelMedium.copy(
                                            fontWeight = FontWeight.SemiBold
                                        ),
                                        color = MaterialTheme.colorScheme.onPrimary,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 8.dp, vertical = 8.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // 自定义供应商（搜索时按名称受筛）
                if (textMatchesQuery(stringResource(R.string.provider_custom), query)) {
                PresetEntryCard(onClick = onSelectCustom) {
                    Row(
                        modifier = Modifier.padding(horizontal = Spacing.md, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ModelLogoIcon(
                            modelName = "openai",
                            size = 28.dp
                        )
                        Spacer(Modifier.width(Spacing.md))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.provider_custom),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(Modifier.height(2.dp))
                            McpPill(
                                text = "openai",
                                textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                backgroundColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                            )
                        }
                    }
                }
                }

                val groups = listOf(
                    ProviderGroup.DOMESTIC to R.string.provider_group_domestic,
                    ProviderGroup.INTERNATIONAL to R.string.provider_group_international,
                    ProviderGroup.LOCAL to R.string.provider_group_local,
                    ProviderGroup.AGGREGATOR to R.string.provider_group_aggregator
                )
                groups.forEach { (group, titleRes) ->
                    val profiles = ProviderCatalog.search(query).filter { it.group == group }
                    if (profiles.isEmpty()) return@forEach
                    Text(
                        text = stringResource(titleRes),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = Spacing.sm, bottom = 2.dp)
                    )
                    profiles.forEach { profile ->
                        PresetEntryCard(onClick = { onSelectProfile(profile) }) {
                            Row(
                                modifier = Modifier.padding(horizontal = Spacing.md, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                ProviderProfileLogo(
                                    profileId = profile.iconKey,
                                    displayName = profile.displayName,
                                    size = 28.dp
                                )
                                Spacer(Modifier.width(Spacing.md))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = profile.displayName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = profile.baseUrl,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                                    ) {
                                        McpPill(
                                            text = providerTypeLabel(profile.type),
                                            textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                            backgroundColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                                        )
                                        profile.tags.forEach { tag ->
                                            McpPill(
                                                text = tag,
                                                textColor = MaterialTheme.colorScheme.primary,
                                                backgroundColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
                                            )
                                        }
                                    }
                                }
                                if (!profile.getKeyUrl.isNullOrBlank()) {
                                    Surface(
                                        onClick = { runCatching { uriHandler.openUri(profile.getKeyUrl) } },
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                FeatherIcons.ExternalLink,
                                                contentDescription = null,
                                                modifier = Modifier.size(12.dp),
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                            Text(
                                                text = stringResource(R.string.provider_register_now),
                                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun PresetEntryCard(
    onClick: () -> Unit,
    content: @Composable () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        modifier = Modifier.fillMaxWidth()
    ) {
        content()
    }
}
