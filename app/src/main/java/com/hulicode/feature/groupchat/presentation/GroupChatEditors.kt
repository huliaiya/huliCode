package com.hulicode.feature.groupchat.presentation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import com.hulicode.core.ui.AppAlertDialog
import com.hulicode.core.ui.globalCardSurface
import com.hulicode.core.ui.liquidGlassSurface
import com.hulicode.core.ui.LocalFloatingTabBarStyle
import com.hulicode.core.ui.navBarBorder
import com.hulicode.core.ui.navBarContainerColor
import com.hulicode.core.ui.AppSwitch
import com.hulicode.core.ui.AppTextField
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsGroupHeader
import com.hulicode.core.ui.SettingsRow
import com.hulicode.core.ui.decodeSampledBitmap
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.groupchat.domain.GroupAgentPalette
import com.hulicode.feature.groupchat.domain.GroupAgentProfile
import com.hulicode.feature.groupchat.domain.DefaultUserColor
import com.hulicode.feature.groupchat.domain.GroupChat
import com.hulicode.feature.groupchat.domain.GroupChatFile
import com.hulicode.feature.groupchat.domain.GroupChatUserProfile
import com.hulicode.feature.groupchat.domain.GroupSpeakFrequency
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.Folder
import compose.icons.feathericons.MessageSquare
import compose.icons.feathericons.Minus
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Settings
import compose.icons.feathericons.Trash2
import compose.icons.feathericons.Users
import compose.icons.feathericons.X
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private object GroupChatAppIconLoader {
    @Volatile
    private var cached: ImageBitmap? = null

    fun get(context: Context): ImageBitmap? {
        cached?.let { return it }
        return synchronized(this) {
            cached ?: load(context.applicationContext)?.also { cached = it }
        }
    }

    private fun load(context: Context): ImageBitmap? = runCatching {
        val pm = context.packageManager
        val drawable: Drawable = pm.getApplicationInfo(context.packageName, 0).loadIcon(pm)
        val sizePx = 160
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, sizePx, sizePx)
        Canvas(bitmap).also { drawable.draw(it) }
        bitmap.asImageBitmap()
    }.getOrNull()
}

