package com.hulicode.feature.credentials.data.repository

import android.content.Context
import android.util.Base64
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.hulicode.core.security.KeystoreCipher
import com.hulicode.core.security.SecureFileIo
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.credentials.data.CredentialPrivateDir
import com.hulicode.feature.credentials.domain.model.GitCredential
import com.hulicode.feature.credentials.domain.model.GitCredentialAuthType
import com.hulicode.feature.credentials.domain.repository.CredentialRepository
import com.hulicode.feature.git.domain.model.GitPlatform
import com.hulicode.feature.git.domain.model.GitRemoteUrlParser
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.URLDecoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * git 凭据仓储：真源只有宿主私有目录的加密元数据文件
 * filesDir/credentials-private/git-credentials-meta.json（平台、端口、邮箱、
 * 鉴权方式、最近验证状态，以及经 KeystoreCipher 加密的令牌、SSH 私钥与
 * OAuth refresh）。不绑定进容器：容器内 git 经 helper 文件 IPC 按 host
 * 向 App 索取单条凭据。
 *
 * 旧版 base64 反转混淆的 git-credentials 派生文件已删除：启动时若仍存在
 * （私有目录或旧绑定目录），先把其中令牌并入加密元数据，落盘成功后删除
 * 派生文件，不再重写。同一主机可保存多个账号（按 username 区分），
 * 顺序即默认优先级；setDefault 把指定账号调到该主机最前。
 */
@Singleton
class FileCredentialRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) : CredentialRepository {

    private companion object {
        const val TAG = "FileCredentialRepo"
        const val CREDENTIALS_NAME = "git-credentials"
        const val META_NAME = "git-credentials-meta.json"

        /**
         * 主机名白名单：DNS 名 / IPv4 / 单标签主机。拒绝空白、@、:、/、控制字符等
         * 会拼进 git-credentials 行或 shell 的字符，防 host 注入伪造凭据行。
         */
        internal val HOST_REGEX = Regex(
            "^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$"
        )

        internal fun isValidHost(host: String): Boolean =
            host.length in 1..253 && HOST_REGEX.matches(host)

        /** 凭据唯一键（含端口）：同 host+账号不同端口是两条凭据，不得互相覆盖。 */
        internal fun credentialKey(host: String, username: String, port: Int?): String =
            "${host.lowercase()}|$username|${port ?: 443}"
    }

    private val credentialsFile: File by lazy { CredentialPrivateDir.migrateFromLegacy(context, CREDENTIALS_NAME) }
    private val metaFile: File by lazy { CredentialPrivateDir.migrateFromLegacy(context, META_NAME) }

    private fun legacyCredentialsFile(): File =
        File(CredentialPrivateDir.legacyDir(context), CREDENTIALS_NAME)

    /** 删除派生文件本体与旧绑定目录残留（符号链接只删链接）。 */
    private fun deleteDerivedFiles() {
        runCatching { credentialsFile.delete() }
        runCatching { legacyCredentialsFile().delete() }
    }

    private val mutex = Mutex()

    /** 启动时整文件读不出来；此后拒绝一切写回，否则会把磁盘上的凭据覆盖成空文件。 */
    private val readable: Boolean

    /** 元数据整文件读不出来（解密/解析失败）；此后拒绝写回，否则 SSH 私钥/refresh 会被抹掉。 */
    private val metaReadable: Boolean

    /**
     * 解密失败字段的原始密文（host|username → 各字段密文）：内存保留、写回时原样保留，
     * 否则任一写操作（保存/删除/验证标记/设默认）都会把解不出的私钥/refresh
     * 覆盖成空串，密钥恢复后也找不回来。备份还原用新明文覆盖、随后还原失败
     * 回滚写回旧快照（明文为空、secretUnreadable=true）时，靠这份内存保留把
     * 原始密文写回去；覆盖期间密文不落盘（只写新明文的加密值）。
     * 仅当凭据以 secretUnreadable=false 且字段为空保存（明确清空）时才丢弃。
     */
    private var rawSecretEnc: Map<String, RawSecretEnc> = emptyMap()

