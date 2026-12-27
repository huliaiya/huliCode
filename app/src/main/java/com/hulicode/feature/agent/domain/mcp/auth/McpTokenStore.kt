package com.hulicode.feature.agent.domain.mcp.auth

import com.hulicode.core.security.KeystoreCipher
import com.hulicode.core.security.SecureFileIo
import com.hulicode.core.util.FileLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Base64
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/**
 * OAuth 客户端身份与令牌的持久化，按授权服务器 issuer 为键（规范要求凭据绑定 issuer）。
 *
 * 文件位于宿主私有目录（不绑定进容器，见 McpAuthModule），整文件经
 * [KeystoreCipher]（AES-256-GCM + Android Keystore）加密落盘；加密不可用时
 * 拒绝写入，绝不退化明文/混淆。旧版绑定目录里的混淆文件迁入后只读兼容，
 * 下一次写入即升级为密文。内存缓存 + Mutex 串行化读写。
 */
@Singleton
class McpTokenStore @Inject constructor(
    // 限定符与 McpAuthModule 的 @Provides 保持一致。
    @param:Named("mcpOAuthFile") private val file: File
) {
    // 单测注入的加解密替身（JVM 无 Android Keystore）；生产走 KeystoreCipher 严格模式。
    internal var encryptor: (String) -> String = { KeystoreCipher.encryptStringStrict(it) }
    internal var decryptor: (String) -> String = { KeystoreCipher.decryptStringStrict(it) }

    private companion object {
        const val TAG = "McpTokenStore"
        const val MAX_FILE_BYTES = 1024L * 1024
        const val MAX_ENTRIES = 256
        val JSON = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    }

    private val mutex = Mutex()

    @Volatile
    private var cache: StoreRoot? = null

    suspend fun getClient(issuer: String): OAuthClientRegistration? {
        val stored = load().clients[issuer] ?: return null
        return OAuthClientRegistration(issuer, stored.clientId, stored.clientSecret, stored.redirectUri)
    }

    suspend fun putClient(registration: OAuthClientRegistration) = update { root ->
        root.copy(
            clients = root.clients + (registration.issuer to
                StoredClient(registration.clientId, registration.clientSecret, registration.redirectUri))
        )
    }

    suspend fun getTokens(issuer: String): OAuthTokens? {
        val stored = load().tokens[issuer] ?: return null
        return OAuthTokens(stored.accessToken, stored.refreshToken, stored.expiresAt, stored.scope)
    }

    suspend fun putTokens(issuer: String, tokens: OAuthTokens) = update { root ->
        root.copy(
            tokens = root.tokens + (issuer to
                StoredTokens(tokens.accessToken, tokens.refreshToken, tokens.expiresAtEpochSeconds, tokens.scope))
        )
    }

    /** 清除某个 issuer 的客户端注册（回调端口变化需重新注册时用）。 */
    suspend fun clearClient(issuer: String) = update { root ->
        root.copy(clients = root.clients - issuer)
    }

    suspend fun clear(issuer: String) = update { root ->
        root.copy(
            clients = root.clients - issuer,
            tokens = root.tokens - issuer,
            serverIssuers = root.serverIssuers.filterValues { it != issuer }
        )
    }

    /** server 名到 issuer 的映射，用于重启后按 server 恢复会话与刷新。 */
    suspend fun getIssuerForServer(serverName: String): String? = load().serverIssuers[serverName]

    suspend fun putServerIssuer(serverName: String, issuer: String) = update { root ->
        root.copy(serverIssuers = root.serverIssuers + (serverName to issuer))
    }

    suspend fun clearServerIssuer(serverName: String) = update { root ->
        root.copy(serverIssuers = root.serverIssuers - serverName)
    }

    /** 只读路径：磁盘读不出来时回退空存储，但不缓存，避免把空存储当成后续写入的基底。 */
    private suspend fun load(): StoreRoot {
        cache?.let { return it }
        return mutex.withLock {
            val stored = readFromDisk()
            if (stored != null) cache = stored
            stored ?: StoreRoot()
        }
    }

    /** 读-改-写：磁盘读不出来时中止，不把空存储写回去覆盖令牌。 */
    private suspend fun update(transform: (StoreRoot) -> StoreRoot) {
        mutex.withLock {
            val current = cache ?: readFromDisk()
            if (current == null) {
                FileLogger.w(TAG, "OAuth 存储读取失败，已拒绝写入以免覆盖磁盘内容")
                return@withLock
            }
            val next = transform(current)
            writeToDisk(next)
            cache = next
        }
    }

    /** 文件不存在视为空存储；读取或解析失败返回 null，调用方必须据此拒绝写回。 */
    private suspend fun readFromDisk(): StoreRoot? = withContext(Dispatchers.IO) {
        if (java.nio.file.Files.isSymbolicLink(file.toPath())) {
            FileLogger.w(TAG, "OAuth 存储是符号链接，已拒绝读取")
            return@withContext null
        }
        if (!file.isFile) return@withContext StoreRoot()
        if (file.length() > MAX_FILE_BYTES) {
            FileLogger.w(TAG, "OAuth 存储超过大小上限，已拒绝读取")
            return@withContext null
        }
        runCatching {
            val raw = file.readText()
            val decoded = when {
                KeystoreCipher.isEncryptedString(raw.trim()) -> decryptor(raw.trim())
                else -> tryDecode(raw) ?: raw // 旧版混淆/明文只读兼容，下次写入升级密文
            }
            val root = JSON.decodeFromString(StoreRoot.serializer(), decoded)
            check(root.clients.size <= MAX_ENTRIES && root.tokens.size <= MAX_ENTRIES &&
                root.serverIssuers.size <= MAX_ENTRIES) { "OAuth 存储条目过多" }
            root
        }.onFailure {
            FileLogger.w(TAG, "读取 OAuth 存储失败：${it.message}")
        }.getOrNull()
    }

    private suspend fun writeToDisk(root: StoreRoot) = withContext(Dispatchers.IO) {
        // 加密失败必须向上抛：调用方不能以为令牌已保存，磁盘也不得落明文/混淆。
        val encrypted = encryptor(JSON.encodeToString(StoreRoot.serializer(), root))
        SecureFileIo.writeAtomically(file, encrypted)
    }

    /** 编码：base64 后整体反转，使文件不是可直接回显的明文。 */
    private fun encode(plain: String): String =
        Base64.getEncoder().encodeToString(plain.toByteArray(Charsets.UTF_8)).reversed()

    /**
     * 解码编码串；不是本格式时返回 null。用往返校验判定格式，避免把明文误当编码串解出乱码。
     */
    private fun tryDecode(text: String): String? = runCatching {
        val raw = text.trim()
        if (raw.isEmpty()) return@runCatching null
        val decoded = String(Base64.getDecoder().decode(raw.reversed()), Charsets.UTF_8)
        if (encode(decoded) != raw) return@runCatching null
        decoded
    }.getOrNull()
}

@Serializable
internal data class StoreRoot(
    val clients: Map<String, StoredClient> = emptyMap(),
    val tokens: Map<String, StoredTokens> = emptyMap(),
    val serverIssuers: Map<String, String> = emptyMap()
)

@Serializable
internal data class StoredClient(
    val clientId: String,
    val clientSecret: String? = null,
    val redirectUri: String
)

@Serializable
internal data class StoredTokens(
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresAt: Long? = null,
    val scope: String? = null
)
