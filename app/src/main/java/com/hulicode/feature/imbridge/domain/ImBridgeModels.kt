package com.hulicode.feature.imbridge.domain

import kotlinx.serialization.Serializable

/** 桥接支持的即时通讯通道。 */
@Serializable
enum class ChannelKind { QQ, WEIXIN, WECOM, TELEGRAM, DISCORD, SLACK, DINGTALK, WECOMBOT, MATRIX, FEISHU, WHATSAPP }

@Serializable
enum class ReplyMode { COMPLETE, STREAM, SUMMARY }

enum class AttachmentKind { IMAGE, VIDEO, FILE }

/** 用户发来的图片或文件附件。QQ 提供可下载 URL，微信在通道内已下载解密并携带 bytes。 */
data class InboundAttachment(
    val kind: AttachmentKind,
    val name: String,
    val url: String? = null,
    val bytes: ByteArray? = null,
    val size: Long = 0L
)

/** 通道层统一上报的入站消息。 */
data class IncomingMessage(
    val kind: ChannelKind,
    val userId: String,
    val text: String,
    val attachments: List<InboundAttachment> = emptyList(),
    val messageId: String? = null,
    val contextToken: String? = null,
    /** 发送者是机器人/应用自身（bot 回声），桥接层直接丢弃，防自问自答循环。 */
    val isBot: Boolean = false
)

/**
 * 发送者白名单（全通道默认拒绝）。
 * @param allowAll 用户显式允许所有来源聊天（管理命令仍只认所有者，见 [BridgeSenderPolicy]）。
 * @param qqUsers QQ 所有者 openid 列表（历史字段）。
 * @param channelUsers 其他通道所有者 ID，键为 [ChannelKind] 名（如 "TELEGRAM"），
 *   值为发送者 ID 列表（可填完整 userId，也可填其末段裸 ID）。
 */
@Serializable
data class AllowList(
    val allowAll: Boolean = false,
    val qqUsers: List<String> = emptyList(),
    val channelUsers: Map<String, List<String>> = emptyMap(),
    /**
     * 扫码确认时加入白名单的来源记录（机主在确认弹窗点确认才写入）。
     * 撤销（退出登录/删除账号）只清掉该账号这条记录对应的白名单条目；
     * 同一 ID 若还被其他机器人扫码记录引用、或扫码前已是手动白名单条目
     * （[QrAllowGrant.wasManualEntry]），条目保留，不误删手动/共用条目。
     * 旧版本扫码加入、无来源记录的条目无法与手动条目区分，按手动条目
     * 保留（机主可在白名单里手动删除）。
     */
    val qrGrants: List<QrAllowGrant> = emptyList()
)

/** 一次扫码确认加入白名单的来源：哪个账号、哪个通道、哪个创建者 ID。 */
@Serializable
data class QrAllowGrant(
    val accountId: String,
    /** [ChannelKind] 名。 */
    val kind: String,
    val userId: String,
    /** 扫码确认前该 ID 已在白名单里且无扫码来源记录，即手动条目，撤销时保留。 */
    val wasManualEntry: Boolean = false
)

/** 该通道白名单里是否已有 [userId]（QQ 查 qqUsers，其余查 channelUsers）。 */
fun AllowList.containsUser(kind: ChannelKind, userId: String): Boolean =
    if (kind == ChannelKind.QQ) userId in qqUsers
    else userId in channelUsers[kind.name].orEmpty()

/**
 * 机主确认扫码后把创建者加入白名单并记来源。同一账号重复扫码只留一条
 * 记录；wasManualEntry 只在「条目已存在且没有任何扫码记录引用它」时为真，
 * 这样先手动添加再扫码的条目撤销时保留，而两个机器人扫码共用的条目
 * 在最后一个机器人撤销时才清掉（引用计数）。
 */
fun AllowList.withQrGrant(accountId: String, kind: ChannelKind, userId: String): AllowList {
    val clean = userId.trim()
    if (clean.isEmpty()) return this
    val referencedByQr = qrGrants.any { it.kind == kind.name && it.userId == clean }
    val wasManual = containsUser(kind, clean) && !referencedByQr
    val grant = QrAllowGrant(accountId, kind.name, clean, wasManual)
    val grants = qrGrants.filterNot { it.accountId == accountId } + grant
    return if (kind == ChannelKind.QQ) {
        copy(qqUsers = (qqUsers + clean).distinct(), qrGrants = grants)
    } else {
        val existing = channelUsers[kind.name].orEmpty()
        copy(
            channelUsers = channelUsers + (kind.name to (existing + clean).distinct()),
            qrGrants = grants
        )
    }
}

