package com.hulicode.feature.groupchat.presentation

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.theme.semanticColors
import com.hulicode.core.ui.AppTextField
import com.hulicode.core.ui.EndModalDrawer
import com.hulicode.core.ui.globalCardCornerDp
import com.hulicode.core.ui.globalCardSurface
import com.hulicode.core.ui.globalTopBarSurface
import com.hulicode.core.ui.LocalBottomBarClearance
import com.hulicode.core.ui.MarkdownContent
import com.hulicode.core.ui.MarkdownRenderCache
import com.hulicode.core.ui.rememberEndDrawerState
import com.hulicode.feature.groupchat.data.isPathUnderRoot
import com.hulicode.feature.groupchat.domain.GroupAgentProfile
import com.hulicode.feature.groupchat.domain.GroupChat
import com.hulicode.feature.groupchat.domain.GroupChatFile
import com.hulicode.feature.groupchat.domain.GroupChatMessage
import com.hulicode.feature.groupchat.domain.GroupChatSnapshot
import com.hulicode.feature.groupchat.domain.GroupChatUserProfile
import com.hulicode.feature.groupchat.domain.LOCAL_USER_SENDER_ID
import com.hulicode.feature.groupchat.domain.GroupMessageRole
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowLeft
import compose.icons.feathericons.ArrowUp
import compose.icons.feathericons.Edit2
import compose.icons.feathericons.Menu
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Square
import java.io.File
import kotlinx.coroutines.launch
import java.util.UUID

@Composable
internal fun GroupChatRoute(
    onNavigateBack: () -> Unit,
    onDetailOpenChanged: (Boolean) -> Unit = {},
    viewModel: GroupChatViewModel = hiltViewModel()
) {
    GroupChatScreen(
        viewModel = viewModel,
        onNavigateBack = onNavigateBack,
        onDetailOpenChanged = onDetailOpenChanged
    )
}

