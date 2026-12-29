package com.hulicode.feature.settings.runtime

import com.hulicode.feature.agent.domain.tool.ToolResult
import com.hulicode.feature.execution.domain.ContainerSettings
import com.hulicode.feature.execution.domain.RemoteAuth
import com.hulicode.feature.execution.domain.RootfsSource
import com.hulicode.feature.execution.domain.SshLoginKeyStore
import com.hulicode.feature.imbridge.data.ImBridgeStore
import com.hulicode.feature.imbridge.domain.ChannelAccount
import com.hulicode.feature.imbridge.domain.ChannelKind
import com.hulicode.feature.imbridge.runtime.ImBridgeManager
import com.hulicode.feature.workspace.domain.model.RemoteConnection
import com.hulicode.feature.workspace.domain.model.RemoteProtocol
import com.hulicode.feature.workspace.domain.remote.ftp.FtpPlaintextConfirmationRequiredException
import com.hulicode.feature.workspace.domain.repository.HostKeyConfirmationRequiredException
import com.hulicode.feature.workspace.domain.repository.RemoteRepository
import dagger.Lazy
import kotlinx.coroutines.CancellationException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject

/**
 * appControl 的 IM 桥接账号与远程连接（SSH/SFTP/FTP 档案）动作。
 *
 * IM 账号的增删改、启停与各通道凭证保存全部走 [ImBridgeManager] 的既有
 * API（与设置页同一路径，含通道重建与连接副作用）；脱敏清单的 hasXxx
 * 判定读 [ImBridgeStore]。扫码登录（微信/QQ 绑定）与 OAuth 类授权不在
 * 本文件范围内，需用户在界面完成，回执里会明确提示。
 *
 * 远程连接走 [RemoteRepository]（与连接配置页同一仓储）：密码/token 由
 * 仓储 Keystore 加密落盘，私钥只接受已导入登录密钥库的路径（粘贴 PEM
 * 导入需在界面完成）。当前激活容器 profile 正在使用的连接拒绝删除；
 * 被其他 profile/挂载引用的删除会在强确认与回执中警告。连接测试复用
 * 仓储 testConnection，主机密钥/FTP 明文待确认时不自动放行，提示用户
 * 去连接配置页确认。
 *
 * 密钥永不回显：列表与回执只报 hasXxx，账号/host 按首字符+域名口径
 * 掩码；config 里的掩码占位值（******、•••• 等）一律拒绝写入。
 */