/**
 * 撤销某账号（退出登录/删除/凭证失效）时清掉它扫码加入的白名单条目。
 * 条目仍被其他账号的扫码记录引用、或扫码前就是手动条目时保留条目，
 * 只删本账号的来源记录。
 */
fun AllowList.withoutQrGrantsForAccount(accountId: String): AllowList {
    val mine = qrGrants.filter { it.accountId == accountId }
    if (mine.isEmpty()) return this
    var result = copy(qrGrants = qrGrants.filterNot { it.accountId == accountId })
    for (grant in mine) {
        val kind = ChannelKind.entries.firstOrNull { it.name == grant.kind } ?: continue
        val stillReferenced = result.qrGrants.any {
            it.kind == grant.kind && it.userId == grant.userId
        }
        if (stillReferenced || grant.wasManualEntry) continue
        result = if (kind == ChannelKind.QQ) {
            result.copy(qqUsers = result.qqUsers.filterNot { it == grant.userId })
        } else {
            val remaining = result.channelUsers[kind.name].orEmpty()
                .filterNot { it == grant.userId }
            result.copy(
                channelUsers = if (remaining.isEmpty()) {
                    result.channelUsers - kind.name
                } else {
                    result.channelUsers + (kind.name to remaining)
                }
            )
        }
    }
    return result
}

/**
 * 桥接发送者策略：全通道默认拒绝，只有所有者（账号 ownerId 或白名单显式 ID）
 * 或用户显式开启 allowAll 时才处理消息；管理命令（审批/取文件/切模式/绑定等）
 * 只认所有者，allowAll 不授予管理权限。
 */
object BridgeSenderPolicy {

    /** 管理命令：只有所有者可执行。未知斜杠命令会转发进会话（如 /auto），同样按管理命令处理。 */
    val MANAGEMENT_COMMANDS = setOf(
        "/new", "/list", "/use", "/bind", "/unbind", "/send", "/announce", "/files",
        "/file", "/rmfile", "/plan", "/build", "/compress", "/stop", "/status",
        "/answer", "/approve", "/refine", "/allow", "/deny", "/mode"
    )

    fun isManagementCommand(commandName: String): Boolean =
        commandName != "/help" && commandName.startsWith("/")

    /**
     * 发送者 ID 的可比对形态：完整 userId 与末段裸 ID（部分通道 userId 含会话段）。
     * Matrix 的 sender 本身形如 `@alice:example.org`、userId 形如
     * `matrix:!room:example.org:@alice:example.org`，末段只是服务器名——按末段匹配会让
     * 同服务器所有用户都冒充所有者（碰撞），故 Matrix 形态只取完整 sender，绝不取末段。
     */
    fun idForms(userId: String): Set<String> {
        val trimmed = userId.trim()
        if (trimmed.isEmpty()) return emptySet()
        val matrixSender = trimmed.substringAfter(":@", missingDelimiterValue = "")
            .takeIf { it.isNotEmpty() }?.let { "@$it" }
        if (matrixSender != null) return setOf(trimmed, matrixSender)
        if (trimmed.startsWith("@")) return setOf(trimmed)
        val tail = trimmed.substringAfterLast(':')
        return setOf(trimmed, tail).filter { it.isNotEmpty() }.toSet()
    }

    private fun matchesAny(userId: String, candidates: Collection<String>): Boolean {
        val forms = idForms(userId)
        if (forms.isEmpty()) return false
        return candidates.any { candidate ->
            val c = candidate.trim()
            c.isNotEmpty() && (c in forms || idForms(c).any { it in forms })
        }
    }

    /** 所有者：账号 ownerId（扫码登录人）或该通道白名单显式 ID。 */
    fun isOwner(account: ChannelAccount, allowList: AllowList, userId: String): Boolean {
        if (account.ownerId.isNotBlank() && matchesAny(userId, listOf(account.ownerId))) return true
        val listed = if (account.kind == ChannelKind.QQ) {
            allowList.qqUsers
        } else {
            allowList.channelUsers[account.kind.name].orEmpty()
        }
        return matchesAny(userId, listed)
    }