    private data class RawSecretEnc(
        val tokenEnc: String = "",
        val sshPrivateKeyEnc: String = "",
        val oauthRefreshTokenEnc: String = ""
    )

    private val _credentials = MutableStateFlow<List<GitCredential>>(emptyList())

    init {
        val parsed = parse(credentialsFile)
        readable = parsed != null
        val (meta, metaOk) = loadMeta()
        metaReadable = metaOk
        rawSecretEnc = meta.mapNotNull { entry ->
            // 只保留真正的密文：明文字段不进原始密文保留，写回时不会再落盘。
            fun encOnly(value: String, plain: String): String =
                value.takeIf { plain.isBlank() && KeystoreCipher.isEncryptedString(it) }.orEmpty()
            val raw = RawSecretEnc(
                tokenEnc = encOnly(entry.tokenEnc, entry.token),
                sshPrivateKeyEnc = encOnly(entry.sshPrivateKeyEnc, entry.sshPrivateKey),
                oauthRefreshTokenEnc = encOnly(entry.oauthRefreshTokenEnc, entry.oauthRefreshToken)
            )
            if (raw.tokenEnc.isBlank() && raw.sshPrivateKeyEnc.isBlank() &&
                raw.oauthRefreshTokenEnc.isBlank()
            ) {
                null
            } else {
                credentialKey(entry.host, entry.username, entry.port) to raw
            }
        }.toMap()
        // meta 存在且可读时以 meta 为唯一真源：派生文件里多出的行是
        // 删除后未及重写的残留，不得复活；meta 条目 token 为空时仍可
        // 从派生文件回填（旧版 token 只在派生文件里的兼容）。
        val metaAuthoritative = metaOk && metaFile.isFile && metaFile.length() > 0
        _credentials.value = merge(parsed ?: emptyList(), meta, metaAuthoritative)
        // 删除 base64 派生文件：先把合并结果（已含派生文件里的令牌）写入
        // 加密元数据，成功后才删派生文件；任一真源不可读时保留派生文件
        // 下次启动重试，绝不先删后写丢令牌。
        if (credentialsFile.exists() || legacyCredentialsFile().exists()) {
            if (readable && metaReadable) {
                runCatching {
                    writeMeta(_credentials.value)
                    deleteDerivedFiles()
                    FileLogger.i(TAG, "git token base64 派生文件已删除，令牌只存加密元数据")
                }.onFailure {
                    FileLogger.w(TAG, "删除 git-credentials 派生文件前写入元数据失败，保留下次重试: ${it.message}")
                }
            } else {
                FileLogger.w(TAG, "凭据文件不可读，暂保留 git-credentials 派生文件待下次迁移")
            }
        }
    }

    /**
     * 任一真源文件启动时不可读则拒绝写回并抛错：静默返回会让调用方
     * （设置页/备份还原/一键授权）误报保存成功。
     */
    private fun checkWritable(action: String) {
        if (readable && metaReadable) return
        FileLogger.w(
            TAG,
            "凭据文件启动时无法读取（credentials=$readable meta=$metaReadable），已拒绝$action 以免覆盖磁盘内容"
        )
        throw IllegalStateException("凭据文件无法读取，已拒绝$action 以免覆盖磁盘内容")
    }

    override fun getAll(): Flow<List<GitCredential>> = _credentials