@Composable
internal fun GroupChatScreen(
    viewModel: GroupChatViewModel,
    onNavigateBack: () -> Unit,
    onDetailOpenChanged: (Boolean) -> Unit = {}
) {
    val snapshot by viewModel.snapshot.collectAsStateWithLifecycle()
    val selectedGroupId by viewModel.selectedGroupId.collectAsStateWithLifecycle()
    val busyGroups by viewModel.busyGroups.collectAsStateWithLifecycle()
    val queuedByGroup by viewModel.queuedByGroup.collectAsStateWithLifecycle()
    val streaming by viewModel.streaming.collectAsStateWithLifecycle()
    val inputText by viewModel.inputText.collectAsStateWithLifecycle()
    val skills by viewModel.skills.collectAsStateWithLifecycle()
    val providers by viewModel.providers.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val selectedGroup = snapshot.groups.firstOrNull { it.id == selectedGroupId }
    val context = LocalContext.current

    var editingGroup by remember { mutableStateOf<GroupChat?>(null) }
    var editingUserProfile by remember { mutableStateOf<GroupChatUserProfile?>(null) }
    var showAddMemberSheet by remember { mutableStateOf(false) }
    var showAgentEditor by remember { mutableStateOf(false) }
    var agentToEdit by remember { mutableStateOf<GroupAgentProfile?>(null) }
    var showAnnouncementSheet by remember { mutableStateOf(false) }
    var announcementDraft by remember { mutableStateOf("") }
    var showGroupFilesSheet by remember { mutableStateOf(false) }
    // 右上角群信息面板走右侧抽屉（全高页从右往左滑入），不再从底部弹出。
    val groupMenuDrawerState = rememberEndDrawerState()
    val groupMenuScope = rememberCoroutineScope()
    var showCommanderSheet by remember { mutableStateOf(false) }
    var showRemoveMemberSheet by remember { mutableStateOf(false) }
    var pendingFileUploadGroupId by remember { mutableStateOf<String?>(null) }
    val groupFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val groupId = pendingFileUploadGroupId
        pendingFileUploadGroupId = null
        if (groupId != null && uris.isNotEmpty()) viewModel.importGroupFiles(groupId, uris)
    }

    LaunchedEffect(Unit) {
        viewModel.refreshSkills()
        viewModel.refreshProviders()
    }
    LaunchedEffect(message) {
        message?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.clearMessage()
        }
    }
    // 群聊详情打开状态上报主导航：详情隐藏主底部栏（与对话详情同规则），列表显示。
    LaunchedEffect(selectedGroup?.id) {
        onDetailOpenChanged(selectedGroup != null)
    }
    DisposableEffect(Unit) {
        onDispose { onDetailOpenChanged(false) }
    }
    LaunchedEffect(snapshot.groups, selectedGroupId) {
        // 选中群已不存在（含删掉最后一个群、groups 变空）即清残留；
        // 此前要求 groups 非空，删最后群时 selectedGroupId 永久残留。
        if (selectedGroupId != null && selectedGroup == null) {
            viewModel.selectGroup(null)
        }
    }
    BackHandler(enabled = selectedGroup != null) {
        if (groupMenuDrawerState.isOpenOrOpening) {
            groupMenuScope.launch { groupMenuDrawerState.close() }
        } else {
            viewModel.selectGroup(null)
        }
    }

    // 群信息右侧抽屉：手势滑开禁用（避免与全局右抽屉/文本选择抢手势），
    // 只由右上角菜单按钮打开；打开后可拖拽/点遮罩/返回键关闭。
    val groupMenuDrawerWidth = minOf(
        (LocalConfiguration.current.screenWidthDp * 0.92f).dp,
        440.dp
    )
    EndModalDrawer(
        state = groupMenuDrawerState,
        gesturesEnabled = false,
        drawerWidth = groupMenuDrawerWidth,
        paneTitle = stringResource(R.string.group_chat_manage_menu),
        drawerContent = {
            selectedGroup?.let { group ->
                GroupChatMenuDrawer(
                    group = group,
                    agents = snapshot.agents,
                    busyAgentIds = streaming.values.filter { it.groupId == group.id }
                        .map { it.agentId }.toSet(),
                    onOpenSettings = {
                        groupMenuScope.launch {
                            groupMenuDrawerState.close()
                            editingGroup = group
                        }
                    },
                    onOpenAnnouncement = {
                        groupMenuScope.launch {
                            groupMenuDrawerState.close()
                            announcementDraft = group.announcement
                            showAnnouncementSheet = true
                        }
                    },
                    onOpenFiles = {
                        groupMenuScope.launch {
                            groupMenuDrawerState.close()
                            showGroupFilesSheet = true
                        }
                    },
                    onOpenCommander = {
                        groupMenuScope.launch {
                            groupMenuDrawerState.close()
                            showCommanderSheet = true
                        }
                    },
                    onOpenRemoveMember = {
                        groupMenuScope.launch {
                            groupMenuDrawerState.close()
                            showRemoveMemberSheet = true
                        }
                    },
                    onOpenAddMember = {
                        groupMenuScope.launch {
                            groupMenuDrawerState.close()
                            showAddMemberSheet = true
                        }
                    },
                    onDismiss = { groupMenuScope.launch { groupMenuDrawerState.close() } }
                )
            }
        }
    ) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            if (selectedGroup != null) {
                GroupChatTopBar(
                    title = selectedGroup.name,
                    subtitle = stringResource(R.string.group_chat_member_count, selectedGroup.memberIds.size),
                    avatar = selectedGroup.avatar,
                    avatarColor = selectedGroup.colorArgb,
                    avatarImagePath = selectedGroup.avatarImagePath,
                    onBack = { viewModel.selectGroup(null) },
                    actions = {
                        IconButton(onClick = { groupMenuScope.launch { groupMenuDrawerState.open() } }) {
                            Icon(
                                imageVector = FeatherIcons.Menu,
                                contentDescription = stringResource(R.string.group_chat_manage_menu),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                )
            } else {
                GroupChatTopBar(
                    title = stringResource(R.string.group_chat_title),
                    subtitle = stringResource(R.string.group_chat_list_subtitle),
                    onBack = onNavigateBack,
                    actions = {
                        IconButton(onClick = { editingUserProfile = snapshot.userProfile }) {
                            Icon(
                                imageVector = FeatherIcons.Edit2,
                                contentDescription = stringResource(R.string.group_chat_user_profile_title),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = { editingGroup = newGroupDraft(snapshot) }) {
                            Icon(
                                imageVector = FeatherIcons.Plus,
                                contentDescription = stringResource(R.string.group_chat_new_group),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                )
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (selectedGroup == null) {
                GroupChatList(
                    snapshot = snapshot,
                    onOpenGroup = { viewModel.selectGroup(it.id) },
                    onCreateGroup = { editingGroup = newGroupDraft(snapshot) }
                )
            } else {
                val group = selectedGroup
                GroupChatConversation(
                    group = group,
                    snapshot = snapshot,
                    streaming = streaming.values.filter { it.groupId == group.id },
                    busy = group.id in busyGroups,
                    queuedCount = queuedByGroup[group.id] ?: 0,
                    inputText = inputText,
                    onInputChange = viewModel::updateInput,
                    onMention = viewModel::appendMention,
                    onSend = viewModel::sendMessage,
                    onStop = viewModel::stop
                )
            }
        }
    }
    }

    editingGroup?.let { group ->
        GroupEditorSheet(
            group = group,
            isNew = snapshot.groups.none { it.id == group.id },
            agents = snapshot.agents,
            onGroupChange = { editingGroup = it },
            onDismiss = { editingGroup = null },
            onSave = {
                viewModel.saveGroup(group) { editingGroup = null }
            },
            onDelete = {
                viewModel.deleteGroup(group.id)
                editingGroup = null
            },
            onEditAgent = {
                agentToEdit = it
                showAgentEditor = true
            },
            onCreateAgent = {
                agentToEdit = null
                showAgentEditor = true
            },
            onMembersChanged = { updated ->
                // 只改草稿，点保存才落盘；取消编辑不生效。
                editingGroup = updated
            }
        )
    }

    editingUserProfile?.let { profile ->
        UserProfileEditorSheet(
            profile = profile,
            onProfileChange = { editingUserProfile = it },
            onDismiss = { editingUserProfile = null },
            onSave = {
                viewModel.saveUserProfile(profile) { editingUserProfile = null }
            }
        )
    }

    if (showAnnouncementSheet) {
        selectedGroup?.let { group ->
            GroupAnnouncementSheet(
                announcement = announcementDraft,
                onAnnouncementChange = { announcementDraft = it },
                onDismiss = { showAnnouncementSheet = false },
                onSave = {
                    viewModel.updateGroupAnnouncement(group.id, announcementDraft) {
                        showAnnouncementSheet = false
                    }
                },
                onClear = {
                    viewModel.updateGroupAnnouncement(group.id, "") {
                        showAnnouncementSheet = false
                    }
                }
            )
        }
    }

    if (showGroupFilesSheet) {
        selectedGroup?.let { group ->
            GroupFilesSheet(
                group = group,
                files = group.files,
                onUpload = {
                    pendingFileUploadGroupId = group.id
                    groupFilePicker.launch(arrayOf("*/*"))
                },
                onOpen = { file -> openGroupFile(context, file) },
                onDelete = { file -> viewModel.removeGroupFile(group.id, file.id) },
                onDismiss = { showGroupFilesSheet = false }
            )
        }
    }

    if (showAddMemberSheet) {
        selectedGroup?.let { group ->
            GroupAddMemberSheet(
                group = group,
                agents = snapshot.agents,
                onAdd = { agent -> viewModel.addMemberToGroup(group.id, agent.id) },
                onDismiss = { showAddMemberSheet = false }
            )
        }
    }

    if (showCommanderSheet) {
        selectedGroup?.let { group ->
            GroupCommanderSheet(
                group = group,
                agents = snapshot.agents,
                onSelect = { agent ->
                    viewModel.setGroupCommander(group.id, agent.id)
                    showCommanderSheet = false
                },
                onDismiss = { showCommanderSheet = false }
            )
        }
    }

    if (showRemoveMemberSheet) {
        selectedGroup?.let { group ->
            GroupRemoveMemberSheet(
                group = group,
                agents = snapshot.agents,
                onRemove = { agent ->
                    viewModel.removeMemberFromGroup(group.id, agent.id)
                },
                onDismiss = { showRemoveMemberSheet = false }
            )
        }
    }

    if (showAgentEditor) {
        AgentEditorSheet(
            initial = agentToEdit,
            skills = skills,
            providers = providers,
            onDismiss = {
                showAgentEditor = false
                agentToEdit = null
            },
            onSave = { profile ->
                viewModel.saveAgent(profile) { saved ->
                    editingGroup?.let { draft ->
                        if (saved.id !in draft.memberIds) {
                            editingGroup = draft.copy(
                                memberIds = draft.memberIds + saved.id,
                                commanderId = draft.commanderId.ifBlank { saved.id }
                            )
                        }
                    }
                    showAgentEditor = false
                    agentToEdit = null
                }
            },
            onDelete = if (agentToEdit != null && agentToEdit?.builtin == false) {
                { profile ->
                    viewModel.deleteAgent(profile.id)
                    showAgentEditor = false
                    agentToEdit = null
                }
            } else null
        )
    }
}

private fun newGroupDraft(snapshot: GroupChatSnapshot): GroupChat {
    val builtins = snapshot.agents.filter { it.builtin }
    val memberIds = builtins.take(4).map { it.id }
    val now = System.currentTimeMillis()
    return GroupChat(
        id = UUID.randomUUID().toString(),
        name = "",
        avatar = "",
        commanderId = builtins.firstOrNull()?.id.orEmpty(),
        memberIds = memberIds,
        createdAt = now,
        updatedAt = now
    )
}

@Composable
private fun GroupChatTopBar(
    title: String,
    subtitle: String?,
    avatar: String? = null,
    avatarColor: Int = 0,
    avatarImagePath: String? = null,
    onBack: () -> Unit,
    actions: @Composable () -> Unit
) {
    // 顶栏跟随全局材质：全局液态玻璃真折射 / 全局 MIUI 微染，此前恒实心背景色。
    Box(
        modifier = Modifier.globalTopBarSurface()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = Spacing.sm, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = FeatherIcons.ArrowLeft,
                    contentDescription = stringResource(R.string.common_back),
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
            if (avatar != null) {
                GroupAvatar(avatar, avatarColor, size = 32.dp, imagePath = avatarImagePath)
                Spacer(Modifier.width(Spacing.sm))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            actions()
        }
    }
}

@Composable
private fun GroupChatList(
    snapshot: GroupChatSnapshot,
    onOpenGroup: (GroupChat) -> Unit,
    onCreateGroup: () -> Unit
) {
    val groups = remember(snapshot.groups) { snapshot.groups.sortedByDescending { it.updatedAt } }
    if (groups.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = stringResource(R.string.group_chat_no_groups),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.padding(top = Spacing.xs))
                Box(
                    modifier = Modifier
                        .globalCardSurface(
                            RoundedCornerShape(globalCardCornerDp(10f).dp),
                            MaterialTheme.colorScheme.primaryContainer,
                            // 白字语义面：MIUI 中性覆盖会变白卡白字
                            semanticSurface = true
                        )
                        .clickable(onClick = onCreateGroup)
                ) {
                    Text(
                        text = stringResource(R.string.group_chat_new_group),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)
                    )
                }
            }
        }
        return
    }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val navigationBarInset = with(density) {
        WindowInsets.navigationBars.getBottom(density).toDp()
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Spacing.lg,
            end = Spacing.lg,
            top = Spacing.sm,
            // 本页 Scaffold 清零了 contentWindowInsets：列表页主底部胶囊可见，
            // 末项按胶囊占高避让（已含系统导航条）；栏隐藏时退回系统导航条避让。
            bottom = Spacing.xl + maxOf(navigationBarInset, LocalBottomBarClearance.current)
        ),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        items(groups, key = { it.id }) { group ->
            val lastMessage = snapshot.messages[group.id]?.lastOrNull()
            val members = group.memberIds.mapNotNull { id -> snapshot.agents.firstOrNull { it.id == id } }
            GroupChatCard(
                group = group,
                members = members,
                lastMessage = lastMessage,
                onClick = { onOpenGroup(group) }
            )
        }
    }
}