    /** 是否处理该发送者的普通消息：所有者，或用户显式 allowAll。其余默认拒绝。 */
    fun isAllowed(account: ChannelAccount, allowList: AllowList, userId: String): Boolean =
        allowList.allowAll || isOwner(account, allowList, userId)

    /**
     * 发送者能否驱动该会话：allowAll 非所有者不得借用所有者会话的 AUTO 权限
     * （会话 AUTO、PLAN 退出后恢复 AUTO、或目标自主运行中权限等同 AUTO）。
     */
    fun canDriveSession(
        account: ChannelAccount,
        allowList: AllowList,
        userId: String,
        sessionAuto: Boolean,
        modeBeforePlanAuto: Boolean,
        goalActive: Boolean
    ): Boolean {
        if (isOwner(account, allowList, userId)) return true
        return !sessionAuto && !modeBeforePlanAuto && !goalActive
    }

    /** 解析设置页填写的其他通道所有者 ID：每行 `kind:id`（如 telegram:123456）。 */
    fun parseChannelUsers(text: String): Map<String, List<String>> {
        val result = LinkedHashMap<String, MutableList<String>>()
        for (token in normalizeIdList(text)) {
            val cut = token.indexOf(':')
            if (cut <= 0) continue
            val kind = ChannelKind.entries.firstOrNull {
                it.name.equals(token.substring(0, cut), ignoreCase = true)
            } ?: continue
            val id = token.substring(cut + 1).trim()
            if (id.isEmpty()) continue
            val list = result.getOrPut(kind.name) { mutableListOf() }
            if (id !in list) list += id
        }
        return result
    }

    fun formatChannelUsers(channelUsers: Map<String, List<String>>): String =
        channelUsers.entries.sortedBy { it.key }
            .flatMap { (kind, ids) -> ids.map { "${kind.lowercase()}:$it" } }
            .joinToString("\n")
}

@Serializable
data class ChannelAccount(
    val id: String,
    val kind: ChannelKind,
    val label: String,
    val enabled: Boolean = false,
    val sessionId: String = "",
    val sessionTitle: String = "",
    /** QQ 是 AppID，微信是 ilink_bot_id，企业微信是 CorpID 或 Webhook URL。 */
    val externalId: String = "",
    /** 微信扫码人自己的 id。 */
    val ownerId: String = "",
    val botName: String = ""
)

@Serializable
data class ReplyModeConfig(
    val qq: ReplyMode = ReplyMode.COMPLETE,
    val weixin: ReplyMode = ReplyMode.STREAM,
    val wecom: ReplyMode = ReplyMode.COMPLETE,
    val telegram: ReplyMode = ReplyMode.COMPLETE,
    val discord: ReplyMode = ReplyMode.COMPLETE,
    val slack: ReplyMode = ReplyMode.COMPLETE,
    val dingtalk: ReplyMode = ReplyMode.COMPLETE,
    val wecombots: ReplyMode = ReplyMode.COMPLETE,
    val matrix: ReplyMode = ReplyMode.COMPLETE,
    val feishu: ReplyMode = ReplyMode.COMPLETE,
    val whatsapp: ReplyMode = ReplyMode.COMPLETE
)

@Serializable
data class BridgeConfig(
    val replyMode: ReplyModeConfig = ReplyModeConfig(),
    val streamMinChars: Int = 200,
    // 桥接自动批准只允许只读工具（见 sanitized 的硬上限）：memory/todo 有写副作用，不在此列。
    val autoAllowTools: List<String> = listOf("readFile", "list", "search", "glob"),
    val maxChunkChars: Int = 1800,
    val streamIntervalMs: Int = 2500,
    val typingHint: Boolean = false,
    val accounts: List<ChannelAccount> = emptyList(),
    val allowList: AllowList = AllowList()
)

@Serializable
data class PeerBinding(
    val peerId: String,
    val sessionId: String,
    val cursor: Long = 0L,
    val title: String? = null,
    val fixed: Boolean = false
)

@Serializable
data class WhatsAppCloudConfig(
    val apiVersion: String = "v23.0",
    val phoneNumberId: String = "",
    val accessToken: String = "",
    val templateName: String = "",
    val templateLanguage: String = "en_US"
)