    override suspend fun findForHost(host: String): GitCredential? {
        // host 可带端口：端口是凭据身份的一部分，自定义端口的 token
        // 绝不能因为只比 host 就被发往官方 api.github.com 等默认端口端点。
        val trimmed = host.trim().lowercase()
        val normalized = trimmed.substringBefore(':')
        if (normalized.isEmpty() || !isValidHost(normalized)) return null
        val port = if (':' in trimmed) {
            trimmed.substringAfter(':').toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        } else {
            443
        }
        // 官方 host 只认对应平台的凭据；SSH 凭据不参与 token 查找。
        val detected = GitPlatform.detect(normalized)
        return _credentials.value.firstOrNull { cred ->
            cred.host == normalized && (cred.port ?: 443) == port &&
                cred.token.isNotBlank() &&
                cred.authType != GitCredentialAuthType.SSH &&
                (detected == null || cred.platform == detected)
        }
    }

    override suspend fun findForRemote(url: String): List<GitCredential> {
        val ref = GitRemoteUrlParser.parse(url) ?: return emptyList()
        // 按传输协议分型：https 只给 token 类凭据、ssh 只给 SSH 凭据；
        // 端口精确匹配（https 默认 443、ssh 默认 22），平台已知时精确匹配。
        val isSsh = ref.scheme == "ssh" || ref.scheme == "git"
        val expectedPort = ref.port ?: if (isSsh) 22 else 443
        return _credentials.value.filter { cred ->
            val hostMatches = cred.host.equals(ref.host, ignoreCase = true) &&
                (cred.port ?: if (isSsh) 22 else 443) == expectedPort
            val platformMatches = ref.platform == GitPlatform.GENERIC ||
                cred.platform == ref.platform
            val typeMatches = if (isSsh) {
                cred.authType == GitCredentialAuthType.SSH && cred.sshPrivateKey.isNotBlank()
            } else {
                cred.authType != GitCredentialAuthType.SSH && cred.token.isNotBlank()
            }
            hostMatches && platformMatches && typeMatches
        }
    }

    override suspend fun findById(id: String): GitCredential? = _credentials.value.firstOrNull { it.id == id }

