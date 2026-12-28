package com.hulicode.feature.workspace.presentation.remote

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.rememberModalBottomSheetState
import com.hulicode.core.ui.AppSwitch
import com.hulicode.feature.workspace.domain.UriPathResolver
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.hulicode.core.ui.AppTextField
import com.hulicode.feature.execution.domain.RemoteSshConnection
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.sp
import com.hulicode.core.ui.rememberSheetFlingFix
import com.hulicode.feature.execution.domain.SshLoginKey
import com.hulicode.feature.workspace.domain.model.RemoteConnection
import com.hulicode.feature.workspace.domain.model.RemoteMount
import com.hulicode.feature.workspace.domain.model.RemoteProtocol
import com.hulicode.feature.execution.domain.RemoteAuth
import com.hulicode.R
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.Eye
import compose.icons.feathericons.EyeOff
import compose.icons.feathericons.Folder

/** 弹窗内统一输入框：使用全局 AppTextField 组件。 */
@Composable
private fun SheetOutlinedTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: @Composable (() -> Unit)?,
    modifier: Modifier = Modifier,
    singleLine: Boolean = true,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    placeholder: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None
) {
    AppTextField(
        value = value,
        onValueChange = onValueChange,
        labelComposable = label,
        singleLine = singleLine,
        modifier = modifier,
        enabled = enabled,
        readOnly = readOnly,
        placeholderComposable = placeholder,
        trailingIcon = trailingIcon,
        visualTransformation = visualTransformation
    )
}

/** 弹窗顶部居中标题：与容器镜像弹窗一致的结构。 */
@Composable
private fun SheetTitle(text: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Spacer(modifier = Modifier.size(36.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.titleMedium.copy(
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp
            ),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.size(36.dp))
    }
}

/** 紧凑分段选择器：样式与 MCP 编辑弹窗的分段控件一致（无额外外边距）。 */
@Composable
private fun CompactSegments(
    selected: Int,
    onSelect: (Int) -> Unit,
    tabs: List<String>,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                RoundedCornerShape(12.dp)
            )
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        tabs.forEachIndexed { index, title ->
            val isSelected = index == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (isSelected) MaterialTheme.colorScheme.surface else Color.Transparent)
                    .clickable { onSelect(index) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                    ),
                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** 弹窗底部固定保存按钮：全宽 44dp + Check 图标 + 加粗文字，样式与 MCP 编辑弹窗一致。 */