@Serializable
data class WeixinCredential(
    val botToken: String,
    val botId: String,
    val userId: String = "",
    val baseUrl: String? = null
)

/**
 * 企业微信出站凭据。
 * - 自建应用模式：corpId + corpSecret + agentId，可发到指定成员/部门/群聊（由 [target] 指定，如 "@all" 或 userid）。
 * - 群机器人 Webhook 模式：仅填 webhookUrl，直接 POST 到群机器人地址。
 * 两种模式均不需要公网回调（入站消息需企业微信回调公网地址，本端不支持）。
 */
@Serializable
data class WecomCredential(
    val corpId: String = "",
    val corpSecret: String = "",
    val agentId: String = "",
    val target: String = "@all",
    val webhookUrl: String = ""
) {
    val isWebhook: Boolean get() = webhookUrl.isNotBlank()
    val isApp: Boolean get() = corpId.isNotBlank() && corpSecret.isNotBlank() && agentId.isNotBlank()
}

/** 账号运行态（仅内存）。 */
enum class AccountStatus { IDLE, CONNECTING, CONNECTED, DISCONNECTED, ERROR, STOPPED }

data class AccountRuntime(
    val status: AccountStatus = AccountStatus.IDLE,
    val error: String = "",
    val connectedAt: Long = 0L,
    val lastMessageAt: Long = 0L,
    val lastSenderId: String = "",
    val running: Boolean = false,
    val connected: Boolean = false,
    val botId: String = "",
    val botName: String = "",
    val hasSecret: Boolean = false,
    val hasCredential: Boolean = false
)

data class QrFlowState(
    val active: Boolean = false,
    val qrcode: String = "",
    val phase: String = "",
    val message: String = ""
)

data class AccountView(
    val account: ChannelAccount,
    val runtime: AccountRuntime,
    val weixinLogin: QrFlowState = QrFlowState(),
    val qqBind: QrFlowState = QrFlowState(),
    /** 企业微信机器人 / 飞书应用扫码创建进度。 */
    val botQr: QrFlowState = QrFlowState()
)

/**
 * 扫码已拿到凭据、等待机主确认的脱敏摘要（凭据本身只在管理器内存里，
 * 不进快照/不落盘）。机主确认前不保存、不覆盖、不加白名单、不启用；
 * 取消或过期直接丢弃新凭据，旧配置不动。
 */
data class PendingQrConfirmation(
    val accountId: String,
    val kind: ChannelKind,
    /** 账号名称（机主自己起的名字，非平台返回）。 */
    val accountLabel: String,
    /** 机器人/应用 ID 脱敏形态，如 cli_***9f2。 */
    val botIdMasked: String,
    /** 扫码创建者 open_id 脱敏形态；平台不返回创建者时为空。 */
    val ownerIdMasked: String = "",
    /** 该账号已有凭据，确认将覆盖现有凭据。 */
    val willOverwrite: Boolean = false,
    /** 确认后创建者将加入发送者白名单（QQ/飞书）；微信为设为该账号所有者。 */
    val willAllowList: Boolean = false
)

data class ImBridgeSnapshot(
    val status: String = "idle",
    val error: String = "",
    val accounts: List<AccountView> = emptyList(),
    val allowList: AllowList = AllowList(),
    val replyMode: ReplyModeConfig = ReplyModeConfig(),
    val typingHint: Boolean = false,
    val pendingApprovals: Int = 0,
    /** 待机主确认的扫码凭据摘要；无待确认时为 null。 */
    val pendingQrConfirmation: PendingQrConfirmation? = null
)

data class SessionChoice(val id: String, val title: String, val occupiedBy: String = "")

data class ParsedPeerId(val kind: ChannelKind, val accountId: String, val userId: String)

const val MAX_ACCOUNTS_PER_KIND = 5

/** 桥接自动批准的工具硬上限（只读探索类）。 */
val BRIDGE_AUTO_ALLOW_CAP = setOf("readFile", "list", "search", "glob")