    override suspend fun save(credential: GitCredential) = mutex.withLock {
        val host = credential.host.trim().lowercase()
        require(isValidHost(host)) { "invalid credential host" }
        require(credential.port == null || credential.port in 1..65535) { "invalid credential port" }
        require(credential.username.trim().matches(Regex("^[A-Za-z0-9._@+\\-]{1,128}$"))) {
            "invalid credential username"
        }
        require(credential.token.none { it == '\n' || it == '\r' }) { "invalid credential token" }
        checkWritable("保存")
        val detectedPlatform = GitPlatform.detect(host)?.id
        val platform = credential.platformId.takeIf { it.isNotBlank() && it != GitPlatform.GENERIC.id }
            ?: detectedPlatform
            ?: GitPlatform.GENERIC.id
        var clean = credential.copy(
            host = host,
            username = credential.username.trim(),
            platformId = platform,
            email = credential.email.trim()
        )
        // 按 ID 替换但 host/平台/端口/账号变了：旧 OAuth refresh token 属于
        // 原 host 的原账号，绝不随编辑迁移到新目标（否则刷新会把令牌发往
        // 新 host）。编辑器携带的旧 oauth 字段在此统一剥离。
        val byId = _credentials.value.firstOrNull { it.id == clean.id && clean.id.isNotBlank() }
        if (byId != null && (byId.host != host || byId.platformId != platform ||
                (byId.port ?: 443) != (clean.port ?: 443) ||
                byId.username != clean.username)
        ) {
            clean = clean.copy(
                oauthRefreshToken = "",
                oauthExpiresAt = null,
                oauthClientId = "",
                authType = if (clean.authType == GitCredentialAuthType.OAUTH) {
                    GitCredentialAuthType.TOKEN
                } else {
                    clean.authType
                }
            )
        }
        val existing = _credentials.value
        val replaceIndex = existing.indexOfFirst { it.id == clean.id && clean.id.isNotBlank() }
            .takeIf { it >= 0 }
            ?: existing.indexOfFirst {
                // 端口参与匹配：同 host+账号的 443 与自定义端口是两条凭据，
                // 按 host+username 覆盖会把其中一条的 token 写到另一端口上。
                it.host == host && it.username == clean.username && it.platformId == platform &&
                    (it.port ?: 443) == (clean.port ?: 443)
            }
        // 被替换凭据有解不出的密钥且本次没补齐对应明文时，保留不可读标记与原始密文；
        // 本次传入本身带不可读标记（如回滚写回旧快照）时同样保留——被替换的
        // 还原新凭据是可读的，不能因此把旧快照的标记清掉、进而抹掉原始密文。
        val replaced = replaceIndex.takeIf { it >= 0 }?.let { existing[it] }
        val replacedKey = replaced?.let { credentialKey(it.host, it.username, it.port) }
        val cleanKey = credentialKey(host, clean.username, clean.port)
        // 改 username 覆盖时原始密文跟随迁移到新键（同 host/平台才迁移）；
        // host/平台变了说明换了目标，旧密文绝不跟随到新 host。
        if (replacedKey != null && replacedKey != cleanKey && replaced != null &&
            replaced.host == host && replaced.platformId == platform
        ) {
            rawSecretEnc[replacedKey]?.let { raw ->
                rawSecretEnc = rawSecretEnc + (cleanKey to raw)
            }
        }
        val raw = rawSecretEnc[cleanKey]
        val missingRawField = if (raw != null) {
            (raw.tokenEnc.isNotBlank() && clean.token.isBlank()) ||
                (raw.sshPrivateKeyEnc.isNotBlank() && clean.sshPrivateKey.isBlank()) ||
                (raw.oauthRefreshTokenEnc.isNotBlank() && clean.oauthRefreshToken.isBlank())
        } else {
            clean.token.isBlank() || clean.sshPrivateKey.isBlank() ||
                clean.oauthRefreshToken.isBlank()
        }
        val stillUnreadable = (clean.secretUnreadable && missingRawField) ||
            (replaced?.secretUnreadable == true && missingRawField)
        val toSave = clean.copy(secretUnreadable = stillUnreadable)
        val updated = if (replaceIndex >= 0) {
            existing.toMutableList().also { it[replaceIndex] = toSave }
        } else {
            existing + toSave
        }
        writeAll(updated)
        _credentials.value = updated
        FileLogger.i(TAG, "保存凭据 platform=$platform host=$host user=${clean.username} auth=${clean.authType.name}")
    }

    override suspend fun delete(id: String) = mutex.withLock {
        checkWritable("删除")
        val removed = _credentials.value.filter { it.id == id }
        val updated = _credentials.value.filterNot { it.id == id }
        writeAll(updated)
        _credentials.value = updated
        // 删除即清理该凭据的 OAuth 轮换 journal 与内存原始密文：
        // 同 ID 重建时不得把已删除凭据的旧令牌合并复活。
        removed.forEach { cred ->
            rawSecretEnc = rawSecretEnc - credentialKey(cred.host, cred.username, cred.port)
            clearRotationJournal(cred.id)
        }
        FileLogger.i(TAG, "删除凭据 id=$id")
    }