@Composable
private fun SheetSaveButton(
    text: String,
    enabled: Boolean,
    loading: Boolean = false,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(top = 12.dp, bottom = 24.dp)
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Button(
            enabled = enabled,
            onClick = onClick,
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp),
            shape = RoundedCornerShape(12.dp)
        ) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary
                )
            } else {
                Icon(FeatherIcons.Check, contentDescription = null, modifier = Modifier.size(18.dp))
            }
            Spacer(modifier = Modifier.width(8.dp))
            Text(text, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddRemoteConnectionDialog(
    initialConnection: RemoteConnection? = null,
    loginKeys: List<SshLoginKey> = emptyList(),
    pendingHostKey: PendingHostKeyConfirmation? = null,
    onConfirmHostKey: () -> Unit = {},
    onRejectHostKey: () -> Unit = {},
    pendingFtpPlaintext: PendingFtpPlaintextConfirmation? = null,
    onConfirmFtpPlaintext: () -> Unit = {},
    onRejectFtpPlaintext: () -> Unit = {},
    onDismiss: () -> Unit,
    onAdd: (String, String, String, String, RemoteAuth, RemoteProtocol, (Boolean, String?) -> Unit) -> Unit,
    onTestConnection: (String, String, String, RemoteAuth, RemoteProtocol, (Boolean, String) -> Unit) -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var name by remember(initialConnection) { mutableStateOf(initialConnection?.name ?: "") }
    var host by remember(initialConnection) { mutableStateOf(initialConnection?.host ?: "") }
    var port by remember(initialConnection) { mutableStateOf(initialConnection?.port?.toString() ?: "22") }
    var username by remember(initialConnection) { mutableStateOf(initialConnection?.username ?: "") }
    var password by remember(initialConnection) { mutableStateOf(initialConnection?.password ?: "") }
    var passwordVisible by remember { mutableStateOf(false) }
    var protocol by remember(initialConnection) { mutableStateOf(initialConnection?.protocol ?: RemoteProtocol.SSH) }
    var isTesting by remember { mutableStateOf(false) }
    var isSaving by remember { mutableStateOf(false) }
    var authMethod by remember(initialConnection) {
        mutableStateOf(
            when (initialConnection?.authType) {
                "key" -> 1
                "none" -> 2
                else -> 0
            }
        )
    }
    var instaboxCommand by remember { mutableStateOf("") }
    var instaboxToken by remember(initialConnection) {
        mutableStateOf(initialConnection?.takeIf { it.authType == "none" }?.password.orEmpty())
    }
    var instaboxTokenVisible by remember { mutableStateOf(false) }
    var selectedKeyId by remember(initialConnection) {
        mutableStateOf(initialConnection?.authData?.let { path -> loginKeys.firstOrNull { it.path == path }?.id } ?: "")
    }
    var keyExpanded by remember { mutableStateOf(false) }
    var keyContent by remember(initialConnection) { mutableStateOf("") }
    var keyPassphrase by remember(initialConnection) { mutableStateOf("") }
    var keyPassphraseVisible by remember { mutableStateOf(false) }
    val selectedSavedKey = loginKeys.firstOrNull { it.id == selectedKeyId }
    val trimmedKeyContent = keyContent.trim()
    val keyContentInvalid = selectedSavedKey == null && trimmedKeyContent.isNotEmpty() && !trimmedKeyContent.contains("PRIVATE KEY")
    val keyReady = selectedSavedKey != null ||
        (trimmedKeyContent.isNotEmpty() && !keyContentInvalid)
    LaunchedEffect(loginKeys, initialConnection) {
        if (selectedKeyId.isBlank() && keyContent.isBlank()) {
            initialConnection?.takeIf { it.authType == "key" }?.authData?.let { path ->
                loginKeys.firstOrNull { it.path == path }?.let { selectedKeyId = it.id }
            }
        }
    }
    val currentAuth: RemoteAuth = when {
        protocol == RemoteProtocol.FTP -> RemoteAuth.Password(password)
        authMethod == 1 -> selectedSavedKey?.let { RemoteAuth.PrivateKey(it.path, it.passphrase) }
            ?: RemoteAuth.PrivateKey(
                privateKeyPath = "",
                passphrase = keyPassphrase.ifBlank { null },
                pemContent = trimmedKeyContent.takeIf { it.isNotEmpty() }
            )
        authMethod == 2 -> RemoteAuth.None(instaboxToken.trim())
        else -> RemoteAuth.Password(password)
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val configuration = LocalConfiguration.current
    val screenHeight = configuration.screenHeightDp.dp
    val flingFix = rememberSheetFlingFix(sheetState)

    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = { WindowInsets(0.dp) },
        dialogMaxWidth = 600.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = screenHeight * 0.88f)
        ) {
            SheetTitle(
                text = if (initialConnection != null) stringResource(R.string.remote_edit_connection) else stringResource(R.string.remote_add_connection)
            )

            CompactSegments(
                selected = when (protocol) {
                    RemoteProtocol.SSH -> 0
                    RemoteProtocol.SFTP -> 1
                    RemoteProtocol.FTP -> 2
                },
                onSelect = { index ->
                    val newProtocol = when (index) {
                        0 -> RemoteProtocol.SSH
                        1 -> RemoteProtocol.SFTP
                        else -> RemoteProtocol.FTP
                    }
                    // 端口仅在「空白或等于上一协议默认值」时跟随新协议默认值，用户自定义端口切换后保留
                    val oldDefaultPort = when (protocol) {
                        RemoteProtocol.SSH, RemoteProtocol.SFTP -> "22"
                        RemoteProtocol.FTP -> "21"
                    }
                    if (port.isBlank() || port == oldDefaultPort) {
                        port = when (newProtocol) {
                            RemoteProtocol.SSH, RemoteProtocol.SFTP -> "22"
                            RemoteProtocol.FTP -> "21"
                        }
                    }
                    protocol = newProtocol
                },
                tabs = listOf("SSH", "SFTP", "FTP"),
                modifier = Modifier.padding(horizontal = 20.dp)
            )

            Spacer(modifier = Modifier.height(10.dp))

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .nestedScroll(flingFix)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 8.dp)
                        .navigationBarsPadding(),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    SheetOutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text(stringResource(R.string.remote_connection_name_hint)) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    SheetOutlinedTextField(
                        value = host,
                        onValueChange = { host = it },
                        label = { Text(stringResource(R.string.remote_host_address)) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    SheetOutlinedTextField(value = port, onValueChange = { port = it.filter { char -> char.isDigit() }.take(5) }, label = { Text(stringResource(R.string.remote_port)) }, modifier = Modifier.fillMaxWidth())
                    SheetOutlinedTextField(value = username, onValueChange = { username = it }, label = { Text(stringResource(R.string.common_username)) }, modifier = Modifier.fillMaxWidth())
                    if (protocol == RemoteProtocol.FTP) {
                        Text(stringResource(R.string.ftp_plaintext_warning), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }

                    if (protocol != RemoteProtocol.FTP) {
                        SheetOutlinedTextField(
                            value = instaboxCommand,
                            onValueChange = { raw ->
                                instaboxCommand = raw
                                parseInstaBoxCommand(raw)?.let { (token, parsedHost, parsedPort) ->
                                    host = parsedHost
                                    port = parsedPort.toString()
                                    username = "instabox"
                                    instaboxToken = token
                                    authMethod = 2
                                    if (name.isBlank()) name = "InstaBox"
                                }
                            },
                            label = { Text(stringResource(R.string.remote_instabox_command)) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    // 仅 SSH / SFTP 支持密钥 / InstaBox token 认证；FTP 只有密码
                    if (protocol != RemoteProtocol.FTP) {
                        CompactSegments(
                            selected = authMethod,
                            onSelect = { authMethod = it },
                            tabs = listOf(
                                stringResource(R.string.remote_auth_password),
                                stringResource(R.string.remote_auth_key),
                                stringResource(R.string.remote_auth_token)
                            )
                        )
                    }

                    if (protocol != RemoteProtocol.FTP && authMethod == 1) {
                        if (loginKeys.isNotEmpty()) {
                            ExposedDropdownMenuBox(
                                expanded = keyExpanded,
                                onExpandedChange = { keyExpanded = !keyExpanded }
                            ) {
                                val selectedKeyName = selectedSavedKey?.name
                                    ?: stringResource(R.string.remote_key_manual_input)
                                SheetOutlinedTextField(
                                    value = selectedKeyName,
                                    onValueChange = {},
                                    readOnly = true,
                                    label = { Text(stringResource(R.string.remote_login_key)) },
                                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = keyExpanded) },
                                    modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                                )
                                ExposedDropdownMenu(
                                    expanded = keyExpanded,
                                    onDismissRequest = { keyExpanded = false },
                                    modifier = Modifier.background(MaterialTheme.colorScheme.surface)
                                ) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.remote_key_manual_input)) },
                                        onClick = {
                                            selectedKeyId = ""
                                            keyExpanded = false
                                        }
                                    )
                                    loginKeys.forEach { key ->
                                        DropdownMenuItem(
                                            text = { Text(key.name) },
                                            onClick = {
                                                selectedKeyId = key.id
                                                keyExpanded = false
                                            }
                                        )
                                    }
                                }
                            }
                        }
                        if (selectedSavedKey == null) {
                            AppTextField(
                                value = keyContent,
                                onValueChange = { keyContent = it },
                                label = stringResource(R.string.remote_key_content_label),
                                placeholder = stringResource(R.string.remote_key_content_placeholder),
                                singleLine = false,
                                minLines = 5,
                                maxLines = 10,
                                isError = keyContentInvalid,
                                supportingText = if (keyContentInvalid) {
                                    { Text(stringResource(R.string.ssh_login_key_paste_invalid)) }
                                } else null,
                                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                modifier = Modifier.fillMaxWidth()
                            )
                            AppTextField(
                                value = keyPassphrase,
                                onValueChange = { keyPassphrase = it },
                                label = stringResource(R.string.remote_key_passphrase),
                                singleLine = true,
                                visualTransformation = if (keyPassphraseVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    val image = if (keyPassphraseVisible) FeatherIcons.Eye else FeatherIcons.EyeOff
                                    IconButton(onClick = { keyPassphraseVisible = !keyPassphraseVisible }) {
                                        Icon(image, stringResource(R.string.remote_toggle_password), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    } else if (authMethod == 2) {
                        SheetOutlinedTextField(
                            value = instaboxToken,
                            onValueChange = { instaboxToken = it },
                            label = { Text(stringResource(R.string.remote_instabox_token)) },
                            modifier = Modifier.fillMaxWidth(),
                            visualTransformation = if (instaboxTokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                val image = if (instaboxTokenVisible) FeatherIcons.Eye else FeatherIcons.EyeOff
                                IconButton(onClick = { instaboxTokenVisible = !instaboxTokenVisible }) {
                                    Icon(image, stringResource(R.string.remote_toggle_password), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        )
                    } else {
                        SheetOutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text(stringResource(R.string.remote_password)) },
                            modifier = Modifier.fillMaxWidth(),
                            visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                val image = if (passwordVisible) FeatherIcons.Eye else FeatherIcons.EyeOff
                                IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                    Icon(image, stringResource(R.string.remote_toggle_password), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            isTesting = true
                            onTestConnection(host, port, username, currentAuth, protocol) { success, msg ->
                                isTesting = false
                                android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isTesting && !isSaving && host.isNotBlank() && username.isNotBlank() &&
                            (protocol == RemoteProtocol.FTP || authMethod == 0 || (authMethod == 1 && keyReady) ||
                                (authMethod == 2 && instaboxToken.isNotBlank()))
                    ) {
                        if (isTesting) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        } else {
                            Text(stringResource(R.string.remote_test_connection))
                        }
                    }

                }
            }

            SheetSaveButton(
                text = stringResource(if (initialConnection != null) R.string.common_save else R.string.common_add),
                enabled = !isSaving && name.isNotBlank() && host.isNotBlank() && username.isNotBlank() &&
                    (protocol == RemoteProtocol.FTP || authMethod == 0 || (authMethod == 1 && keyReady) ||
                        (authMethod == 2 && instaboxToken.isNotBlank())),
                loading = isSaving,
                onClick = {
                    isSaving = true
                    onAdd(name, host, port, username, currentAuth, protocol) { closeDialog, message ->
                        isSaving = false
                        if (!message.isNullOrBlank()) {
                            android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
                        }
                        if (closeDialog) onDismiss()
                    }
                }
            )

            // 主机密钥确认：独立弹窗，覆盖在编辑弹窗之上（首次连接/指纹变化时由测试连通性触发）
            pendingHostKey?.let { pending ->
                SshHostKeyConfirmDialog(
                    host = pending.host,
                    port = pending.port,
                    keyType = pending.keyType,
                    fingerprint = pending.fingerprint,
                    changed = pending.changed,
                    onConfirm = {
                        // ViewModel 保存指纹后会自动重试刚才的测试/保存请求，结果通过原回调返回。
                        onConfirmHostKey()
                    },
                    onReject = {
                        onRejectHostKey()
                        isTesting = false
                    }
                )
            }

            // 局域网 FTP 明文降级确认：服务器不支持 FTPS 时由测试连通性触发，
            // 用户明确确认前不发送口令。
            pendingFtpPlaintext?.let { pending ->
                AlertDialog(
                    onDismissRequest = {
                        onRejectFtpPlaintext()
                        isTesting = false
                    },
                    containerColor = MaterialTheme.colorScheme.surface,
                    title = { Text(stringResource(R.string.remote_ftp_plaintext_title)) },
                    text = {
                        Text(
                            stringResource(
                                R.string.remote_ftp_plaintext_message,
                                pending.host, pending.port
                            )
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = onConfirmFtpPlaintext) {
                            Text(stringResource(R.string.remote_ftp_plaintext_confirm))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = {
                            onRejectFtpPlaintext()
                            isTesting = false
                        }) {
                            Text(stringResource(R.string.common_cancel))
                        }
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddRemoteMountDialog(
    initialMount: RemoteMount? = null,
    connections: List<RemoteConnection>,
    workspaces: List<com.hulicode.core.workspace.model.Workspace>,
    mounts: List<RemoteMount> = emptyList(),
    onDismiss: () -> Unit,
    onAdd: (String, String, String, Boolean) -> Unit,
    onListDirectories: (String, String, (Boolean, List<String>, String) -> Unit) -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var selectedConnectionId by remember(initialMount) { mutableStateOf(initialMount?.connectionId ?: connections.firstOrNull()?.id ?: "") }
    var remotePath by remember(initialMount) { mutableStateOf(initialMount?.remotePath ?: "/") }

    var selectedWorkspacePath by remember(initialMount) { mutableStateOf(initialMount?.localMountPath ?: workspaces.firstOrNull()?.path ?: "") }
    var autoConnect by remember(initialMount) { mutableStateOf(initialMount?.autoConnect ?: true) }

    var connExpanded by remember { mutableStateOf(false) }
    var wsExpanded by remember { mutableStateOf(false) }
    var showBrowser by remember { mutableStateOf(false) }
    val selectedConnection = connections.find { it.id == selectedConnectionId }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val configuration = LocalConfiguration.current
    val screenHeight = configuration.screenHeightDp.dp
    val flingFix = rememberSheetFlingFix(sheetState)

    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = { WindowInsets(0.dp) },
        dialogMaxWidth = 600.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = screenHeight * 0.88f)
        ) {
            SheetTitle(
                text = if (initialMount != null) stringResource(R.string.remote_edit_workspace) else stringResource(R.string.remote_add_workspace)
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .nestedScroll(flingFix)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 8.dp)
                        .navigationBarsPadding(),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    ExposedDropdownMenuBox(
                        expanded = connExpanded,
                        onExpandedChange = { connExpanded = !connExpanded }
                    ) {
                        val selectedName = connections.find { it.id == selectedConnectionId }?.name ?: stringResource(R.string.remote_select_channel)
                        SheetOutlinedTextField(
                            value = selectedName,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text(stringResource(R.string.remote_link_channel)) },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = connExpanded) },
                            modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                        )
                        ExposedDropdownMenu(
                            expanded = connExpanded,
                            onDismissRequest = { connExpanded = false },
                            modifier = Modifier.background(MaterialTheme.colorScheme.surface)
                        ) {
                            connections.forEach { conn ->
                                DropdownMenuItem(
                                    text = { Text(conn.name) },
                                    onClick = {
                                        selectedConnectionId = conn.id
                                        connExpanded = false
                                    }
                                )
                            }
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SheetOutlinedTextField(
                            value = remotePath,
                            onValueChange = { remotePath = it },
                            label = { Text(stringResource(R.string.remote_target_dir)) },
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        IconButton(
                            onClick = { showBrowser = true },
                            enabled = selectedConnectionId.isNotEmpty()
                        ) {
                            Icon(FeatherIcons.Folder, contentDescription = stringResource(R.string.remote_browse_dir), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }

                    ExposedDropdownMenuBox(
                        expanded = wsExpanded,
                        onExpandedChange = { wsExpanded = !wsExpanded }
                    ) {
                        val selectedWsName = workspaces.find { it.path == selectedWorkspacePath }?.name ?: stringResource(R.string.remote_select_local_workspace)
                        SheetOutlinedTextField(
                            value = selectedWsName,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text(stringResource(R.string.remote_map_to_local)) },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = wsExpanded) },
                            modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                        )
                        ExposedDropdownMenu(
                            expanded = wsExpanded,
                            onDismissRequest = { wsExpanded = false },
                            modifier = Modifier.background(MaterialTheme.colorScheme.surface)
                        ) {
                            workspaces.forEach { ws ->
                                DropdownMenuItem(
                                    text = { Text(ws.name) },
                                    onClick = {
                                        selectedWorkspacePath = ws.path
                                        wsExpanded = false
                                    }
                                )
                            }
                        }
                    }

                    if (workspaces.isEmpty()) {
                        Text(stringResource(R.string.remote_no_local_workspace), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.remote_auto_connect_on_start), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                            Text(stringResource(R.string.remote_auto_connect_and_sync), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        AppSwitch(checked = autoConnect, onCheckedChange = { autoConnect = it })
                    }
                }
            }

            SheetSaveButton(
                text = stringResource(if (initialMount != null) R.string.common_save else R.string.remote_add_workspace),
                enabled = selectedWorkspacePath.isNotEmpty() && selectedConnectionId.isNotEmpty(),
                onClick = {
                    val duplicate = mounts.any {
                        it.id != initialMount?.id &&
                            it.connectionId == selectedConnectionId &&
                            it.remotePath == remotePath &&
                            it.localMountPath == selectedWorkspacePath
                    }
                    if (duplicate) {
                        android.widget.Toast.makeText(
                            context,
                            context.getString(R.string.remote_mount_already_exists),
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    } else {
                        onAdd(selectedConnectionId, remotePath, selectedWorkspacePath, autoConnect)
                    }
                }
            )
        }
    }

    if (showBrowser) {
        RemoteDirectoryBrowserDialog(
            connectionId = selectedConnectionId,
            initialPath = remotePath.ifBlank { "/" },
            onPathSelected = {
                remotePath = it
                showBrowser = false
            },
            onDismiss = { showBrowser = false },
            listDirectories = onListDirectories
        )
    }
}

@Composable
fun RemoteDirectoryBrowserDialog(
    connectionId: String,
    initialPath: String,
    onPathSelected: (String) -> Unit,
    onDismiss: () -> Unit,
    listDirectories: (String, String, (Boolean, List<String>, String) -> Unit) -> Unit
) {
    var currentPath by remember { mutableStateOf(if (initialPath.endsWith("/")) initialPath else "$initialPath/") }
    var directories by remember { mutableStateOf<List<String>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(currentPath) {
        isLoading = true
        error = null
        listDirectories(connectionId, currentPath) { success, dirs, msg ->
            isLoading = false
            if (success) {
                directories = dirs.sorted()
            } else {
                error = msg
            }
        }
    }

    AlertDialog(
        containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.remote_select_remote_dir)) },
        text = {
            Column(modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 400.dp)) {
                Text(stringResource(R.string.remote_current_path, currentPath), fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                val loadError = error
                if (isLoading) {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.CenterHorizontally))
                } else if (loadError != null) {
                    Text(stringResource(R.string.remote_load_failed, loadError), color = MaterialTheme.colorScheme.error)
                } else {
                    LazyColumn {
                        if (currentPath != "/") {
                            item {
                                TextButton(onClick = {
                                    val parent = currentPath.trimEnd('/').substringBeforeLast('/')
                                    currentPath = if (parent.isEmpty()) "/" else "$parent/"
                                }) {
                                    Icon(FeatherIcons.Folder, contentDescription = null)
                                    Spacer(Modifier.width(8.dp))
                                    Text(stringResource(R.string.remote_parent_dir))
                                }
                            }
                        }
                        items(directories) { dir ->
                            TextButton(onClick = {
                                currentPath = if (currentPath == "/") "/$dir/" else "$currentPath$dir/"
                            }) {
                                Icon(FeatherIcons.Folder, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(dir)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onPathSelected(currentPath) }) {
                Text(stringResource(R.string.remote_confirm_select))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}

/** 主机密钥确认弹窗：首次连接或已保存指纹变化时展示。 */
@Composable
internal fun SshHostKeyConfirmDialog(
    host: String,
    port: Int,
    keyType: String,
    fingerprint: String,
    changed: Boolean,
    onConfirm: () -> Unit,
    onReject: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onReject,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Text(
                stringResource(
                    if (changed) R.string.ssh_host_key_changed_title
                    else R.string.ssh_host_key_confirm_title
                )
            )
        },
        text = {
            Text(
                "$host:$port\n$keyType\n" +
                    stringResource(R.string.ssh_host_key_fingerprint_value, fingerprint)
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.ssh_host_key_trust))
            }
        },
        dismissButton = {
            TextButton(onClick = onReject) {
                Text(stringResource(R.string.ssh_host_key_reject))
            }
        }
    )
}

/**
 * 自动连接因主机指纹未确认而失败时，在全局弹出确认框；确认后保存指纹并立即重连。
 * 拒绝后不再自动重复弹窗，顶部「重连」会重新触发。
 */
@Composable
fun SshHostKeyDialogHost(connection: RemoteSshConnection) {
    val pending by connection.pendingHostKey.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    pending?.let { hostKey ->
        SshHostKeyConfirmDialog(
            host = hostKey.host,
            port = hostKey.port,
            keyType = hostKey.keyType,
            fingerprint = hostKey.fingerprint,
            changed = hostKey.changed,
            onConfirm = {
                connection.confirmPendingHostKey()
                scope.launch { connection.tryReconnectIfDisconnected() }
            },
            onReject = { connection.rejectPendingHostKey() }
        )
    }
}

/** 解析 InstaBox Dashboard 生成的 `ssh -p 2222 ibssh_xxx@ssh.instabox.sh` 连接命令。 */
private val INSTABOX_SSH_COMMAND = Regex(
    """ssh\s+(?:-p\s+(\d+)\s+)?(ibssh_[A-Za-z0-9]+)@([A-Za-z0-9._-]+)""",
    RegexOption.IGNORE_CASE
)

private fun parseInstaBoxCommand(raw: String): Triple<String, String, Int>? {
    val match = INSTABOX_SSH_COMMAND.find(raw.trim()) ?: return null
    val port = match.groupValues[1].toIntOrNull() ?: 2222
    return Triple(match.groupValues[2], match.groupValues[3], port)
}