fun makePeerId(kind: ChannelKind, accountId: String, userId: String): String = when (kind) {
    ChannelKind.QQ -> "qq:$accountId:c2c:$userId"
    ChannelKind.WEIXIN -> "wx:$accountId:$userId"
    ChannelKind.WECOM -> "wecom:$accountId:$userId"
    ChannelKind.TELEGRAM -> "tg:$accountId:$userId"
    ChannelKind.DISCORD -> "discord:$accountId:$userId"
    ChannelKind.SLACK -> "slack:$accountId:$userId"
    ChannelKind.DINGTALK -> "dingtalk:$accountId:$userId"
    ChannelKind.WECOMBOT -> "wecombot:$accountId:$userId"
    ChannelKind.MATRIX -> "matrix:$accountId:$userId"
    ChannelKind.FEISHU -> "feishu:$accountId:$userId"
    ChannelKind.WHATSAPP -> "wa:$accountId:$userId"
}

fun parsePeerId(peerId: String): ParsedPeerId? {
    if (peerId.startsWith("wx:")) {
        val rest = peerId.removePrefix("wx:")
        val cut = rest.indexOf(':')
        return if (cut < 0) ParsedPeerId(ChannelKind.WEIXIN, "", rest)
        else ParsedPeerId(ChannelKind.WEIXIN, rest.substring(0, cut), rest.substring(cut + 1))
    }
    if (peerId.startsWith("qq:")) {
        val rest = peerId.removePrefix("qq:")
        val cut = rest.indexOf(':')
        if (cut < 0) return null
        val accountId = rest.substring(0, cut)
        val tail = rest.substring(cut + 1)
        if (!tail.startsWith("c2c:")) return null
        return ParsedPeerId(ChannelKind.QQ, accountId, tail.removePrefix("c2c:"))
    }
    if (peerId.startsWith("wecom:")) {
        val rest = peerId.removePrefix("wecom:")
        val cut = rest.indexOf(':')
        return if (cut < 0) ParsedPeerId(ChannelKind.WECOM, "", rest)
        else ParsedPeerId(ChannelKind.WECOM, rest.substring(0, cut), rest.substring(cut + 1))
    }
    if (peerId.startsWith("slack:")) {
        val rest = peerId.removePrefix("slack:")
        val cut = rest.indexOf(':')
        return if (cut < 0) ParsedPeerId(ChannelKind.SLACK, "", rest)
        else ParsedPeerId(ChannelKind.SLACK, rest.substring(0, cut), rest.substring(cut + 1))
    }
    if (peerId.startsWith("dingtalk:")) {
        val rest = peerId.removePrefix("dingtalk:")
        val cut = rest.indexOf(':')
        return if (cut < 0) ParsedPeerId(ChannelKind.DINGTALK, "", rest)
        else ParsedPeerId(ChannelKind.DINGTALK, rest.substring(0, cut), rest.substring(cut + 1))
    }
    if (peerId.startsWith("wecombot:")) {
        val rest = peerId.removePrefix("wecombot:")
        val cut = rest.indexOf(':')
        return if (cut < 0) ParsedPeerId(ChannelKind.WECOMBOT, "", rest)
        else ParsedPeerId(ChannelKind.WECOMBOT, rest.substring(0, cut), rest.substring(cut + 1))
    }
    if (peerId.startsWith("wa:")) {
        val rest = peerId.removePrefix("wa:")
        val cut = rest.indexOf(':')
        return if (cut < 0) ParsedPeerId(ChannelKind.WHATSAPP, "", rest)
        else ParsedPeerId(ChannelKind.WHATSAPP, rest.substring(0, cut), rest.substring(cut + 1))
    }
    if (peerId.startsWith("feishu:")) {
        val rest = peerId.removePrefix("feishu:")
        val cut = rest.indexOf(':')
        return if (cut < 0) ParsedPeerId(ChannelKind.FEISHU, "", rest)
        else ParsedPeerId(ChannelKind.FEISHU, rest.substring(0, cut), rest.substring(cut + 1))
    }
    if (peerId.startsWith("matrix:")) {
        val rest = peerId.removePrefix("matrix:")
        val cut = rest.indexOf(':')
        return if (cut < 0) ParsedPeerId(ChannelKind.MATRIX, "", rest)
        else ParsedPeerId(ChannelKind.MATRIX, rest.substring(0, cut), rest.substring(cut + 1))
    }
    if (peerId.startsWith("discord:")) {
        val rest = peerId.removePrefix("discord:")
        val cut = rest.indexOf(':')
        return if (cut < 0) ParsedPeerId(ChannelKind.DISCORD, "", rest)
        else ParsedPeerId(ChannelKind.DISCORD, rest.substring(0, cut), rest.substring(cut + 1))
    }
    if (peerId.startsWith("tg:")) {
        val rest = peerId.removePrefix("tg:")
        val cut = rest.indexOf(':')
        return if (cut < 0) ParsedPeerId(ChannelKind.TELEGRAM, "", rest)
        else ParsedPeerId(ChannelKind.TELEGRAM, rest.substring(0, cut), rest.substring(cut + 1))
    }
    if (peerId.startsWith("c2c:")) {
        return ParsedPeerId(ChannelKind.QQ, "", peerId.removePrefix("c2c:"))
    }
    return null
}