    /** 删除 OAuth 轮换 journal 文件（与 OAuthRotationJournal 同一命名规则）。 */
    private fun clearRotationJournal(credentialId: String) {
        runCatching {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(credentialId.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            java.io.File(
                CredentialPrivateDir.dir(context), "oauth-rotation-$digest.enc"
            ).delete()
        }
    }

    override suspend fun markVerified(id: String, ok: Boolean, message: String?) = mutex.withLock {
        checkWritable("标记验证状态")
        val updated = _credentials.value.map {
            if (it.id == id) it.copy(
                lastVerifiedAt = System.currentTimeMillis(),
                lastVerifiedOk = ok,
                lastVerifiedMessage = message
            ) else it
        }
        if (updated == _credentials.value) return@withLock
        writeMeta(updated)
        _credentials.value = updated
    }

    override suspend fun setDefault(id: String) = mutex.withLock {
        checkWritable("设默认")
        val target = _credentials.value.firstOrNull { it.id == id } ?: return@withLock
        val sameHostOthers = _credentials.value.filter { it.id != id && it.host == target.host }
        val rebuilt = ArrayList<GitCredential>()
        var inserted = false
        _credentials.value.forEach { item ->
            when {
                item.host == target.host -> {
                    if (!inserted) {
                        rebuilt += target
                        rebuilt += sameHostOthers
                        inserted = true
                    }
                }
                else -> rebuilt += item
            }
        }
        val updated = rebuilt
        writeAll(updated)
        _credentials.value = updated
    }

    // ---------- 解析与写回 ----------

    /** 解析 git-credentials 文件；格式异常的行跳过，不影响其他凭据。 */
    private fun parse(file: File): List<GitCredential>? {
        if (!file.isFile) return emptyList()
        val content = runCatching { file.readText() }.getOrElse {
            FileLogger.w(TAG, "读取 git-credentials 失败: ${it.message}")
            return null
        }
        val plain = tryDecode(content) ?: content
        val seenHosts = mutableSetOf<String>()
        val credentials = plain.lines().mapNotNull { line ->
            parseLine(line, seenHosts)
        }
        if (credentials.isEmpty() && plain.isNotBlank()) {
            FileLogger.w(TAG, "git-credentials 非空但解不出任何凭据，按无法读取处理")
            return null
        }
        return credentials
    }

    /** 单行 `https://user:token@host[:port]`；任一字段解析失败只丢这一行。 */
    private fun parseLine(line: String, seenHosts: MutableSet<String>): GitCredential? = runCatching {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return@runCatching null
        val at = trimmed.lastIndexOf('@')
        if (at < 0) return@runCatching null
        val hostRaw = trimmed.substring(at + 1).trim().lowercase()
        val host = hostRaw.substringBefore(':')
        val port = hostRaw.substringAfter(':', "").toIntOrNull()
        val rest = trimmed.substring(0, at).substringAfter("://", "")
        val sep = rest.indexOf(':')
        if (sep < 0) return@runCatching null
        val username = URLDecoder.decode(rest.substring(0, sep), "UTF-8")
        val token = URLDecoder.decode(rest.substring(sep + 1), "UTF-8")
        if (host.isEmpty() || username.isEmpty()) return@runCatching null
        val unique = seenHosts.add(host)
        val id = if (unique) host else "$host#$username"
        GitCredential(
            id = id,
            host = host,
            username = username,
            token = token,
            port = port,
            platformId = inferPlatformId(host)
        )
    }.getOrNull()

    private fun inferPlatformId(host: String): String =
        GitPlatform.detect(host)?.id ?: GitPlatform.GENERIC.id

    // ---------- 元数据（加密字段） ----------

    private data class MetaEntry(
        val id: String,
        val host: String,
        val username: String,
        val platformId: String,
        val port: Int?,
        val email: String,
        val authType: String,
        val token: String,
        val sshPrivateKey: String,
        val sshPublicKey: String,
        val lastVerifiedAt: Long?,
        val lastVerifiedOk: Boolean?,
        val lastVerifiedMessage: String?,
        val oauthRefreshToken: String = "",
        val oauthExpiresAt: Long? = null,
        val oauthClientId: String = "",
        val secretUnreadable: Boolean = false,
        /** 原始密文字段：解密失败时写回原样保留，不抹私钥/refresh。 */
        val tokenEnc: String = "",
        val sshPrivateKeyEnc: String = "",
        val oauthRefreshTokenEnc: String = ""
    )

    /** 返回元数据列表与整文件是否可读；不可读时调用方拒绝一切写回。 */
    private fun loadMeta(): Pair<List<MetaEntry>, Boolean> {
        if (!metaFile.isFile) return emptyList<MetaEntry>() to true
        if (metaFile.length() == 0L) return emptyList<MetaEntry>() to true
        return runCatching {
            val encrypted = metaFile.readText()
            val plain = if (KeystoreCipher.isEncryptedString(encrypted)) KeystoreCipher.decryptString(encrypted) else encrypted
            if (plain.isBlank()) error("凭据元数据为空")
            val root = JsonParser.parseString(plain).asJsonObject
            val array = root.getAsJsonArray("credentials") ?: JsonArray()
            array.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val tokenEnc = obj.stringOrEmpty("tokenEnc")
                val sshPrivateKeyEnc = obj.stringOrEmpty("sshPrivateKeyEnc")
                val oauthRefreshTokenEnc = obj.stringOrEmpty("oauthRefreshTokenEnc")
                val token = decryptField(tokenEnc)
                val sshPrivateKey = decryptField(sshPrivateKeyEnc)
                val oauthRefreshToken = decryptField(oauthRefreshTokenEnc)
                MetaEntry(
                    id = obj.stringOrEmpty("id"),
                    host = obj.stringOrEmpty("host"),
                    username = obj.stringOrEmpty("username"),
                    platformId = obj.stringOrEmpty("platformId").ifBlank { GitPlatform.GENERIC.id },
                    port = obj.get("port")?.takeIf { !it.isJsonNull }?.asInt,
                    email = obj.stringOrEmpty("email"),
                    authType = obj.stringOrEmpty("authType").ifBlank { GitCredentialAuthType.TOKEN.name },
                    token = token,
                    sshPrivateKey = sshPrivateKey,
                    sshPublicKey = obj.stringOrEmpty("sshPublicKey"),
                    lastVerifiedAt = obj.get("lastVerifiedAt")?.takeIf { !it.isJsonNull }?.asLong,
                    lastVerifiedOk = obj.get("lastVerifiedOk")?.takeIf { !it.isJsonNull }?.asBoolean,
                    lastVerifiedMessage = obj.get("lastVerifiedMessage")?.takeIf { !it.isJsonNull }?.asString,
                    oauthRefreshToken = oauthRefreshToken,
                    oauthExpiresAt = obj.get("oauthExpiresAt")?.takeIf { !it.isJsonNull }?.asLong,
                    oauthClientId = obj.stringOrEmpty("oauthClientId"),
                    secretUnreadable = (tokenEnc.isNotBlank() && token.isBlank()) ||
                        (sshPrivateKeyEnc.isNotBlank() && sshPrivateKey.isBlank()) ||
                        (oauthRefreshTokenEnc.isNotBlank() && oauthRefreshToken.isBlank()),
                    tokenEnc = tokenEnc,
                    sshPrivateKeyEnc = sshPrivateKeyEnc,
                    oauthRefreshTokenEnc = oauthRefreshTokenEnc
                )
            }
        }.onFailure {
            FileLogger.w(TAG, "读取凭据元数据失败: ${it.message}")
        }.fold({ it to true }, { emptyList<MetaEntry>() to false })
    }