@Composable
private fun GroupChatCard(
    group: GroupChat,
    members: List<GroupAgentProfile>,
    lastMessage: GroupChatMessage?,
    onClick: () -> Unit
) {
    // 群列表卡接入全局卡面：全局液态玻璃真折射 / 全局 MIUI 微染柔影，
    // 此前恒 cardSurface 实心面，开全局玻璃仍是毛玻璃白卡。
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .globalCardSurface(
                RoundedCornerShape(globalCardCornerDp(14f).dp),
                MaterialTheme.semanticColors.cardSurface
            )
            .clickable(onClick = onClick)
            .padding(Spacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            GroupAvatar(group.avatar, group.colorArgb, size = 48.dp, imagePath = group.avatarImagePath)
            Spacer(Modifier.width(Spacing.md))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = group.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.padding(top = 2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    members.take(4).forEach { member ->
                        Box(modifier = Modifier.padding(end = 2.dp)) {
                            GroupAvatar(member.avatar, member.colorArgb, size = 18.dp, imagePath = member.avatarImagePath)
                        }
                    }
                    Spacer(Modifier.width(Spacing.xs))
                    Text(
                        text = stringResource(R.string.group_chat_member_count, group.memberIds.size),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (lastMessage != null) {
                    Text(
                        text = "${lastMessage.senderName.ifBlank { stringResource(R.string.group_chat_system) }}: ${lastMessage.content}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
    }
}

@Composable
private fun GroupChatConversation(
    group: GroupChat,
    snapshot: GroupChatSnapshot,
    streaming: List<GroupAgentStreamingState>,
    busy: Boolean,
    queuedCount: Int,
    inputText: String,
    onInputChange: (String) -> Unit,
    onMention: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit
) {
    val messages = snapshot.messages[group.id].orEmpty()
    val members = group.memberIds.mapNotNull { id -> snapshot.agents.firstOrNull { it.id == id } }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = (messages.size + streaming.size - 1).coerceAtLeast(0)
    )
    val markdownCache = remember(group.id) { MarkdownRenderCache() }
    val totalCount = messages.size + streaming.size
    val streamingChars = streaming.sumOf { it.content.length }
    // 贴底跟随与主对话同规则：手指落下/开始拖拽即暂停，流式增长与新消息
    // 不强制拉回；只有用户本来停在底部跟随中才滚底，松手停稳在底部才恢复。
    // 此前 nearBottom 取「最后可见项在末尾 3 项内」，长消息时用户已上滑翻看
    // 仍被判 nearBottom，流式每变一个字就 scrollToItem 抢回底部、无法上滑；
    // 且 scrollToItem 不带 offset，长总结只对齐顶部、底部永远看不到。
    var followBottom by remember(group.id) { mutableStateOf(true) }
    var pointerDown by remember(group.id) { mutableStateOf(false) }
    fun isAtBottom(): Boolean {
        val layout = listState.layoutInfo
        val lastVisible = layout.visibleItemsInfo.lastOrNull() ?: return false
        // 与主对话一致：不拿 canScrollForward == false 当到底，布局残留帧会误判
        // 恢复跟随、把翻看历史的用户拽回底部。只认最后一项停在视口底内。
        return lastVisible.index >= layout.totalItemsCount - 1 &&
            lastVisible.offset + lastVisible.size <= layout.viewportEndOffset + 2
    }
    LaunchedEffect(listState, group.id) {
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) followBottom = false
        }
    }
    LaunchedEffect(listState, group.id) {
        snapshotFlow { pointerDown to listState.isScrollInProgress }
            .collect { (down, scrolling) ->
                if (!down && !scrolling) {
                    // 手势收尾才判定恢复跟随，不常驻监测 isAtBottom，
                    // 避免完成总结后高度变化误判、把翻看历史的用户拉回。
                    kotlinx.coroutines.delay(150)
                    if (!pointerDown && !listState.isScrollInProgress) {
                        followBottom = isAtBottom()
                    }
                }
            }
    }
    LaunchedEffect(group.id, totalCount, streamingChars) {
        if (totalCount > 0 && followBottom && !pointerDown && !listState.isScrollInProgress) {
            listState.scrollToItem(totalCount - 1, Int.MAX_VALUE)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            // IME inset 本身含导航栏区域：取 ime 与导航栏的并集（max），
            // 输入栏不再叠 navigationBarsPadding，键盘上方不多垫一截。
            .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
            .then(
                // 自定义背景/全局玻璃时消息区加磨砂底保可读（与主对话一致），
                // 此前群聊消息直接压背景图、长回复看不清。
                if (MaterialTheme.colorScheme.background.alpha < 1f) {
                    Modifier.background(
                        MaterialTheme.colorScheme.surface.copy(alpha = 0.32f)
                    )
                } else Modifier
            )
    ) {
        // QQ 群式成员头像行：头像 + 昵称 + 在线/忙碌/停用状态点，点击 @ 该成员。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg, vertical = Spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            members.forEach { member ->
                val busyMember = streaming.any { it.agentId == member.id }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .width(56.dp)
                        .globalCardSurface(
                            RoundedCornerShape(globalCardCornerDp(16f).dp),
                            MaterialTheme.semanticColors.cardSurface
                        )
                        .clickable { if (member.enabled) onMention(member.name) }
                        .padding(vertical = Spacing.xs)
                ) {
                    Box {
                        GroupAvatar(member.avatar, member.colorArgb, size = 40.dp, imagePath = member.avatarImagePath)
                        Surface(
                            shape = CircleShape,
                            color = when {
                                !member.enabled -> MaterialTheme.colorScheme.outline
                                busyMember -> MaterialTheme.colorScheme.tertiary
                                else -> MaterialTheme.colorScheme.primary
                            },
                            modifier = Modifier
                                .size(11.dp)
                                .align(Alignment.BottomEnd)
                        ) {}
                    }
                    Text(
                        text = member.name,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        if (group.announcement.isNotBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.xs)
                    .globalCardSurface(
                        RoundedCornerShape(globalCardCornerDp(12f).dp),
                        MaterialTheme.colorScheme.surfaceVariant
                    )
            ) {
                Text(
                    text = stringResource(R.string.group_chat_announcement_strip, group.announcement),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs)
                )
            }
        }
        if (messages.isEmpty() && streaming.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(R.string.group_chat_no_messages),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth()
                    .pointerInput(listState) {
                        awaitEachGesture {
                            awaitFirstDown(
                                requireUnconsumed = false,
                                pass = PointerEventPass.Initial
                            )
                            pointerDown = true
                            followBottom = false
                            try {
                                do {
                                    val event = awaitPointerEvent(PointerEventPass.Final)
                                } while (event.changes.any { it.pressed })
                            } finally {
                                pointerDown = false
                            }
                        }
                    },
                contentPadding = PaddingValues(horizontal = Spacing.lg, vertical = Spacing.sm),
                verticalArrangement = Arrangement.spacedBy(Spacing.md)
            ) {
                items(messages, key = { it.id }) { message ->
                    GroupChatMessageRow(
                        message = message,
                        group = group,
                        userProfile = snapshot.userProfile,
                        markdownCache = markdownCache,
                        showAvatarNickname = snapshot.settings.showAvatarNickname
                    )
                }
                items(streaming, key = { "streaming:${it.agentId}" }) { state ->
                    GroupChatStreamingRow(state, group, markdownCache)
                }
            }
        }

        GroupChatInputBar(
            members = members,
            inputText = inputText,
            busy = busy,
            queuedCount = queuedCount,
            onInputChange = onInputChange,
            onMention = onMention,
            onSend = {
                // 自己发送恢复贴底跟随，新消息滚到底；他人/流式消息不强制拉回。
                followBottom = true
                onSend()
            },
            onStop = onStop
        )
    }
}