fun normalizeIdList(raw: String): List<String> =
    raw.split(Regex("[,，\\s\\n]+")).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

/** 清洗从磁盘读出的配置，限制账号数量并补默认值。 */
fun BridgeConfig.sanitized(): BridgeConfig {
    val seen = mutableSetOf<String>()
    val counts = mutableMapOf(ChannelKind.QQ to 0, ChannelKind.WEIXIN to 0, ChannelKind.WECOM to 0, ChannelKind.TELEGRAM to 0, ChannelKind.DISCORD to 0, ChannelKind.SLACK to 0, ChannelKind.DINGTALK to 0, ChannelKind.WECOMBOT to 0, ChannelKind.MATRIX to 0, ChannelKind.FEISHU to 0, ChannelKind.WHATSAPP to 0)
    val normalizedAccounts = mutableListOf<ChannelAccount>()
    for (account in accounts) {
        if (!seen.add(account.id)) continue
        val count = counts[account.kind] ?: 0
        if (count >= MAX_ACCOUNTS_PER_KIND) continue
        counts[account.kind] = count + 1
        normalizedAccounts += account.copy(
            label = account.label.trim().take(40).ifEmpty {
                "${when (account.kind) {
                    ChannelKind.QQ -> "QQ 机器人"
                    ChannelKind.WEIXIN -> "微信"
                    ChannelKind.WECOM -> "企业微信"
                    ChannelKind.TELEGRAM -> "Telegram"
                    ChannelKind.DISCORD -> "Discord"
                    ChannelKind.SLACK -> "Slack"
                    ChannelKind.DINGTALK -> "钉钉"
                    ChannelKind.WECOMBOT -> "企业微信机器人"
                    ChannelKind.MATRIX -> "Matrix"
                    ChannelKind.FEISHU -> "飞书"
                    ChannelKind.WHATSAPP -> "WhatsApp（仅出站）"
                }} ${count + 1}"
            },
            sessionId = account.sessionId.trim().take(100),
            sessionTitle = account.sessionTitle.trim().take(100),
            externalId = account.externalId.trim().take(100),
            ownerId = account.ownerId.trim().take(100),
            botName = account.botName.trim().take(40)
        )
    }
    return copy(
        streamMinChars = streamMinChars.coerceIn(50, 2000),
        maxChunkChars = maxChunkChars.coerceIn(500, 8000),
        streamIntervalMs = streamIntervalMs.coerceIn(1000, 10000),
        // 自动批准硬上限：配置文件被改也不能把 Bash 等写/执行工具加进桥接自动批准。
        autoAllowTools = autoAllowTools.map { it.trim() }
            .filter { it in BRIDGE_AUTO_ALLOW_CAP }.distinct(),
        accounts = normalizedAccounts,
        allowList = allowList.copy(
            qqUsers = allowList.qqUsers.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            channelUsers = allowList.channelUsers
                .filterKeys { key -> ChannelKind.entries.any { it.name == key } }
                .mapValues { (_, ids) -> ids.map { it.trim() }.filter { it.isNotEmpty() }.distinct() }
                .filterValues { it.isNotEmpty() },
            // 来源记录只保留仍对应现存账号/通道/条目的，账号已删的孤儿记录
            // 不留（条目本身按手动条目保留，不因记录清理被删）。
            qrGrants = allowList.qrGrants
                .map { it.copy(userId = it.userId.trim()) }
                .filter { grant ->
                    grant.userId.isNotEmpty() &&
                        normalizedAccounts.any { it.id == grant.accountId } &&
                        ChannelKind.entries.any { it.name == grant.kind } &&
                        allowList.containsUser(
                            ChannelKind.entries.first { it.name == grant.kind },
                            grant.userId
                        )
                }
                .distinctBy { it.accountId }
        )
    )
}