    private fun merge(
        base: List<GitCredential>,
        meta: List<MetaEntry>,
        metaAuthoritative: Boolean = false
    ): List<GitCredential> {
        val metaByKey = meta.associateBy { credentialKey(it.host, it.username, it.port) }
        val consumed = mutableSetOf<String>()
        // meta 为真源时，派生文件里不在 meta 的行直接丢弃（已删除残留）。
        val effectiveBase = if (metaAuthoritative) {
            base.filter { credentialKey(it.host, it.username, it.port) in metaByKey }
        } else {
            base
        }
        val merged = effectiveBase.map { cred ->
            val key = credentialKey(cred.host, cred.username, cred.port)
            val m = metaByKey[key]?.also { consumed += key }
            if (m == null) cred else cred.copy(
                id = m.id.takeIf { it.isNotBlank() } ?: cred.id,
                platformId = m.platformId,
                port = m.port ?: cred.port,
                email = m.email,
                authType = runCatching { GitCredentialAuthType.valueOf(m.authType) }.getOrDefault(cred.authType),
                token = m.token.takeIf { it.isNotBlank() } ?: cred.token,
                sshPrivateKey = m.sshPrivateKey,
                sshPublicKey = m.sshPublicKey,
                lastVerifiedAt = m.lastVerifiedAt,
                lastVerifiedOk = m.lastVerifiedOk,
                lastVerifiedMessage = m.lastVerifiedMessage,
                oauthRefreshToken = m.oauthRefreshToken,
                oauthExpiresAt = m.oauthExpiresAt,
                oauthClientId = m.oauthClientId,
                secretUnreadable = m.secretUnreadable
            )
        }.toMutableList()
        // 只存在于元数据里的凭据（SSH 或尚未写入 helper 文件的账号）补回列表。
        meta.filter { credentialKey(it.host, it.username, it.port) !in consumed }.forEach { m ->
            merged.add(
                GitCredential(
                    id = m.id.ifBlank { "${m.host}#${m.username}" },
                    host = m.host,
                    username = m.username,
                    token = m.token,
                    platformId = m.platformId,
                    port = m.port,
                    email = m.email,
                    authType = runCatching { GitCredentialAuthType.valueOf(m.authType) }.getOrDefault(GitCredentialAuthType.TOKEN),
                    sshPrivateKey = m.sshPrivateKey,
                    sshPublicKey = m.sshPublicKey,
                    lastVerifiedAt = m.lastVerifiedAt,
                    lastVerifiedOk = m.lastVerifiedOk,
                    lastVerifiedMessage = m.lastVerifiedMessage,
                    oauthRefreshToken = m.oauthRefreshToken,
                    oauthExpiresAt = m.oauthExpiresAt,
                    oauthClientId = m.oauthClientId,
                    secretUnreadable = m.secretUnreadable
                )
            )
        }
        return merged
    }