@Singleton
class AppControlImRemoteActions @Inject constructor(
    // ImBridgeManager 构造即建 HTTP 客户端与十余个通道表、依赖面大，
    // RemoteRepository init 会启动协程跟随工作区自动连接挂载，
    // ContainerSettings 只为在用判定按需取：三者都 Lazy，避免
    // appControl 构造时连带初始化。
    private val imBridgeManager: Lazy<ImBridgeManager>,
    private val imBridgeStore: ImBridgeStore,
    private val remoteRepository: Lazy<RemoteRepository>,
    private val containerSettings: Lazy<ContainerSettings>,
    private val loginKeyStore: SshLoginKeyStore
) {

    // ── IM 桥接 ─────────────────────────────────────────────────────────

    /** 只读：桥接账号清单（脱敏）+ 白名单/回复模式摘要。 */
    suspend fun listImBridges(args: Map<String, JsonElement>): ToolResult {
        val config = imBridgeStore.loadConfig()
        val runtimeById = imBridgeManager.get().snapshot.value.accounts
            .associate { it.account.id to it.runtime }
        return ToolResult.Success(buildJsonObject {
            put("accounts", buildJsonArray {
                config.accounts.forEach { account ->
                    add(imAccountSummary(account, runtimeById[account.id]))
                }
            })
            put("allowList", buildJsonObject {
                put("allowAll", config.allowList.allowAll)
                put("qqUserCount", config.allowList.qqUsers.size)
                put("channelUserCounts", buildJsonObject {
                    config.allowList.channelUsers.forEach { (kind, ids) -> put(kind, ids.size) }
                })
            })
            put("replyMode", buildJsonObject {
                put("QQ", config.replyMode.qq.name)
                put("WEIXIN", config.replyMode.weixin.name)
                put("WECOM", config.replyMode.wecom.name)
                put("TELEGRAM", config.replyMode.telegram.name)
                put("DISCORD", config.replyMode.discord.name)
                put("SLACK", config.replyMode.slack.name)
                put("DINGTALK", config.replyMode.dingtalk.name)
                put("WECOMBOT", config.replyMode.wecombots.name)
                put("MATRIX", config.replyMode.matrix.name)
                put("FEISHU", config.replyMode.feishu.name)
                put("WHATSAPP", config.replyMode.whatsapp.name)
            })
            put("typingHint", config.typingHint)
            put(
                "note",
                "微信/QQ 扫码登录与绑定需用户在设置页 IM 桥接界面完成，appControl 不能代替扫码；" +
                    "凭证类字段只写不回显，清单只报 hasXxx。"
            )
        })
    }

    /**
     * 新建（无 entity_id，config.kind 必填）或修改（entity_id 指向已有
     * 账号，config 只给要改的字段）桥接账号：名称、通道凭证、固定会话
     * 与启停。凭证保存走管理器既有 saveXxx（保存即重建通道）；账号处于
     * 停用且未要求启用时，保存后断开管理器自动拉起的通道，保持停用。
     */
    suspend fun saveImBridge(args: Map<String, JsonElement>): ToolResult {
        val (configObj, configError) = args.configObjectOrError()
        if (configError != null) return ToolResult.Error(configError)
        val config = configObj ?: return ToolResult.Error(
            "save_im_bridge 需要 config（JSON 对象或字符串）：新建给 kind 与凭证字段，修改给要改的字段"
        )
        val reader = ConfigReader(config)
        reader.validateAll()
        reader.error?.let { return ToolResult.Error(it) }
        if (reader.has("label") && reader.string("label").isNullOrBlank()) {
            return ToolResult.Error("config.label 不能为空")
        }
        val entityId = args.stringArg("entity_id")?.trim()?.takeIf { it.isNotEmpty() }
        val manager = imBridgeManager.get()
        manager.initialize()

        val existing: ChannelAccount?
        val kind: ChannelKind
        val accountId: String
        var created = false
        if (entityId == null) {
            val kindRaw = reader.string("kind")
                ?: return ToolResult.Error(
                    "新建桥接账号需要 config.kind（可选：${ChannelKind.entries.joinToString(", ") { it.name }}）"
                )
            kind = parseChannelKind(kindRaw)
                ?: return ToolResult.Error(
                    "config.kind 不合法：$kindRaw（可选：${ChannelKind.entries.joinToString(", ") { it.name }}）"
                )
            validateImConfigKeys(kind, config)?.let { return ToolResult.Error(it) }
            reader.error?.let { return ToolResult.Error(it) }
            val beforeIds = imBridgeStore.loadConfig().accounts.map { it.id }.toSet()
            val (ok, message) = manager.addAccount(kind)
            if (!ok) return ToolResult.Error(message)
            val added = imBridgeStore.loadConfig().accounts
                .firstOrNull { it.id !in beforeIds && it.kind == kind }
                ?: return ToolResult.Error("桥接账号创建后回读失败（请 list_im_bridges 核对）")
            existing = null
            accountId = added.id
            created = true
        } else {
            existing = imBridgeStore.loadConfig().accounts.firstOrNull { it.id == entityId }
                ?: return ToolResult.Error("桥接账号不存在：$entityId（先 list_im_bridges 确认 entity_id）")
            kind = existing.kind
            val kindRaw = reader.string("kind")
            if (kindRaw != null && parseChannelKind(kindRaw) != kind) {
                return ToolResult.Error(
                    "已有账号通道不可更改：当前 ${kind.name}，config.kind=$kindRaw（换通道请新建账号后删除旧的）"
                )
            }
            validateImConfigKeys(kind, config)?.let { return ToolResult.Error(it) }
            reader.error?.let { return ToolResult.Error(it) }
            accountId = existing.id
        }

        val warnings = mutableListOf<String>()
        // 名称
        reader.string("label")?.let { label ->
            val (ok, message) = manager.renameAccount(accountId, label)
            if (!ok) return ToolResult.Error("改名失败：$message（账号 entity_id=$accountId）")
        }
        // 通道凭证（只写不回显；成对字段缺省时与已存值合并）
        val credentialResult = applyImCredentials(manager, accountId, kind, reader)
        if (credentialResult != null && !credentialResult.first) {
            return ToolResult.Error(
                "凭证保存失败：${credentialResult.second}（账号 entity_id=$accountId" +
                    if (created) "，账号已创建但凭证未保存）" else "）"
            )
        }
        // 固定会话（sessionId 给空字符串表示取消固定）
        if (reader.has("sessionId")) {
            val sessionId = reader.string("sessionId").orEmpty()
            val sessionTitle = reader.string("sessionTitle").orEmpty()
            val (ok, message) = manager.bindAccountSession(accountId, sessionId, sessionTitle)
            if (!ok) {
                return ToolResult.Error("固定会话失败：$message（账号 entity_id=$accountId，其余字段可能已保存）")
            }
        }
        reader.error?.let { return ToolResult.Error(it) }

        // 启停：显式 enabled 优先；未给且账号停用时，撤销凭证保存自动拉起的通道。
        val wasEnabled = existing?.enabled ?: false
        val enabledWanted = reader.bool("enabled")
        if (enabledWanted != null) {
            val (ok, message) = manager.setAccountEnabled(accountId, enabledWanted)
            if (!ok) {
                warnings += "启停未生效：$message" + scanGuidance(kind)
            }
        } else if (credentialResult != null && !wasEnabled) {
            manager.disconnectAccount(accountId)
        }

        val saved = imBridgeStore.loadConfig().accounts.firstOrNull { it.id == accountId }
            ?: return ToolResult.Error("桥接账号保存后回读失败：$accountId（请 list_im_bridges 核对）")
        return ToolResult.Success(buildJsonObject {
            put(if (created) "created" else "updated", true)
            put("account", imAccountSummary(saved, manager.snapshot.value.accounts
                .firstOrNull { it.account.id == accountId }?.runtime))
            if (warnings.isNotEmpty()) {
                put("warnings", JsonArray(warnings.map { JsonPrimitive(it) }))
            }
            if (kind == ChannelKind.WEIXIN && imBridgeStore.loadWeixinCredential(accountId) == null) {
                put("note", "微信账号尚未扫码登录：需用户在设置页 IM 桥接界面扫码，扫码后才能启用。")
            }
            if (kind == ChannelKind.QQ && saved.externalId.isBlank()) {
                put("note", "QQ 账号尚未填写 AppID/AppSecret（或扫码绑定）：凭证可在 config 里给 appId/appSecret，扫码绑定需用户在界面完成。")
            }
        })
    }

    /** 删除桥接账号：断开通道、清凭证与会话绑定（管理器既有路径）。 */
    suspend fun deleteImBridge(args: Map<String, JsonElement>): ToolResult {
        val entityId = args.stringArg("entity_id")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.Error("delete_im_bridge 需要 entity_id（先 list_im_bridges 确认）")
        val existing = imBridgeStore.loadConfig().accounts.firstOrNull { it.id == entityId }
            ?: return ToolResult.Error("桥接账号不存在：$entityId（先 list_im_bridges 确认 entity_id）")
        val manager = imBridgeManager.get()
        manager.initialize()
        val (ok, message) = manager.removeAccount(entityId)
        if (!ok) return ToolResult.Error(message)
        // 管理器 removeAccount 未清 Matrix/飞书/WhatsApp 凭证，这里补清，
        // 避免删号后加密凭证残留在偏好里。
        imBridgeStore.saveMatrix(entityId, "", "", "", "")
        imBridgeStore.saveFeishu(entityId, "", "")
        imBridgeStore.clearWhatsApp(entityId)
        val remaining = imBridgeStore.loadConfig().accounts
        if (remaining.any { it.id == entityId }) {
            return ToolResult.Error("桥接账号删除后回读仍存在：$entityId")
        }
        return ToolResult.Success(buildJsonObject {
            put("deleted", true)
            put("entityId", entityId)
            put("kind", existing.kind.name)
            put("label", existing.label)
            put("note", "通道已断开，凭证与会话绑定已清除。")
        })
    }

    /** 启用（连接）或停用（断开）桥接账号，走管理器 setAccountEnabled。 */
    suspend fun setImBridgeEnabled(args: Map<String, JsonElement>): ToolResult {
        val entityId = args.stringArg("entity_id")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.Error("set_im_bridge_enabled 需要 entity_id（先 list_im_bridges 确认）")
        val (configObj, configError) = args.configObjectOrError()
        if (configError != null) return ToolResult.Error(configError)
        val enabled = args.boolArg("enabled")
            ?: configObj?.let { ConfigReader(it).bool("enabled") }
            ?: return ToolResult.Error("set_im_bridge_enabled 需要 enabled（true 启用并连接，false 停用并断开）")
        val existing = imBridgeStore.loadConfig().accounts.firstOrNull { it.id == entityId }
            ?: return ToolResult.Error("桥接账号不存在：$entityId（先 list_im_bridges 确认 entity_id）")
        val manager = imBridgeManager.get()
        manager.initialize()
        val (ok, message) = manager.setAccountEnabled(entityId, enabled)
        if (!ok) return ToolResult.Error(message + scanGuidance(existing.kind))
        val saved = imBridgeStore.loadConfig().accounts.firstOrNull { it.id == entityId }
            ?: return ToolResult.Error("桥接账号启停后回读失败：$entityId")
        if (saved.enabled != enabled) {
            return ToolResult.Error("桥接账号启停后回读不一致：期望 enabled=$enabled，实际 ${saved.enabled}")
        }
        return ToolResult.Success(buildJsonObject {
            put("entityId", entityId)
            put("kind", saved.kind.name)
            put("label", saved.label)
            put("enabled", saved.enabled)
            put("message", message)
        })
    }

    // ── 远程连接 ────────────────────────────────────────────────────────

    /** 只读：远程连接档案清单（脱敏）+ 引用/在用标记 + 可选登录密钥。 */
    suspend fun listRemoteConnections(args: Map<String, JsonElement>): ToolResult {
        val repository = remoteRepository.get()
        val connections = repository.getConnections().first()
        val mounts = repository.getMounts().first()
        val usage = remoteUsage()
        return ToolResult.Success(buildJsonObject {
            put("connections", buildJsonArray {
                connections.forEach { conn ->
                    add(remoteConnectionSummary(conn, mounts.count { it.connectionId == conn.id },
                        mounts.count { it.connectionId == conn.id && it.isActive }, usage))
                }
            })
            put("loginKeys", buildJsonArray {
                loginKeyStore.entries().forEach { key ->
                    add(buildJsonObject {
                        put("name", key.name)
                        put("keyFile", key.path.substringAfterLast('/'))
                        key.fingerprint?.let { put("fingerprint", it) }
                        put("hasPassphrase", !key.passphrase.isNullOrEmpty())
                    })
                }
            })
            put(
                "note",
                "密码/token/私钥口令只写不回显，清单只报 hasXxx；私钥只能选已导入登录密钥库的密钥" +
                    "（config.privateKeyPath 填其完整路径，清单只报文件名，完整路径见连接配置页），" +
                    "粘贴 PEM 导入新私钥需用户在界面完成。"
            )
        })
    }

    /**
     * 新建（无 entity_id）或修改（entity_id 指向已有档案）远程连接。
     * 修改为部分更新：未给的字段保留原值，密钥未给保留已存密钥。
     */
    suspend fun saveRemoteConnection(args: Map<String, JsonElement>): ToolResult {
        val (configObj, configError) = args.configObjectOrError()
        if (configError != null) return ToolResult.Error(configError)
        val config = configObj ?: return ToolResult.Error(
            "save_remote_connection 需要 config（JSON 对象或字符串）：name/host/port/username/protocol/authType 与对应密钥字段"
        )
        if (config.containsKey("privateKeyPem") || config.containsKey("pemContent")) {
            return ToolResult.Error(
                "不接受私钥 PEM 内容经 appControl 写入：请用户在连接配置页导入登录密钥后，再用 config.privateKeyPath 引用"
            )
        }
        val unknown = config.keys - REMOTE_CONFIG_KEYS
        if (unknown.isNotEmpty()) {
            return ToolResult.Error(
                "config 不支持字段：${unknown.joinToString(", ")}（支持：${REMOTE_CONFIG_KEYS.joinToString(", ")}）"
            )
        }
        val reader = ConfigReader(config)
        val entityId = args.stringArg("entity_id")?.trim()?.takeIf { it.isNotEmpty() }
        val repository = remoteRepository.get()
        val existing = entityId?.let { id ->
            repository.getConnections().first().firstOrNull { it.id == id }
                ?: return ToolResult.Error("远程连接不存在：$id（先 list_remote_connections 确认 entity_id）")
        }

        val name = reader.string("name")?.trim() ?: existing?.name
            ?: return ToolResult.Error("新建远程连接需要 config.name")
        if (name.isBlank() || name.length > 80) return ToolResult.Error("config.name 不能为空且不超过 80 字符")
        val host = reader.string("host")?.trim() ?: existing?.host
            ?: return ToolResult.Error("新建远程连接需要 config.host")
        if (host.isBlank() || host.length > 255 || host.any { it.isWhitespace() }) {
            return ToolResult.Error("config.host 不合法（不能为空、不能含空白）")
        }
        val protocolRaw = reader.string("protocol")?.trim()?.uppercase()
        val protocol = when {
            protocolRaw == null -> existing?.protocol ?: RemoteProtocol.SSH
            else -> RemoteProtocol.entries.firstOrNull { it.name == protocolRaw }
                ?: return ToolResult.Error("config.protocol 不合法：$protocolRaw（可选 SSH、SFTP、FTP）")
        }
        val port = reader.int("port") ?: existing?.port ?: defaultPort(protocol)
        if (port !in 1..65535) return ToolResult.Error("config.port 不合法：$port（1-65535）")
        val username = reader.string("username")?.trim() ?: existing?.username ?: "local"
        if (username.isBlank() || username.length > 128) return ToolResult.Error("config.username 不合法")

        val authTypeRaw = reader.string("authType")?.trim()?.lowercase()
        val authType = when (authTypeRaw) {
            null -> existing?.authType ?: "password"
            "password", "key", "none" -> authTypeRaw
            "private_key", "privatekey" -> "key"
            else -> return ToolResult.Error("config.authType 不合法：$authTypeRaw（可选 password、key、none）")
        }
        reader.error?.let { return ToolResult.Error(it) }
        val mismatchedSecrets = when (authType) {
            "key" -> listOf("password", "token").filter { reader.has(it) }
            "none" -> listOf("password", "privateKeyPath", "passphrase").filter { reader.has(it) }
            else -> listOf("token", "privateKeyPath", "passphrase").filter { reader.has(it) }
        }
        if (mismatchedSecrets.isNotEmpty()) {
            return ToolResult.Error(
                "config 字段与 authType=$authType 不匹配：${mismatchedSecrets.joinToString(", ")}" +
                    "（切换认证方式请同时改 authType）"
            )
        }

        val auth: RemoteAuth = when (authType) {
            "key" -> {
                val path = reader.string("privateKeyPath")?.trim()
                    ?: existing?.takeIf { it.authType == "key" }?.authData
                    ?: return ToolResult.Error(
                        "authType=key 需要 config.privateKeyPath（已导入登录密钥的完整路径；" +
                            "可用密钥见 list_remote_connections 的 loginKeys，导入新私钥需用户在界面完成）"
                    )
                val entry = loginKeyStore.entries().firstOrNull { it.path == path }
                    ?: return ToolResult.Error(
                        "privateKeyPath 不是已导入的登录密钥：只接受登录密钥库中的路径" +
                            "（可用密钥见 list_remote_connections 的 loginKeys）"
                    )
                val passphrase = reader.secret("passphrase")
                if (passphrase != null) {
                    // 与界面编辑登录密钥一致：口令同步登记到密钥条目，
                    // 否则建连时条目口令优先、连接上镜像的口令不生效。
                    loginKeyStore.add(entry.copy(passphrase = passphrase))
                }
                RemoteAuth.PrivateKey(path, passphrase ?: entry.passphrase)
            }
            "none" -> {
                val token = reader.secret("token")
                    ?: existing?.takeIf { it.authType == "none" }?.password?.takeIf { it.isNotEmpty() }
                    ?: return ToolResult.Error("authType=none 需要 config.token（SSH token，只写不回显）")
                RemoteAuth.None(token)
            }
            else -> {
                val password = reader.secret("password")
                    ?: existing?.takeIf { it.authType == "password" }?.password?.takeIf { it.isNotEmpty() }
                    ?: return ToolResult.Error("authType=password 需要 config.password（只写不回显）")
                RemoteAuth.Password(password)
            }
        }
        reader.error?.let { return ToolResult.Error(it) }

        val usage = remoteUsage()
        val id = existing?.id ?: UUID.randomUUID().toString()
        val conn = RemoteConnection(
            id = id,
            name = name,
            protocol = protocol,
            host = host,
            port = port,
            username = username
        )
        if (existing == null) repository.addConnection(conn, auth)
        else repository.updateConnection(conn, auth)

        val saved = repository.getConnections().first().firstOrNull { it.id == id }
            ?: return ToolResult.Error("远程连接保存后回读失败：$id（请 list_remote_connections 核对）")
        if (saved.name != name || saved.host != host || saved.port != port ||
            saved.protocol != protocol || saved.username != username
        ) {
            return ToolResult.Error("远程连接保存后回读不一致：$id（请 list_remote_connections 核对）")
        }
        val mounts = repository.getMounts().first()
        return ToolResult.Success(buildJsonObject {
            put(if (existing == null) "created" else "updated", true)
            put("connection", remoteConnectionSummary(
                saved,
                mounts.count { it.connectionId == id },
                mounts.count { it.connectionId == id && it.isActive },
                usage
            ))
            if (existing != null && usage.activeConnectionId == id) {
                put(
                    "warning",
                    "该连接正被当前激活的容器 profile 使用：修改已即时生效，" +
                        "正在运行的远程会话可能需要重连。"
                )
            }
        })
    }

    /** 删除远程连接：激活 profile 在用拒绝；其余引用警告后删除（挂载级联）。 */
    suspend fun deleteRemoteConnection(args: Map<String, JsonElement>): ToolResult {
        val entityId = args.stringArg("entity_id")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.Error("delete_remote_connection 需要 entity_id（先 list_remote_connections 确认）")
        val repository = remoteRepository.get()
        val existing = repository.getConnections().first().firstOrNull { it.id == entityId }
            ?: return ToolResult.Error("远程连接不存在：$entityId（先 list_remote_connections 确认 entity_id）")
        val usage = remoteUsage()
        if (usage.activeConnectionId == entityId) {
            return ToolResult.Error(
                "拒绝删除：连接「${existing.name}」正被当前激活的容器 profile「${usage.activeProfileName}」使用，" +
                    "请先切换到其他容器/执行环境再删除。"
            )
        }
        val mounts = repository.getMounts().first().filter { it.connectionId == entityId }
        repository.deleteConnection(entityId)
        val remaining = repository.getConnections().first()
        if (remaining.any { it.id == entityId }) {
            return ToolResult.Error("远程连接删除后回读仍存在：$entityId")
        }
        return ToolResult.Success(buildJsonObject {
            put("deleted", true)
            put("entityId", entityId)
            put("name", existing.name)
            put("protocol", existing.protocol.name)
            if (mounts.isNotEmpty()) {
                put("warning", "已连带删除 ${mounts.size} 个引用该连接的远程挂载（同步引擎已断开）。")
            }
            usage.profileNamesByConnection[entityId]?.takeIf { it.isNotEmpty() }?.let { names ->
                put("warning", "仍有容器 profile 引用已删除的连接：${names.joinToString("、")}，使用前需重新绑定通道。")
            }
        })
    }

    /**
     * 用已存凭证测试连通性（仓储 testConnection，连接后即断开）。
     * 主机密钥首次/变更、FTP 明文降级待确认时不自动放行，报错提示
     * 用户去连接配置页确认——确认动作只能由用户在界面完成。
     */
    suspend fun testRemoteConnection(args: Map<String, JsonElement>): ToolResult {
        val entityId = args.stringArg("entity_id")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.Error("test_remote_connection 需要 entity_id（先 list_remote_connections 确认）")
        val repository = remoteRepository.get()
        val conn = repository.getConnections().first().firstOrNull { it.id == entityId }
            ?: return ToolResult.Error("远程连接不存在：$entityId（先 list_remote_connections 确认 entity_id）")
        val auth: RemoteAuth = when (conn.authType) {
            "key" -> RemoteAuth.PrivateKey(
                conn.authData,
                loginKeyStore.entries().firstOrNull { it.path == conn.authData }?.passphrase
            )
            "none" -> RemoteAuth.None(conn.password)
            else -> RemoteAuth.Password(conn.password)
        }
        val result = try {
            repository.testConnection(conn.host, conn.port, conn.username, auth, conn.protocol)
        } catch (e: HostKeyConfirmationRequiredException) {
            return ToolResult.Error(
                "SSH 主机密钥需要用户确认（${if (e.changed) "指纹已变化" else "首次连接"}，" +
                    "${e.keyType} 指纹 ${e.fingerprint}）：appControl 不自动信任主机密钥，" +
                    "请用户在「连接配置」页测试连通性并核对指纹后确认。"
            )
        } catch (e: FtpPlaintextConfirmationRequiredException) {
            return ToolResult.Error(
                "FTP 服务器不支持 FTPS 加密、明文连接待确认：appControl 不自动放行明文，" +
                    "请用户在「连接配置」页测试连通性并确认明文连接，或改用 SFTP/启用 FTPS。"
            )
        }
        return if (result.isSuccess) {
            ToolResult.Success(buildJsonObject {
                put("entityId", entityId)
                put("name", conn.name)
                put("protocol", conn.protocol.name)
                put("reachable", true)
                put("message", "连接测试成功（已用已存凭证登录并断开）")
            })
        } else {
            ToolResult.Error(
                "连接测试失败：${result.exceptionOrNull()?.message ?: "未知错误"}" +
                    "（连接「${conn.name}」，${conn.protocol.name} ${maskHost(conn.host)}:${conn.port}）"
            )
        }
    }

    // ── 强确认详情 ──────────────────────────────────────────────────────

    /**
     * 写操作的强确认详情（父代理在审批卡展示）：新旧值对照、密钥只报
     * 是否将更新、账号/host 脱敏。只读 action 返回 null。任何解析/查询
     * 失败也返回非空说明，绝不让写操作无详情通过。
     */
    suspend fun sensitiveDetail(action: String, args: Map<String, JsonElement>): String? {
        return try {
            when (action) {
                "save_im_bridge" -> imSaveDetail(args)
                "delete_im_bridge" -> imDeleteDetail(args)
                "set_im_bridge_enabled" -> imEnabledDetail(args)
                "save_remote_connection" -> remoteSaveDetail(args)
                "delete_remote_connection" -> remoteDeleteDetail(args)
                "test_remote_connection" -> remoteTestDetail(args)
                else -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "操作 $action：将修改 IM 桥接或远程连接配置（详情生成失败：${e.message ?: "未知错误"}），" +
                "密钥不会回显，请确认后再批准。"
        }
    }

    private suspend fun imSaveDetail(args: Map<String, JsonElement>): String {
        val entityId = args.stringArg("entity_id")?.trim()?.takeIf { it.isNotEmpty() }
        val config = args.configObjectOrError().first
        val existing = entityId?.let { id ->
            imBridgeStore.loadConfig().accounts.firstOrNull { it.id == id }
        }
        val kindName = existing?.kind?.name
            ?: config?.let { ConfigReader(it).string("kind") }?.uppercase()
            ?: "（未指定）"
        val head = if (existing != null) {
            "修改 IM 桥接账号「${existing.label}」（$kindName，entity_id=${existing.id}，" +
                "当前${if (existing.enabled) "已启用" else "已停用"}）"
        } else if (entityId != null) {
            "修改 IM 桥接账号 entity_id=$entityId（账号不存在，执行时会报错）"
        } else {
            "新建 IM 桥接账号（通道 $kindName）"
        }
        val fields = config?.let { displayConfigFields(it) } ?: "（config 缺失或不合法，执行时会报错）"
        return "$head\n将写入字段：$fields\n" +
            "凭证保存后通道会按新凭证重建连接；密钥只写不回显。扫码登录/绑定需用户在界面完成。"
    }

    private suspend fun imDeleteDetail(args: Map<String, JsonElement>): String {
        val entityId = args.stringArg("entity_id")?.trim()?.takeIf { it.isNotEmpty() }
        val existing = entityId?.let { id ->
            imBridgeStore.loadConfig().accounts.firstOrNull { it.id == id }
        } ?: return "删除 IM 桥接账号 entity_id=${entityId ?: "（未指定）"}（账号不存在，执行时会报错）"
        return "删除 IM 桥接账号「${existing.label}」（${existing.kind.name}，entity_id=${existing.id}，" +
            "当前${if (existing.enabled) "已启用、正在连接" else "已停用"}）\n" +
            "将断开通道并清除该账号的全部凭证与会话绑定，不可恢复；" +
            "之后该通道消息不再进入 hulicode。"
    }

    private suspend fun imEnabledDetail(args: Map<String, JsonElement>): String {
        val entityId = args.stringArg("entity_id")?.trim()?.takeIf { it.isNotEmpty() }
        val config = args.configObjectOrError().first
        val enabled = args.boolArg("enabled") ?: config?.let { ConfigReader(it).bool("enabled") }
        val existing = entityId?.let { id ->
            imBridgeStore.loadConfig().accounts.firstOrNull { it.id == id }
        } ?: return "启停 IM 桥接账号 entity_id=${entityId ?: "（未指定）"}（账号不存在，执行时会报错）"
        val target = when (enabled) {
            true -> "启用并立即连接"
            false -> "停用并断开连接"
            null -> "启停（enabled 未指定，执行时会报错）"
        }
        return "将$target IM 桥接账号「${existing.label}」（${existing.kind.name}，entity_id=${existing.id}，" +
            "当前${if (existing.enabled) "已启用" else "已停用"}）。" +
            if (enabled == true) "启用后该通道收到的消息会进入绑定的会话执行。" else ""
    }

    private suspend fun remoteSaveDetail(args: Map<String, JsonElement>): String {
        val entityId = args.stringArg("entity_id")?.trim()?.takeIf { it.isNotEmpty() }
        val config = args.configObjectOrError().first
        val existing = entityId?.let { id ->
            remoteRepository.get().getConnections().first().firstOrNull { it.id == id }
        }
        val head = when {
            existing != null -> "修改远程连接「${existing.name}」（${existing.protocol.name} " +
                "${maskHost(existing.host)}:${existing.port}，账号 ${maskAccountName(existing.username)}，" +
                "authType=${existing.authType}，entity_id=${existing.id}）"
            entityId != null -> "修改远程连接 entity_id=$entityId（连接不存在，执行时会报错）"
            else -> "新建远程连接档案"
        }
        val fields = config?.let { displayConfigFields(it) } ?: "（config 缺失或不合法，执行时会报错）"
        val usageNote = if (existing != null && remoteUsage().activeConnectionId == existing.id) {
            "\n注意：该连接正被当前激活的容器 profile 使用，修改即时生效，运行中的远程会话可能需重连。"
        } else {
            ""
        }
        return "$head\n将写入字段：$fields$usageNote\n密码/token/口令只写不回显，加密落盘。"
    }

    private suspend fun remoteDeleteDetail(args: Map<String, JsonElement>): String {
        val entityId = args.stringArg("entity_id")?.trim()?.takeIf { it.isNotEmpty() }
        val repository = remoteRepository.get()
        val existing = entityId?.let { id ->
            repository.getConnections().first().firstOrNull { it.id == id }
        } ?: return "删除远程连接 entity_id=${entityId ?: "（未指定）"}（连接不存在，执行时会报错）"
        val usage = remoteUsage()
        val mounts = repository.getMounts().first().filter { it.connectionId == existing.id }
        val notes = mutableListOf<String>()
        if (usage.activeConnectionId == existing.id) {
            notes += "该连接正被当前激活的容器 profile「${usage.activeProfileName}」使用，执行时将拒绝删除"
        }
        usage.profileNamesByConnection[existing.id]?.takeIf { it.isNotEmpty() }?.let {
            notes += "被容器 profile 引用：${it.joinToString("、")}（删除后需重新绑定通道）"
        }
        if (mounts.isNotEmpty()) {
            notes += "连带删除 ${mounts.size} 个远程挂载并断开同步引擎" +
                if (mounts.any { it.isActive }) "（含正在同步的挂载）" else ""
        }
        return "删除远程连接「${existing.name}」（${existing.protocol.name} ${maskHost(existing.host)}:${existing.port}，" +
            "账号 ${maskAccountName(existing.username)}，entity_id=${existing.id}）\n" +
            (if (notes.isEmpty()) "无 profile/挂载引用。" else notes.joinToString("；") + "。") +
            "\n已存密码/token 随档案一并删除，不可恢复。"
    }

    private suspend fun remoteTestDetail(args: Map<String, JsonElement>): String {
        val entityId = args.stringArg("entity_id")?.trim()?.takeIf { it.isNotEmpty() }
        val existing = entityId?.let { id ->
            remoteRepository.get().getConnections().first().firstOrNull { it.id == id }
        } ?: return "测试远程连接 entity_id=${entityId ?: "（未指定）"}（连接不存在，执行时会报错）"
        return "测试远程连接「${existing.name}」（${existing.protocol.name} ${maskHost(existing.host)}:${existing.port}，" +
            "账号 ${maskAccountName(existing.username)}）：将用已存凭证实际登录一次后断开。" +
            "主机密钥/FTP 明文待确认时不会自动放行，会提示去连接配置页确认。"
    }

    // ── IM 内部 ─────────────────────────────────────────────────────────

    /** 按通道保存凭证；无凭证字段返回 null，成对字段与已存值合并。 */
    private suspend fun applyImCredentials(
        manager: ImBridgeManager,
        accountId: String,
        kind: ChannelKind,
        reader: ConfigReader
    ): Pair<Boolean, String>? {
        return when (kind) {
            ChannelKind.QQ -> {
                val appId = reader.string("appId")
                val appSecret = reader.secret("appSecret")
                if (appId == null && appSecret == null) null
                else manager.saveQqCredential(accountId, appId.orEmpty(), appSecret.orEmpty())
            }
            ChannelKind.WEIXIN -> null
            ChannelKind.WECOM -> {
                if (!reader.hasAny("corpId", "corpSecret", "agentId", "target", "webhookUrl")) {
                    null
                } else {
                    val existing = imBridgeStore.loadWecomCredential(accountId)
                    manager.saveWecomCredential(
                        accountId,
                        reader.string("corpId").orEmpty(),
                        reader.secret("corpSecret").orEmpty(),
                        reader.string("agentId").orEmpty(),
                        reader.string("target") ?: existing?.target ?: "@all",
                        reader.secret("webhookUrl").orEmpty()
                    )
                }
            }
            ChannelKind.TELEGRAM -> reader.secret("botToken")
                ?.let { manager.saveTelegramToken(accountId, it) }
            ChannelKind.DISCORD -> reader.secret("botToken")
                ?.let { manager.saveDiscordToken(accountId, it) }
            ChannelKind.SLACK -> {
                if (!reader.hasAny("appToken", "botToken")) null else {
                    val existing = imBridgeStore.loadSlackTokens(accountId)
                    manager.saveSlackTokens(
                        accountId,
                        reader.secret("appToken") ?: existing.first,
                        reader.secret("botToken") ?: existing.second
                    )
                }
            }
            ChannelKind.DINGTALK -> {
                if (!reader.hasAny("clientId", "clientSecret")) null else {
                    val existing = imBridgeStore.loadDingTalk(accountId)
                    manager.saveDingTalk(
                        accountId,
                        reader.string("clientId") ?: existing.first,
                        reader.secret("clientSecret") ?: existing.second
                    )
                }
            }
            ChannelKind.WECOMBOT -> {
                if (!reader.hasAny("botId", "secret")) null else {
                    val existing = imBridgeStore.loadWecomBot(accountId)
                    manager.saveWecomBot(
                        accountId,
                        reader.string("botId") ?: existing.first,
                        reader.secret("secret") ?: existing.second
                    )
                }
            }
            ChannelKind.MATRIX -> {
                if (!reader.hasAny("homeserver", "user", "password", "token")) null else {
                    val existing = parseMatrixCredential(imBridgeStore.loadMatrix(accountId))
                    val newPassword = reader.secret("password")
                    val newToken = reader.secret("token")
                    manager.saveMatrix(
                        accountId,
                        reader.string("homeserver") ?: existing["homeserver"].orEmpty(),
                        reader.string("user") ?: existing["user"].orEmpty(),
                        // 显式给密码时清掉旧 token（管理器 token 优先），反之亦然。
                        when {
                            newPassword != null -> newPassword
                            newToken != null -> ""
                            else -> existing["password"].orEmpty()
                        },
                        when {
                            newToken != null -> newToken
                            newPassword != null -> ""
                            else -> existing["token"].orEmpty()
                        }
                    )
                }
            }
            ChannelKind.FEISHU -> {
                if (!reader.hasAny("appId", "appSecret")) null else {
                    val existing = imBridgeStore.loadFeishu(accountId)
                    manager.saveFeishu(
                        accountId,
                        reader.string("appId") ?: existing.first,
                        reader.secret("appSecret") ?: existing.second
                    )
                }
            }
            ChannelKind.WHATSAPP -> {
                if (!reader.hasAny(
                        "apiVersion", "phoneNumberId", "accessToken",
                        "templateName", "templateLanguage"
                    )
                ) {
                    null
                } else {
                    val existing = imBridgeStore.loadWhatsApp(accountId)
                    manager.saveWhatsApp(
                        accountId,
                        reader.string("apiVersion") ?: existing?.apiVersion ?: "v23.0",
                        reader.string("phoneNumberId") ?: existing?.phoneNumberId.orEmpty(),
                        reader.secret("accessToken") ?: existing?.accessToken.orEmpty(),
                        reader.string("templateName") ?: existing?.templateName.orEmpty(),
                        reader.string("templateLanguage") ?: existing?.templateLanguage ?: "en_US"
                    )
                }
            }
        }
    }

    private fun parseMatrixCredential(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            listOf("homeserver", "user", "password", "token")
                .associateWith { obj.optString(it) }
        }.getOrDefault(emptyMap())
    }

    private fun validateImConfigKeys(kind: ChannelKind, config: JsonObject): String? {
        val allowed = IM_COMMON_KEYS + (IM_KIND_KEYS[kind] ?: emptySet())
        val unknown = config.keys - allowed
        if (unknown.isEmpty()) return null
        val scanNote = if (kind == ChannelKind.WEIXIN) {
            "；微信凭证只能扫码登录获得，需用户在设置页 IM 桥接界面扫码，不能经 config 写入"
        } else {
            ""
        }
        return "config 不支持字段（通道 ${kind.name}）：${unknown.joinToString(", ")}" +
            "（支持：${allowed.joinToString(", ")}）$scanNote"
    }

    private fun parseChannelKind(raw: String): ChannelKind? {
        val normalized = raw.trim().uppercase().replace("_", "").replace("-", "").replace(" ", "")
        return ChannelKind.entries.firstOrNull { it.name == normalized }
    }

    private fun scanGuidance(kind: ChannelKind): String = when (kind) {
        ChannelKind.WEIXIN -> "。微信需先扫码登录：请用户在设置页 IM 桥接界面扫码后再启用。"
        ChannelKind.QQ -> "。QQ 需先填写 AppID/AppSecret 或在界面扫码绑定后再启用。"
        else -> "。请先用 save_im_bridge 补齐该通道凭证后再启用。"
    }

    /** 账号脱敏摘要：标识掩码、凭证只报 hasXxx。 */
    private suspend fun imAccountSummary(
        account: ChannelAccount,
        runtime: com.hulicode.feature.imbridge.domain.AccountRuntime?
    ): JsonObject = buildJsonObject {
        put("entityId", account.id)
        put("kind", account.kind.name)
        put("label", account.label)
        put("enabled", account.enabled)
        if (account.botName.isNotBlank()) put("botName", account.botName)
        if (account.sessionId.isNotBlank()) {
            put("sessionId", account.sessionId)
            put("sessionTitle", account.sessionTitle)
        }
        if (account.externalId.isNotBlank()) {
            put(
                "externalId",
                if (account.externalId.startsWith("http")) maskUrl(account.externalId)
                else maskAccountName(account.externalId)
            )
        }
        if (account.ownerId.isNotBlank()) put("ownerId", maskAccountName(account.ownerId))
        when (account.kind) {
            ChannelKind.QQ ->
                put("hasAppSecret", imBridgeStore.loadQqSecret(account.id).isNotBlank())
            ChannelKind.WEIXIN ->
                put("hasCredential", imBridgeStore.loadWeixinCredential(account.id) != null)
            ChannelKind.WECOM -> {
                val cred = imBridgeStore.loadWecomCredential(account.id)
                put("hasCredential", cred != null)
                put("hasCorpSecret", !cred?.corpSecret.isNullOrBlank())
                put("hasWebhookUrl", !cred?.webhookUrl.isNullOrBlank())
                cred?.corpId?.takeIf { it.isNotBlank() }?.let { put("corpId", maskAccountName(it)) }
                cred?.agentId?.takeIf { it.isNotBlank() }?.let { put("agentId", maskAccountName(it)) }
                cred?.target?.takeIf { it.isNotBlank() }?.let {
                    put("target", if (it == "@all") it else maskAccountName(it))
                }
            }
            ChannelKind.TELEGRAM ->
                put("hasBotToken", imBridgeStore.loadTelegramToken(account.id).isNotBlank())
            ChannelKind.DISCORD ->
                put("hasBotToken", imBridgeStore.loadDiscordToken(account.id).isNotBlank())
            ChannelKind.SLACK -> {
                val (app, bot) = imBridgeStore.loadSlackTokens(account.id)
                put("hasAppToken", app.isNotBlank())
                put("hasBotToken", bot.isNotBlank())
            }
            ChannelKind.DINGTALK -> {
                val (id, secret) = imBridgeStore.loadDingTalk(account.id)
                put("hasClientId", id.isNotBlank())
                put("hasClientSecret", secret.isNotBlank())
            }
            ChannelKind.WECOMBOT -> {
                val (id, secret) = imBridgeStore.loadWecomBot(account.id)
                put("hasBotId", id.isNotBlank())
                put("hasSecret", secret.isNotBlank())
            }
            ChannelKind.MATRIX -> {
                val cred = parseMatrixCredential(imBridgeStore.loadMatrix(account.id))
                put("hasCredential", cred.values.any { it.isNotBlank() })
                cred["homeserver"]?.takeIf { it.isNotBlank() }?.let { put("homeserver", maskUrl(it)) }
                cred["user"]?.takeIf { it.isNotBlank() }?.let { put("user", maskAccountName(it)) }
                put("hasPassword", !cred["password"].isNullOrBlank())
                put("hasToken", !cred["token"].isNullOrBlank())
            }
            ChannelKind.FEISHU -> {
                val (id, secret) = imBridgeStore.loadFeishu(account.id)
                put("hasAppId", id.isNotBlank())
                put("hasAppSecret", secret.isNotBlank())
            }
            ChannelKind.WHATSAPP -> {
                val cred = imBridgeStore.loadWhatsApp(account.id)
                put("hasCredential", cred != null)
                put("hasAccessToken", !cred?.accessToken.isNullOrBlank())
                cred?.phoneNumberId?.takeIf { it.isNotBlank() }
                    ?.let { put("phoneNumberId", maskAccountName(it)) }
                cred?.apiVersion?.takeIf { it.isNotBlank() }?.let { put("apiVersion", it) }
                cred?.templateName?.takeIf { it.isNotBlank() }?.let { put("templateName", it) }
                cred?.templateLanguage?.takeIf { it.isNotBlank() }?.let { put("templateLanguage", it) }
            }
        }
        runtime?.let {
            put("status", it.status.name.lowercase())
            put("running", it.running)
            put("connected", it.connected)
            if (it.error.isNotBlank()) put("error", it.error)
        }
    }

    // ── 远程连接内部 ────────────────────────────────────────────────────

    private data class RemoteUsage(
        val activeConnectionId: String?,
        val activeProfileName: String?,
        val profileNamesByConnection: Map<String, List<String>>
    )

    /** 容器 profile 对远程连接的引用关系（激活 profile 在用判定）。 */
    private suspend fun remoteUsage(): RemoteUsage {
        val settings = containerSettings.get()
        val profiles = settings.customProfilesFlow.first()
        val activeId = settings.activeProfileIdFlow.first()
        val byConnection = profiles.mapNotNull { profile ->
            (profile.rootfsSource as? RootfsSource.RemoteSsh)?.let { it.connectionId to profile.name }
        }.groupBy({ it.first }, { it.second })
        val activeProfile = profiles.firstOrNull { it.id == activeId }
        val activeConnectionId =
            (activeProfile?.rootfsSource as? RootfsSource.RemoteSsh)?.connectionId
        return RemoteUsage(activeConnectionId, activeProfile?.name, byConnection)
    }

    private fun remoteConnectionSummary(
        conn: RemoteConnection,
        mountCount: Int,
        activeMountCount: Int,
        usage: RemoteUsage
    ): JsonObject = buildJsonObject {
        put("entityId", conn.id)
        put("name", conn.name)
        put("protocol", conn.protocol.name)
        put("host", maskHost(conn.host))
        put("port", conn.port)
        put("username", maskAccountName(conn.username))
        put("authType", conn.authType)
        when (conn.authType) {
            "key" -> {
                put("hasPrivateKey", conn.authData.isNotBlank())
                if (conn.authData.isNotBlank()) {
                    put("privateKeyFile", conn.authData.substringAfterLast('/'))
                    val entry = loginKeyStore.entries().firstOrNull { it.path == conn.authData }
                    put("hasPassphrase", !entry?.passphrase.isNullOrEmpty())
                    entry?.name?.let { put("loginKeyName", it) }
                }
            }
            "none" -> put("hasToken", conn.password.isNotEmpty())
            else -> put("hasPassword", conn.password.isNotEmpty())
        }
        put("mountCount", mountCount)
        put("activeMountCount", activeMountCount)
        put("inUseByActiveProfile", usage.activeConnectionId == conn.id)
        usage.profileNamesByConnection[conn.id]?.takeIf { it.isNotEmpty() }?.let { names ->
            put("referencedByProfiles", JsonArray(names.map { JsonPrimitive(it) }))
        }
    }

    private fun defaultPort(protocol: RemoteProtocol): Int = when (protocol) {
        RemoteProtocol.SSH, RemoteProtocol.SFTP -> 22
        RemoteProtocol.FTP -> 21
    }

    // ── 通用 helper ─────────────────────────────────────────────────────

    /** config 字段对照展示：密钥只报将更新，标识/host/URL 脱敏。 */
    private fun displayConfigFields(config: JsonObject): String {
        if (config.isEmpty()) return "（无字段）"
        return config.entries.joinToString("；") { (key, value) ->
            val raw = (value as? JsonPrimitive)?.contentOrNull
            val shown = when {
                key in SECRET_CONFIG_KEYS -> when {
                    raw.isNullOrBlank() -> "（空）"
                    isMaskPlaceholder(raw) -> "••••（掩码占位，执行时会拒绝）"
                    else -> "••••（将更新）"
                }
                raw == null -> value.toString().take(60)
                key in URL_CONFIG_KEYS -> maskUrl(raw)
                key == "host" -> maskHost(raw)
                key in MASKED_ID_CONFIG_KEYS -> maskAccountName(raw)
                key == "privateKeyPath" -> raw.substringAfterLast('/')
                else -> raw.take(80)
            }
            "$key=$shown"
        }
    }

    /** 账号名/邮箱/标识掩码：保留首字符与域名（与 AppControlTool 同口径）。 */
    private fun maskAccountName(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return "（未设置）"
        val at = trimmed.indexOf('@')
        return if (at > 0) trimmed.first() + "***" + trimmed.substring(at)
        else trimmed.first() + "***"
    }

    /** host 掩码：域名保留首字符与后缀，IP 只留首段。 */
    private fun maskHost(raw: String): String {
        val host = raw.trim()
        if (host.isBlank()) return "（未设置）"
        val ipv4 = host.split('.')
        if (ipv4.size == 4 && ipv4.all { part -> part.isNotEmpty() && part.all { it.isDigit() } }) {
            return ipv4.first() + ".***.***.***"
        }
        val firstDot = host.indexOf('.')
        return if (firstDot > 0) host.first() + "***" + host.substring(firstDot)
        else host.first() + "***"
    }

    /** URL 只报 scheme 与掩码 host（webhook 地址含密钥参数，整段隐藏）。 */
    private fun maskUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return "（未设置）"
        val uri = runCatching {
            java.net.URI(if ("://" in trimmed) trimmed else "https://$trimmed")
        }.getOrNull()
        val host = uri?.host
        if (uri == null || host.isNullOrBlank()) return "••••（地址已隐藏）"
        return buildString {
            append(uri.scheme ?: "https").append("://").append(maskHost(host))
            if (uri.port > 0) append(":").append(uri.port)
        }
    }

    private fun Map<String, JsonElement>.stringArg(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun Map<String, JsonElement>.boolArg(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.boolOrNull()

    /** config 解析：对象或 JSON 字符串；缺失返回 (null,null)，不合法返回错误。 */
    private fun Map<String, JsonElement>.configObjectOrError(): Pair<JsonObject?, String?> =
        when (val raw = this["config"]) {
            null -> null to null
            is JsonObject -> raw to null
            is JsonPrimitive -> {
                val text = raw.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: return null to null
                val parsed = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
                if (parsed != null) parsed to null
                else null to "config 不是合法的 JSON 对象（请给 JSON 对象或其字符串形式）"
            }
            else -> null to "config 必须是 JSON 对象或其字符串形式"
        }

    private fun JsonPrimitive.boolOrNull(): Boolean? =
        booleanOrNull ?: contentOrNull?.trim()?.lowercase()?.let {
            when (it) {
                "true", "1", "yes", "on" -> true
                "false", "0", "no", "off" -> false
                else -> null
            }
        }

    /**
     * config 字段读取器：类型不符、密钥为掩码占位时记 [error]，
     * 调用方在写入前检查。secret 字段只写不回显，空字符串视为未给
     * （保留已存值），掩码占位一律拒绝。
     */
    private inner class ConfigReader(private val config: JsonObject) {
        var error: String? = null
            private set

        fun has(key: String): Boolean = config.containsKey(key)

        fun hasAny(vararg keys: String): Boolean = keys.any { config.containsKey(it) }

        /** 写入前预校验全部字段（类型/掩码占位），避免改一半才报错。 */
        fun validateAll() {
            for (key in config.keys) {
                when {
                    key in SECRET_CONFIG_KEYS -> secret(key)
                    key == "enabled" -> bool(key)
                    key == "port" -> int(key)
                    else -> string(key)
                }
            }
        }

        fun string(key: String): String? {
            val raw = config[key] ?: return null
            val value = (raw as? JsonPrimitive)?.contentOrNull
            if (value == null) {
                if (error == null) error = "config.$key 必须是字符串"
                return null
            }
            if (value.length > MAX_FIELD_CHARS) {
                if (error == null) error = "config.$key 过长（<=$MAX_FIELD_CHARS 字符）"
                return null
            }
            return value
        }

        fun secret(key: String): String? {
            val value = string(key)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (isMaskPlaceholder(value)) {
                if (error == null) {
                    error = "config.$key 是掩码占位值，不能当作真实密钥写入" +
                        "（不改密钥就不要给该字段，改密钥请给真实新值）"
                }
                return null
            }
            return value
        }

        fun bool(key: String): Boolean? {
            val raw = config[key] ?: return null
            val value = (raw as? JsonPrimitive)?.boolOrNull()
            if (value == null && error == null) error = "config.$key 必须是布尔值"
            return value
        }

        fun int(key: String): Int? {
            val raw = config[key] ?: return null
            val prim = raw as? JsonPrimitive
            val value = prim?.intOrNull ?: prim?.contentOrNull?.trim()?.toIntOrNull()
            if (value == null && error == null) error = "config.$key 必须是整数"
            return value
        }
    }

    private fun isMaskPlaceholder(value: String): Boolean {
        val trimmed = value.trim()
        return trimmed.contains("••••") ||
            (trimmed.length >= 3 && trimmed.all { it == '*' }) ||
            MASK_PREFIX_REGEX.containsMatchIn(trimmed)
    }

    private companion object {
        const val MAX_FIELD_CHARS = 8192
        val MASK_PREFIX_REGEX = Regex("^.\\*\\*\\*")

        val IM_COMMON_KEYS = setOf("kind", "label", "enabled", "sessionId", "sessionTitle")

        val IM_KIND_KEYS: Map<ChannelKind, Set<String>> = mapOf(
            ChannelKind.QQ to setOf("appId", "appSecret"),
            ChannelKind.WEIXIN to emptySet(),
            ChannelKind.WECOM to setOf("corpId", "corpSecret", "agentId", "target", "webhookUrl"),
            ChannelKind.TELEGRAM to setOf("botToken"),
            ChannelKind.DISCORD to setOf("botToken"),
            ChannelKind.SLACK to setOf("appToken", "botToken"),
            ChannelKind.DINGTALK to setOf("clientId", "clientSecret"),
            ChannelKind.WECOMBOT to setOf("botId", "secret"),
            ChannelKind.MATRIX to setOf("homeserver", "user", "password", "token"),
            ChannelKind.FEISHU to setOf("appId", "appSecret"),
            ChannelKind.WHATSAPP to setOf(
                "apiVersion", "phoneNumberId", "accessToken", "templateName", "templateLanguage"
            )
        )

        val REMOTE_CONFIG_KEYS = setOf(
            "name", "host", "port", "username", "protocol", "authType",
            "password", "token", "privateKeyPath", "passphrase"
        )

        val SECRET_CONFIG_KEYS = setOf(
            "appSecret", "corpSecret", "webhookUrl", "botToken", "appToken",
            "clientSecret", "secret", "password", "token", "accessToken",
            "passphrase"
        )

        val URL_CONFIG_KEYS = setOf("homeserver")

        val MASKED_ID_CONFIG_KEYS = setOf(
            "appId", "corpId", "agentId", "target", "clientId", "botId",
            "user", "phoneNumberId", "username"
        )
    }
}