private fun openGroupFile(context: Context, file: GroupChatFile) {
    val local = File(file.path)
    // path 来自 state.json，可被恢复包/篡改污染：只打开群文件根目录内
    // 的文件，目录外路径一律拒绝分享给其它应用（防任意文件外发）。
    val groupFilesRoot = File(File(context.filesDir, "hulicode"), "group_chat_files")
    if (!isPathUnderRoot(file.path, groupFilesRoot)) {
        Toast.makeText(context, context.getString(R.string.chat_open_file_unshareable), Toast.LENGTH_SHORT).show()
        return
    }
    if (!local.isFile) {
        Toast.makeText(context, context.getString(R.string.chat_open_file_missing), Toast.LENGTH_SHORT).show()
        return
    }
    val uri = runCatching {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", local)
    }.getOrNull()
    if (uri == null) {
        Toast.makeText(context, context.getString(R.string.chat_open_file_unshareable), Toast.LENGTH_SHORT).show()
        return
    }
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, file.mimeType.ifBlank { "*/*" })
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    runCatching { context.startActivity(intent) }.onFailure {
        Toast.makeText(context, context.getString(R.string.chat_open_file_no_app), Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun GroupChatMessageRow(
    message: GroupChatMessage,
    group: GroupChat,
    userProfile: GroupChatUserProfile,
    markdownCache: MarkdownRenderCache,
    showAvatarNickname: Boolean = true
) {
    when (message.role) {
        GroupMessageRole.SYSTEM -> {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    text = message.content,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .globalCardSurface(
                            RoundedCornerShape(globalCardCornerDp(12f).dp),
                            MaterialTheme.colorScheme.surfaceVariant
                        )
                        .padding(horizontal = Spacing.md, vertical = 4.dp)
                )
            }
        }
        GroupMessageRole.USER -> {
            val isLocalUser = message.senderId == LOCAL_USER_SENDER_ID
            val displayName = if (isLocalUser) {
                userProfile.name.ifBlank { stringResource(R.string.group_chat_you) }
            } else {
                message.senderName.ifBlank { stringResource(R.string.group_chat_you) }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.Top
            ) {
                Column(
                    horizontalAlignment = Alignment.End,
                    modifier = Modifier.weight(1f, fill = false).widthIn(max = 300.dp)
                ) {
                    if (showAvatarNickname) {
                        Text(
                            text = displayName,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.padding(top = 2.dp))
                    }
                    Box(
                        modifier = Modifier.globalCardSurface(
                            RoundedCornerShape(globalCardCornerDp(14f).dp),
                            MaterialTheme.colorScheme.primaryContainer,
                            tintColor = MaterialTheme.colorScheme.primary,
                            // 自己气泡白字：MIUI 带 tint 中性覆盖会变浅灰底白字
                            semanticSurface = true
                        )
                    ) {
                        Text(
                            text = message.content,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)
                        )
                    }
                }
                if (isLocalUser && showAvatarNickname) {
                    Spacer(Modifier.width(Spacing.sm))
                    GroupAvatar(
                        avatar = userProfile.avatar,
                        colorArgb = userProfile.colorArgb,
                        size = 32.dp,
                        imagePath = userProfile.avatarImagePath
                    )
                }
            }
        }
        GroupMessageRole.AGENT -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top
            ) {
                if (showAvatarNickname) {
                    GroupAvatar(
                        avatar = message.senderAvatar,
                        colorArgb = message.senderColorArgb,
                        size = 32.dp,
                        imagePath = message.senderAvatarImagePath
                    )
                    Spacer(Modifier.width(Spacing.sm))
                }
                Column(modifier = Modifier.weight(1f)) {
                    if (showAvatarNickname) Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = message.senderName,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (message.senderId != null && message.senderId == group.commanderId) {
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.group_chat_commander_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    Spacer(Modifier.padding(top = 2.dp))
                    Box(
                        modifier = Modifier
                            .widthIn(max = 320.dp)
                            .globalCardSurface(
                                RoundedCornerShape(globalCardCornerDp(14f).dp),
                                MaterialTheme.semanticColors.cardSurface
                            )
                    ) {
                        MarkdownContent(
                            text = message.content,
                            color = MaterialTheme.colorScheme.onSurface,
                            cache = markdownCache,
                            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupChatStreamingRow(
    state: GroupAgentStreamingState,
    group: GroupChat,
    markdownCache: MarkdownRenderCache
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top
    ) {
        GroupAvatar(state.avatar, state.colorArgb, size = 32.dp, imagePath = state.avatarImagePath)
        Spacer(Modifier.width(Spacing.sm))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = state.name,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (state.agentId == group.commanderId) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.group_chat_commander_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            val activityText = state.activity?.let {
                stringResource(R.string.group_chat_using_tool, it)
            }
            if (state.content.isBlank()) {
                Text(
                    text = activityText ?: stringResource(R.string.group_chat_thinking),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            } else {
                Spacer(Modifier.padding(top = 2.dp))
                // 流式气泡此前裸 Markdown 直接压背景图；与落库气泡同走全局卡面。
                Box(
                    modifier = Modifier
                        .widthIn(max = 320.dp)
                        .globalCardSurface(
                            RoundedCornerShape(globalCardCornerDp(14f).dp),
                            MaterialTheme.semanticColors.cardSurface
                        )
                ) {
                    MarkdownContent(
                        text = state.content,
                        color = MaterialTheme.colorScheme.onSurface,
                        cache = markdownCache,
                        modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)
                    )
                }
                if (activityText != null) {
                    Text(
                        text = activityText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun GroupChatInputBar(
    members: List<GroupAgentProfile>,
    inputText: String,
    busy: Boolean,
    queuedCount: Int,
    onInputChange: (String) -> Unit,
    onMention: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm)
            .globalCardSurface(
                RoundedCornerShape(globalCardCornerDp(20f).dp),
                MaterialTheme.colorScheme.surface
            )
            .padding(horizontal = Spacing.md, vertical = Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        val mentionAllLabel = stringResource(R.string.group_chat_mention_all)
        // 输入 @ 时弹出成员选择（按已输入片段过滤），点选插入 @昵称。
        val mentionQuery = inputText.substringAfterLast('@', "")
            .takeIf { inputText.contains('@') && !it.contains(' ') && !it.contains('\n') }
        if (mentionQuery != null) {
            val candidates = members.filter {
                mentionQuery.isEmpty() || it.name.contains(mentionQuery, ignoreCase = true)
            }
            // 输入 @ 时下拉首项给 @全体（此前只有成员，@全体只能去点下方 chip 行），
            // 片段与「全体」不匹配时不显示。
            val showMentionAll = mentionAllLabel.contains(mentionQuery, ignoreCase = true)
            if (candidates.isNotEmpty() || showMentionAll) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (showMentionAll) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .globalCardSurface(
                                    RoundedCornerShape(globalCardCornerDp(10f).dp),
                                    MaterialTheme.colorScheme.primaryContainer
                                )
                                .clickable { onMention(mentionAllLabel) }
                        ) {
                            Text(
                                text = "@$mentionAllLabel",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(
                                    horizontal = Spacing.sm,
                                    vertical = 6.dp
                                )
                            )
                        }
                    }
                    candidates.take(6).forEach { member ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .globalCardSurface(
                                    RoundedCornerShape(globalCardCornerDp(10f).dp),
                                    MaterialTheme.colorScheme.surfaceVariant
                                )
                                .clickable { onMention(member.name) }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                GroupAvatar(member.avatar, member.colorArgb, size = 28.dp, imagePath = member.avatarImagePath)
                                Spacer(Modifier.width(Spacing.sm))
                                Text(
                                    text = "@${member.name}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MentionChip(
                text = "@$mentionAllLabel",
                onClick = { onMention(mentionAllLabel) }
            )
            members.forEach { member ->
                MentionChip(
                    text = "@${member.name}",
                    onClick = { onMention(member.name) }
                )
            }
        }
        if (busy) {
            // 停止是独立小按钮，不占用发送键：运行中仍可 @成员/@全体 继续发送（排队处理）。
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    onClick = onStop,
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = FeatherIcons.Square,
                            contentDescription = stringResource(R.string.group_chat_stop),
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = stringResource(R.string.group_chat_stop),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
                if (queuedCount > 0) {
                    Text(
                        text = stringResource(R.string.group_chat_queued, queuedCount),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            AppTextField(
                value = inputText,
                onValueChange = onInputChange,
                placeholder = stringResource(R.string.group_chat_input_placeholder),
                modifier = Modifier.weight(1f),
                singleLine = false,
                maxLines = 4,
                minLines = 1,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        if (inputText.isNotBlank()) onSend()
                    }
                )
            )
            Surface(
                onClick = { if (inputText.isNotBlank()) onSend() },
                enabled = inputText.isNotBlank(),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.size(44.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = FeatherIcons.ArrowUp,
                        contentDescription = stringResource(R.string.group_chat_send),
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun MentionChip(
    text: String,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .globalCardSurface(
                RoundedCornerShape(globalCardCornerDp(16f).dp),
                MaterialTheme.colorScheme.surfaceVariant
            )
            .clickable(onClick = onClick)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 6.dp)
        )
    }
}