    private fun JsonObject.stringOrEmpty(key: String): String =
        get(key)?.takeIf { !it.isJsonNull }?.asString.orEmpty()

    private fun decryptField(value: String): String =
        // 非密文（明文）字段一律不接受：元数据被外部塞入明文 secret 时
        // 原样返回等于注入攻击者令牌。按解不出处理（secretUnreadable）。
        if (value.isBlank() || !KeystoreCipher.isEncryptedString(value)) {
            ""
        } else {
            runCatching { KeystoreCipher.decryptString(value) }.getOrDefault("")
        }

    private fun encryptField(value: String, strict: Boolean): String {
        if (value.isEmpty()) return ""
        val encrypted = runCatching { KeystoreCipher.encryptStringStrict(value) }
        if (encrypted.isSuccess) return encrypted.getOrThrow()
        if (strict) throw IllegalStateException("无法加密敏感凭据", encrypted.exceptionOrNull())
        FileLogger.w(TAG, "令牌元数据加密不可用: ${encrypted.exceptionOrNull()?.message}")
        return ""
    }

    private fun writeAll(list: List<GitCredential>) {
        // 加密元数据是唯一真源与提交点；派生文件若被旧版本/外部重建，
        // 写后顺手删除，不再维护第二份 base64 令牌副本。
        writeMeta(list)
        deleteDerivedFiles()
    }