@Composable
internal fun GroupAvatar(
    avatar: String,
    colorArgb: Int,
    size: Dp = 40.dp,
    imagePath: String? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    // 加载侧再验 containment：存量 state/消息里目录外路径不解码显示。
    val customImage = com.hulicode.feature.groupchat.domain.sanitizeGroupAvatarPath(
        imagePath, java.io.File(context.filesDir, "group_chat")
    )
    val bitmap by produceState<ImageBitmap?>(initialValue = null, customImage) {
        value = customImage?.let { path ->
            withContext(Dispatchers.IO) { decodeSampledBitmap(path, 160) }
        }
    }
    val useAppIcon = bitmap == null && avatar.isBlank()
    val appIcon = remember(context) { GroupChatAppIconLoader.get(context) }
    val resolvedBitmap = bitmap ?: if (useAppIcon) appIcon else null
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(Color(colorArgb).copy(alpha = 0.18f))
            .then(
                if (useAppIcon && resolvedBitmap != null) {
                    Modifier.border(1.5.dp, Color(colorArgb).copy(alpha = 0.55f), CircleShape)
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        if (resolvedBitmap != null) {
            Image(
                bitmap = resolvedBitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Text(
                text = avatar.ifBlank { "H" },
                fontSize = (size.value * 0.48f).sp,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun rememberAvatarImagePicker(onPicked: (String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            scope.launch {
                val path = withContext(Dispatchers.IO) { savePickedAvatar(context, uri) }
                if (!path.isNullOrBlank()) onPicked(path)
            }
        }
    }
    return {
        launcher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }
}

private fun savePickedAvatar(context: Context, uri: Uri): String? {
    return runCatching {
        val dir = File(File(context.filesDir, "group_chat"), "avatars").apply { mkdirs() }
        val ext = when (context.contentResolver.getType(uri)) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            else -> "jpg"
        }
        val target = File(dir, "avatar_${UUID.randomUUID()}.$ext")
        context.contentResolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        } ?: return@runCatching null
        target.takeIf { it.length() > 0 }?.absolutePath
    }.getOrNull()
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun GroupEditorSheet(
    group: GroupChat,
    isNew: Boolean,
    agents: List<GroupAgentProfile>,
    onGroupChange: (GroupChat) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
    onEditAgent: (GroupAgentProfile) -> Unit,
    onCreateAgent: () -> Unit,
    onMembersChanged: ((GroupChat) -> Unit)? = null
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var confirmDelete by remember { mutableStateOf(false) }
    var showAddMemberSheet by remember { mutableStateOf(false) }
    val pickAvatar = rememberAvatarImagePicker { path -> onGroupChange(group.copy(avatarImagePath = path)) }
    val selectedMembers = group.memberIds.mapNotNull { id -> agents.firstOrNull { it.id == id } }
    val canSave = group.name.isNotBlank() && group.memberIds.isNotEmpty()

    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 640.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.group_chat_group_settings),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    enabled = canSave,
                    onClick = onSave
                ) {
                    Text(stringResource(R.string.common_save))
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                GroupAvatar(group.avatar, group.colorArgb, size = 48.dp, imagePath = group.avatarImagePath)
                Spacer(Modifier.width(Spacing.sm))
                Column(modifier = Modifier.weight(1f)) {
                    AppTextField(
                        value = group.avatar,
                        onValueChange = { onGroupChange(group.copy(avatar = it.take(8))) },
                        label = stringResource(R.string.group_chat_group_avatar)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        TextButton(onClick = pickAvatar) {
                            Text(stringResource(R.string.group_chat_avatar_upload))
                        }
                        if (!group.avatarImagePath.isNullOrBlank()) {
                            TextButton(onClick = { onGroupChange(group.copy(avatarImagePath = null)) }) {
                                Text(stringResource(R.string.group_chat_avatar_clear))
                            }
                        }
                    }
                }
            }
            AppTextField(
                value = group.name,
                onValueChange = { onGroupChange(group.copy(name = it)) },
                label = stringResource(R.string.group_chat_group_name)
            )
            AppTextField(
                value = group.rules,
                onValueChange = { onGroupChange(group.copy(rules = it.take(4000))) },
                label = stringResource(R.string.group_chat_rules),
                singleLine = false,
                maxLines = 4,
                minLines = 2
            )

            SettingsGroupHeader(text = stringResource(R.string.group_chat_members))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                selectedMembers.forEach { agent ->
                    Column(
                        modifier = Modifier
                            .width(64.dp)
                            .clip(MaterialTheme.shapes.medium)
                            .clickable { onEditAgent(agent) }
                            .padding(vertical = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        GroupAvatar(
                            avatar = agent.avatar,
                            colorArgb = agent.colorArgb,
                            size = 48.dp,
                            imagePath = agent.avatarImagePath
                        )
                        Spacer(Modifier.size(4.dp))
                        Text(
                            text = agent.name,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                    }
                }
                Column(
                    modifier = Modifier
                        .width(64.dp)
                        .clip(MaterialTheme.shapes.medium)
                        .clickable { showAddMemberSheet = true }
                        .padding(vertical = 2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primaryContainer)
                            .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = FeatherIcons.Plus,
                            contentDescription = stringResource(R.string.group_chat_add_member),
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(Modifier.size(4.dp))
                    Text(
                        text = stringResource(R.string.group_chat_add_member_short),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1
                    )
                }
            }
            TextButton(onClick = onCreateAgent) {
                Text(stringResource(R.string.group_chat_new_agent))
            }

            if (!isNew) {
                TextButton(
                    onClick = { confirmDelete = true },
                    modifier = Modifier.padding(top = Spacing.sm)
                ) {
                    Icon(
                        imageVector = FeatherIcons.Trash2,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(Spacing.xs))
                    Text(
                        text = stringResource(R.string.common_delete),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }

    if (showAddMemberSheet) {
        GroupAddMemberSheet(
            group = group,
            agents = agents,
            onAdd = { agent ->
                if (agent.id !in group.memberIds) {
                    val updated = group.copy(
                        memberIds = group.memberIds + agent.id,
                        commanderId = group.commanderId.ifBlank { agent.id }
                    )
                    onGroupChange(updated)
                    onMembersChanged?.invoke(updated)
                }
            },
            onDismiss = { showAddMemberSheet = false }
        )
    }

    if (confirmDelete) {
        AppAlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.common_delete)) },
            text = {
                Text(stringResource(R.string.group_chat_delete_group_confirm, group.name))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        onDelete()
                    }
                ) {
                    Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

/**
 * 群信息右侧抽屉页：由群聊页右上角菜单按钮打开，从右侧往左滑入的全高页面
 * （不再是底部 sheet）。容器材质跟随外观主题导航栏风格（默认 / MIUI /
 * iOS 液态玻璃，见 NavBarMaterial）；液态玻璃为半透明白雾面叠在实心底色上，
 * 保证成员列表文字可读，不冒充主胶囊的真折射采样。
 */
@Composable
internal fun GroupChatMenuDrawer(
    group: GroupChat,
    agents: List<GroupAgentProfile>,
    busyAgentIds: Set<String> = emptySet(),
    onOpenSettings: () -> Unit,
    onOpenAnnouncement: () -> Unit,
    onOpenFiles: () -> Unit,
    onOpenCommander: () -> Unit,
    onOpenRemoveMember: () -> Unit,
    onOpenAddMember: () -> Unit,
    onDismiss: () -> Unit
) {
    val commanderName = agents.firstOrNull { it.id == group.commanderId }?.name.orEmpty()
    val announcementPreview = group.announcement.trim().take(32).ifBlank {
        stringResource(R.string.group_chat_menu_announcement_empty)
    }
    val navStyle = LocalFloatingTabBarStyle.current
    val drawerShape = RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .then(
                // 群抽屉跟随全局材质：全局 MIUI 微染柔影、全局液态玻璃/自定义
                // 背景真折射加磨砂 tint 保可读；此前实心 surface 叠半透明导航色
                // 仍是不透明白板，开全局玻璃也不是液态玻璃。
                when {
                    com.hulicode.core.theme.LocalMiuiGlobal.current ->
                        Modifier.globalCardSurface(
                            drawerShape,
                            MaterialTheme.colorScheme.surface
                        )
                    com.hulicode.core.theme.LocalLiquidGlassGlobal.current ||
                        MaterialTheme.colorScheme.background.alpha < 1f ->
                        Modifier.liquidGlassSurface(
                            drawerShape,
                            tintAlpha = 0.42f +
                                0.3f * com.hulicode.core.theme.LocalCardAlpha.current,
                            strongRefraction = false
                        )
                    else -> Modifier
                        .clip(drawerShape)
                        .background(
                            navBarContainerColor(navStyle, MaterialTheme.colorScheme.surface)
                        )
                        .navBarBorder(navStyle, drawerShape)
                }
            )
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Spacing.lg, end = Spacing.sm, top = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.group_chat_manage_menu),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = FeatherIcons.X,
                    contentDescription = stringResource(R.string.common_close),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                GroupAvatar(group.avatar, group.colorArgb, size = 52.dp, imagePath = group.avatarImagePath)
                Spacer(Modifier.width(Spacing.sm))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = group.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = stringResource(R.string.group_chat_member_count, group.memberIds.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            SettingsGroupHeader(text = stringResource(R.string.group_chat_members))
            SettingsGroup {
                group.memberIds.mapNotNull { id -> agents.firstOrNull { it.id == id } }
                    .forEachIndexed { index, member ->
                        if (index > 0) SettingsDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Spacing.lg, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            GroupAvatar(member.avatar, member.colorArgb, size = 36.dp, imagePath = member.avatarImagePath)
                            Spacer(Modifier.width(Spacing.sm))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = member.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = stringResource(
                                        when {
                                            !member.enabled -> R.string.group_chat_status_disabled
                                            member.id in busyAgentIds -> R.string.group_chat_status_busy
                                            else -> R.string.group_chat_status_online
                                        }
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (member.id == group.commanderId) {
                                Text(
                                    text = stringResource(R.string.group_chat_commander_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
            }
            if (group.rules.isNotBlank()) {
                SettingsGroupHeader(text = stringResource(R.string.group_chat_rules))
                Text(
                    text = group.rules,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            SettingsGroup {
                SettingsRow(
                    icon = FeatherIcons.Settings,
                    title = stringResource(R.string.group_chat_group_settings),
                    subtitle = group.name,
                    onClick = onOpenSettings
                )
                SettingsDivider()
                SettingsRow(
                    icon = FeatherIcons.MessageSquare,
                    title = stringResource(R.string.group_chat_announcement_title),
                    subtitle = announcementPreview,
                    onClick = onOpenAnnouncement
                )
                SettingsDivider()
                SettingsRow(
                    icon = FeatherIcons.Folder,
                    title = stringResource(R.string.group_chat_files_title),
                    subtitle = stringResource(R.string.group_chat_files_count, group.files.size),
                    onClick = onOpenFiles
                )
                SettingsDivider()
                SettingsRow(
                    icon = FeatherIcons.Users,
                    title = stringResource(R.string.group_chat_select_commander),
                    subtitle = commanderName,
                    onClick = onOpenCommander
                )
                SettingsDivider()
                SettingsRow(
                    icon = FeatherIcons.Plus,
                    title = stringResource(R.string.group_chat_add_member),
                    onClick = onOpenAddMember
                )
                SettingsDivider()
                SettingsRow(
                    icon = FeatherIcons.Trash2,
                    title = stringResource(R.string.group_chat_remove_member),
                    onClick = onOpenRemoveMember
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupCommanderSheet(
    group: GroupChat,
    agents: List<GroupAgentProfile>,
    onSelect: (GroupAgentProfile) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val members = group.memberIds.mapNotNull { id -> agents.firstOrNull { it.id == id } }
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Text(
                text = stringResource(R.string.group_chat_select_commander),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            members.forEach { member ->
                val selected = group.commanderId == member.id
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .clickable { onSelect(member) }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    GroupAvatar(
                        avatar = member.avatar,
                        colorArgb = member.colorArgb,
                        size = 38.dp,
                        imagePath = member.avatarImagePath
                    )
                    Spacer(Modifier.width(Spacing.sm))
                    Text(
                        text = member.name,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (selected) {
                        Icon(
                            imageVector = FeatherIcons.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupRemoveMemberSheet(
    group: GroupChat,
    agents: List<GroupAgentProfile>,
    onRemove: (GroupAgentProfile) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val members = group.memberIds.mapNotNull { id -> agents.firstOrNull { it.id == id } }
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Text(
                text = stringResource(R.string.group_chat_remove_member),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = stringResource(R.string.group_chat_remove_member_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            members.forEach { member ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    GroupAvatar(
                        avatar = member.avatar,
                        colorArgb = member.colorArgb,
                        size = 38.dp,
                        imagePath = member.avatarImagePath
                    )
                    Spacer(Modifier.width(Spacing.sm))
                    Text(
                        text = member.name,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    TextButton(
                        onClick = { onRemove(member) },
                        enabled = group.memberIds.size > 1
                    ) {
                        Icon(
                            imageVector = FeatherIcons.Minus,
                            contentDescription = null,
                            tint = if (group.memberIds.size > 1) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(Spacing.xs))
                        Text(
                            text = stringResource(R.string.group_chat_remove_member),
                            color = if (group.memberIds.size > 1) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgentEditorSheet(
    initial: GroupAgentProfile?,
    skills: List<GroupSkillOption>,
    providers: List<AIProviderConfig>,
    onDismiss: () -> Unit,
    onSave: (GroupAgentProfile) -> Unit,
    onDelete: ((GroupAgentProfile) -> Unit)? = null
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val key = initial?.id ?: "new"
    var avatar by remember(key) { mutableStateOf(initial?.avatar.orEmpty()) }
    var avatarImagePath by remember(key) { mutableStateOf(initial?.avatarImagePath) }
    var name by remember(key) { mutableStateOf(initial?.name ?: "") }
    var description by remember(key) { mutableStateOf(initial?.description ?: "") }
    var prompt by remember(key) { mutableStateOf(initial?.systemPrompt ?: "") }
    var colorArgb by remember(key) { mutableStateOf(initial?.colorArgb ?: GroupAgentPalette.first()) }
    var selectedSkills by remember(key) { mutableStateOf(initial?.skills.orEmpty()) }
    var providerId by remember(key) { mutableStateOf(initial?.providerId.orEmpty()) }
    var model by remember(key) { mutableStateOf(initial?.model.orEmpty()) }
    var enabled by remember(key) { mutableStateOf(initial?.enabled ?: true) }
    var proactive by remember(key) { mutableStateOf(initial?.proactive ?: true) }
    var speakFrequency by remember(key) { mutableStateOf(initial?.speakFrequency ?: GroupSpeakFrequency.NORMAL) }
    var showModelSheet by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val builtin = initial?.builtin == true
    val canSave = name.isNotBlank()
    val pickAgentAvatar = rememberAvatarImagePicker { path -> avatarImagePath = path }
    val modelLabel = if (providerId.isBlank() || model.isBlank()) {
        stringResource(R.string.group_chat_agent_model_inherit)
    } else {
        val providerName = providers.firstOrNull { it.id == providerId }?.name ?: providerId
        "$providerName / $model"
    }

    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 640.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(
                        if (initial == null) R.string.group_chat_new_agent
                        else R.string.group_chat_edit_agent
                    ),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    enabled = canSave,
                    onClick = {
                        val now = System.currentTimeMillis()
                        val profile = (initial ?: GroupAgentProfile(
                            id = UUID.randomUUID().toString(),
                            name = ""
                        )).copy(
                            name = name.trim(),
                            avatar = avatar.trim(),
                            avatarImagePath = avatarImagePath?.takeIf { it.isNotBlank() },
                            colorArgb = colorArgb,
                            description = description.trim(),
                            systemPrompt = prompt.trim(),
                            providerId = providerId.takeIf { it.isNotBlank() },
                            model = model.takeIf { it.isNotBlank() },
                            skills = selectedSkills.toList(),
                            enabled = enabled,
                            proactive = proactive,
                            speakFrequency = speakFrequency,
                            createdAt = initial?.createdAt?.takeIf { it > 0L } ?: now,
                            updatedAt = now
                        )
                        onSave(profile)
                    }
                ) {
                    Text(stringResource(R.string.common_save))
                }
            }

            if (builtin) {
                Text(
                    text = stringResource(R.string.group_chat_agent_builtin),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                GroupAvatar(avatar, colorArgb, size = 48.dp, imagePath = avatarImagePath)
                Spacer(Modifier.width(Spacing.sm))
                Column(modifier = Modifier.weight(1f)) {
                    AppTextField(
                        value = avatar,
                        onValueChange = { avatar = it.take(8) },
                        label = stringResource(R.string.group_chat_agent_avatar)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        TextButton(onClick = pickAgentAvatar) {
                            Text(stringResource(R.string.group_chat_avatar_upload))
                        }
                        if (!avatarImagePath.isNullOrBlank()) {
                            TextButton(onClick = { avatarImagePath = null }) {
                                Text(stringResource(R.string.group_chat_avatar_clear))
                            }
                        }
                    }
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                GroupAgentPalette.forEach { color ->
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(Color(color))
                            .border(
                                width = if (color == colorArgb) 2.dp else 1.dp,
                                color = if (color == colorArgb) MaterialTheme.colorScheme.onSurface
                                else MaterialTheme.colorScheme.outlineVariant,
                                shape = CircleShape
                            )
                            .clickable { colorArgb = color }
                    )
                }
            }
            AppTextField(
                value = name,
                onValueChange = { name = it },
                label = stringResource(R.string.common_name)
            )
            AppTextField(
                value = description,
                onValueChange = { description = it },
                label = stringResource(R.string.group_chat_agent_description)
            )
            AppTextField(
                value = prompt,
                onValueChange = { prompt = it },
                label = stringResource(R.string.group_chat_agent_prompt),
                singleLine = false,
                maxLines = 6,
                minLines = 3
            )

            SettingsGroupHeader(text = stringResource(R.string.group_chat_agent_model))
            SettingsGroup {
                SettingsRow(
                    title = stringResource(R.string.group_chat_agent_model),
                    subtitle = modelLabel,
                    onClick = { showModelSheet = true },
                    trailing = {
                        Icon(
                            imageVector = FeatherIcons.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                )
            }

            SettingsGroupHeader(text = stringResource(R.string.group_chat_agent_personality))
            SettingsGroup {
                SettingsRow(
                    title = stringResource(R.string.group_chat_agent_enabled),
                    subtitle = stringResource(R.string.group_chat_agent_enabled_desc),
                    trailing = { AppSwitch(checked = enabled, onCheckedChange = { enabled = it }) }
                )
                SettingsDivider()
                SettingsRow(
                    title = stringResource(R.string.group_chat_agent_proactive),
                    subtitle = stringResource(R.string.group_chat_agent_proactive_desc),
                    trailing = { AppSwitch(checked = proactive, onCheckedChange = { proactive = it }) }
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                FilterChip(
                    selected = speakFrequency == GroupSpeakFrequency.LOW,
                    onClick = { speakFrequency = GroupSpeakFrequency.LOW },
                    label = { Text(stringResource(R.string.group_chat_frequency_low)) }
                )
                FilterChip(
                    selected = speakFrequency == GroupSpeakFrequency.NORMAL,
                    onClick = { speakFrequency = GroupSpeakFrequency.NORMAL },
                    label = { Text(stringResource(R.string.group_chat_frequency_normal)) }
                )
                FilterChip(
                    selected = speakFrequency == GroupSpeakFrequency.HIGH,
                    onClick = { speakFrequency = GroupSpeakFrequency.HIGH },
                    label = { Text(stringResource(R.string.group_chat_frequency_high)) }
                )
            }

            SettingsGroupHeader(text = stringResource(R.string.group_chat_agent_skills))
            if (skills.isEmpty()) {
                Text(
                    text = stringResource(R.string.group_chat_no_skills),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                skills.forEach { skill ->
                    val selected = skill.name in selectedSkills
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.medium)
                            .clickable {
                                selectedSkills = if (selected) selectedSkills - skill.name
                                else selectedSkills + skill.name
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = selected,
                            onCheckedChange = { checked ->
                                selectedSkills = if (checked) selectedSkills + skill.name
                                else selectedSkills - skill.name
                            }
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = skill.name,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (skill.description.isNotBlank()) {
                                Text(
                                    text = skill.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            if (initial != null && !builtin && onDelete != null) {
                TextButton(
                    onClick = { confirmDelete = true },
                    modifier = Modifier.padding(top = Spacing.sm)
                ) {
                    Icon(
                        imageVector = FeatherIcons.Trash2,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(Spacing.xs))
                    Text(
                        text = stringResource(R.string.group_chat_delete_agent),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }

    if (confirmDelete && initial != null && onDelete != null) {
        AppAlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.group_chat_delete_agent)) },
            text = {
                Text(stringResource(R.string.group_chat_delete_agent_confirm, initial.name))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        onDelete(initial)
                    }
                ) {
                    Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    if (showModelSheet) {
        GroupAgentModelSheet(
            providers = providers,
            currentProviderId = providerId,
            currentModel = model,
            onSelect = { selectedProviderId, selectedModel ->
                providerId = selectedProviderId
                model = selectedModel
                showModelSheet = false
            },
            onClear = {
                providerId = ""
                model = ""
                showModelSheet = false
            },
            onDismiss = { showModelSheet = false }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupAgentModelSheet(
    providers: List<AIProviderConfig>,
    currentProviderId: String,
    currentModel: String,
    onSelect: (String, String) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by remember { mutableStateOf("") }
    val q = query.trim().lowercase()
    val sections = providers.filter { it.isEnabled }.mapNotNull { provider ->
        val models = (provider.models.ifEmpty { listOf(provider.defaultModel) } + listOf(provider.selectedModel, provider.effectiveModel))
            .filter { it.isNotBlank() }
            .distinct()
            .filter { model ->
                q.isEmpty() || model.lowercase().contains(q) || provider.name.lowercase().contains(q)
            }
        if (models.isEmpty()) null else provider to models
    }
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.group_chat_agent_model_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                if (currentProviderId.isNotBlank() || currentModel.isNotBlank()) {
                    TextButton(onClick = onClear) {
                        Text(stringResource(R.string.group_chat_agent_model_inherit))
                    }
                }
            }
            AppTextField(
                value = query,
                onValueChange = { query = it },
                label = stringResource(R.string.group_chat_agent_model_search)
            )
            if (sections.isEmpty()) {
                Text(
                    text = stringResource(R.string.group_chat_agent_model_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = Spacing.md)
                )
            } else {
                sections.forEach { (provider, models) ->
                    Text(
                        text = provider.name,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = Spacing.sm)
                    )
                    models.forEach { model ->
                        val selected = provider.id == currentProviderId && model == currentModel
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.medium)
                                .clickable { onSelect(provider.id, model) }
                                .padding(horizontal = Spacing.sm, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = model,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            if (selected) {
                                Icon(
                                    imageVector = FeatherIcons.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupAddMemberSheet(
    group: GroupChat,
    agents: List<GroupAgentProfile>,
    onAdd: (GroupAgentProfile) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val memberIds = remember(group.memberIds) { group.memberIds.toSet() }
    val orderedAgents = remember(agents, memberIds) {
        agents.sortedWith(
            compareBy<GroupAgentProfile> { it.id in memberIds }
                .thenBy { it.name.lowercase() }
        )
    }
    val allInGroup = orderedAgents.isNotEmpty() && orderedAgents.all { it.id in memberIds }
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Text(
                text = stringResource(R.string.group_chat_add_member),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = stringResource(R.string.group_chat_add_member_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (allInGroup || orderedAgents.isEmpty()) {
                Text(
                    text = stringResource(R.string.group_chat_no_more_agents),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = Spacing.sm)
                )
            }
            orderedAgents.forEach { agent ->
                val inGroup = agent.id in memberIds
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .then(
                            if (inGroup) Modifier else Modifier.clickable { onAdd(agent) }
                        )
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    GroupAvatar(
                        avatar = agent.avatar,
                        colorArgb = agent.colorArgb,
                        size = 36.dp,
                        imagePath = agent.avatarImagePath,
                        modifier = Modifier.alpha(if (inGroup) 0.45f else 1f)
                    )
                    Spacer(Modifier.width(Spacing.sm))
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = agent.name,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = if (inGroup) MaterialTheme.colorScheme.onSurfaceVariant
                                else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = stringResource(
                                    if (agent.builtin) R.string.group_chat_agent_builtin
                                    else R.string.group_chat_agent_custom
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (agent.description.isNotBlank()) {
                            Text(
                                text = agent.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (inGroup) {
                        Text(
                            text = stringResource(R.string.group_chat_already_in_group),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        IconButton(onClick = { onAdd(agent) }) {
                            Icon(
                                imageVector = FeatherIcons.Plus,
                                contentDescription = stringResource(R.string.group_chat_add_member),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UserProfileEditorSheet(
    profile: GroupChatUserProfile,
    onProfileChange: (GroupChatUserProfile) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val pickAvatar = rememberAvatarImagePicker { path ->
        onProfileChange(profile.copy(avatarImagePath = path))
    }
    val palette = remember { (listOf(DefaultUserColor) + GroupAgentPalette).distinct() }
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.group_chat_user_profile_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onSave) {
                    Text(stringResource(R.string.common_save))
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                GroupAvatar(
                    avatar = profile.avatar,
                    colorArgb = profile.colorArgb,
                    size = 64.dp,
                    imagePath = profile.avatarImagePath
                )
                Spacer(Modifier.width(Spacing.md))
                Column(modifier = Modifier.weight(1f)) {
                    AppTextField(
                        value = profile.avatar,
                        onValueChange = { onProfileChange(profile.copy(avatar = it.take(8))) },
                        label = stringResource(R.string.group_chat_user_avatar)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        TextButton(onClick = pickAvatar) {
                            Text(stringResource(R.string.group_chat_avatar_upload))
                        }
                        if (!profile.avatarImagePath.isNullOrBlank()) {
                            TextButton(onClick = { onProfileChange(profile.copy(avatarImagePath = null)) }) {
                                Text(stringResource(R.string.group_chat_avatar_clear))
                            }
                        }
                    }
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                palette.forEach { color ->
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(Color(color))
                            .border(
                                width = if (color == profile.colorArgb) 2.dp else 1.dp,
                                color = if (color == profile.colorArgb) MaterialTheme.colorScheme.onSurface
                                else MaterialTheme.colorScheme.outlineVariant,
                                shape = CircleShape
                            )
                            .clickable { onProfileChange(profile.copy(colorArgb = color)) }
                    )
                }
            }
            AppTextField(
                value = profile.name,
                onValueChange = { onProfileChange(profile.copy(name = it.take(40))) },
                label = stringResource(R.string.group_chat_user_name)
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupAnnouncementSheet(
    announcement: String,
    onAnnouncementChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    onClear: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.group_chat_announcement_edit),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                if (announcement.isNotBlank()) {
                    TextButton(onClick = onClear) {
                        Text(
                            text = stringResource(R.string.group_chat_announcement_clear),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
                TextButton(onClick = onSave) {
                    Text(stringResource(R.string.common_save))
                }
            }
            Text(
                text = stringResource(R.string.group_chat_announcement_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            AppTextField(
                value = announcement,
                onValueChange = { onAnnouncementChange(it.take(4000)) },
                label = stringResource(R.string.group_chat_announcement_title),
                singleLine = false,
                minLines = 4,
                maxLines = 8
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupFilesSheet(
    group: GroupChat,
    files: List<GroupChatFile>,
    onUpload: () -> Unit,
    onOpen: (GroupChatFile) -> Unit,
    onDelete: (GroupChatFile) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.group_chat_files_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onUpload) {
                    Icon(
                        imageVector = FeatherIcons.Plus,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(Spacing.xs))
                    Text(stringResource(R.string.group_chat_files_upload))
                }
            }
            if (files.isEmpty()) {
                Text(
                    text = stringResource(R.string.group_chat_files_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = Spacing.md)
                )
            } else {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    files.sortedByDescending { it.uploadedAt }.forEach { file ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.medium)
                                .clickable { onOpen(file) }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = FeatherIcons.Folder,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Spacer(Modifier.width(Spacing.sm))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = file.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${formatGroupFileSize(file.size)} · ${file.uploadedBy}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            IconButton(onClick = { onDelete(file) }) {
                                Icon(
                                    imageVector = FeatherIcons.Trash2,
                                    contentDescription = stringResource(R.string.common_delete),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatGroupFileSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format(Locale.getDefault(), "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format(Locale.getDefault(), "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}