    private fun writeMeta(list: List<GitCredential>) {
        val array = JsonArray()
        // 原始密文内存保留：不在本次列表里的键也保留（回滚先删还原新增、
        // 再写回旧快照时仍能恢复）；只在明确清空（不可读标记为假且字段为空）时丢弃。
        val nextRaw = rawSecretEnc.toMutableMap()
        list.forEach { cred ->
            val key = credentialKey(cred.host, cred.username, cred.port)
            val raw = rawSecretEnc[key]
            // 明文为空且带不可读标记时原样写回原始密文，绝不抹私钥/refresh；
            // 明文为空且标记为假是明确清空，写空并丢弃保留的密文。
            fun encField(plain: String, rawEnc: String?): String = when {
                plain.isNotBlank() -> encryptField(plain, strict = true)
                cred.secretUnreadable -> rawEnc.orEmpty()
                else -> ""
            }
            val tokenEnc = encField(cred.token, raw?.tokenEnc)
            val sshPrivateKeyEnc = encField(cred.sshPrivateKey, raw?.sshPrivateKeyEnc)
            val oauthRefreshTokenEnc = encField(cred.oauthRefreshToken, raw?.oauthRefreshTokenEnc)
            // 新明文覆盖期间原始密文只留在内存（不落盘），供失败回滚恢复；
            // 明确清空的字段则连内存保留一并丢弃。
            fun keptField(plain: String, rawEnc: String?): String = when {
                plain.isNotBlank() -> rawEnc.orEmpty()
                cred.secretUnreadable -> rawEnc.orEmpty()
                else -> ""
            }
            val kept = RawSecretEnc(
                tokenEnc = keptField(cred.token, raw?.tokenEnc),
                sshPrivateKeyEnc = keptField(cred.sshPrivateKey, raw?.sshPrivateKeyEnc),
                oauthRefreshTokenEnc = keptField(cred.oauthRefreshToken, raw?.oauthRefreshTokenEnc)
            )
            if (kept.tokenEnc.isNotBlank() || kept.sshPrivateKeyEnc.isNotBlank() ||
                kept.oauthRefreshTokenEnc.isNotBlank()
            ) {
                nextRaw[key] = kept
            } else {
                nextRaw.remove(key)
            }
            val obj = JsonObject()
            obj.addProperty("id", cred.id)
            obj.addProperty("host", cred.host)
            obj.addProperty("username", cred.username)
            obj.addProperty("platformId", cred.platformId)
            cred.port?.let { obj.addProperty("port", it) }
            obj.addProperty("email", cred.email)
            obj.addProperty("authType", cred.authType.name)
            obj.addProperty("tokenEnc", tokenEnc)
            obj.addProperty("sshPrivateKeyEnc", sshPrivateKeyEnc)
            obj.addProperty("sshPublicKey", cred.sshPublicKey)
            cred.lastVerifiedAt?.let { obj.addProperty("lastVerifiedAt", it) }
            cred.lastVerifiedOk?.let { obj.addProperty("lastVerifiedOk", it) }
            cred.lastVerifiedMessage?.let { obj.addProperty("lastVerifiedMessage", it) }
            obj.addProperty("oauthRefreshTokenEnc", oauthRefreshTokenEnc)
            cred.oauthExpiresAt?.let { obj.addProperty("oauthExpiresAt", it) }
            obj.addProperty("oauthClientId", cred.oauthClientId)
            array.add(obj)
        }
        val root = JsonObject().apply { add("credentials", array) }
        try {
            SecureFileIo.writeAtomically(metaFile, root.toString())
        } catch (e: Exception) {
            FileLogger.e(TAG, "写入凭据元数据失败", e)
            throw IllegalStateException("无法写入凭据元数据", e)
        }
        rawSecretEnc = nextRaw
    }

    /** 解码旧派生文件内容（base64 后整体反转）；仅供启动迁移导入，之后即删文件。 */
    private fun tryDecode(text: String): String? = runCatching {
        val raw = text.trim()
        if (raw.isEmpty()) return@runCatching null
        val decoded = String(Base64.decode(raw.reversed(), Base64.DEFAULT), Charsets.UTF_8)
        val reEncoded = Base64.encodeToString(
            decoded.toByteArray(Charsets.UTF_8), Base64.NO_WRAP
        ).reversed()
        if (reEncoded != raw) return@runCatching null
        decoded
    }.getOrNull()

    /** 启动清理：派生文件残留（旧版本重建/迁移中断）直接删除，令牌真源在加密元数据。 */
    suspend fun purgeDerivedFile() = mutex.withLock {
        if (readable && metaReadable) deleteDerivedFiles()
    }
}
