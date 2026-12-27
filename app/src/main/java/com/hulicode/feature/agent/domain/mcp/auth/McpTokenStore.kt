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
 * OAuth 客户端身份与令牌的持久化。
 *
 * 绑定键不是 server 名、也不是单独的 issuer：令牌按
 * (issuer, 规范化 resource URL, client_id) 存，server 名只映射到这组绑定。
 * 同名 server 改 URL 后旧绑定与新 URL 不匹配，旧令牌不会发往新地址；
 * 同 issuer 的不同 server / 不同 client_id 各存各的令牌，退出登录只清
 * 本绑定且无其他绑定引用时才删令牌与客户端注册，不连带其他 server。
 * 旧版按 issuer 存的条目与 server->issuer 映射只保留解码兼容：无 resource
 * 绑定的旧令牌不再恢复使用（需重新授权），退出登录时可清理。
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

        /** 长度前缀拼接复合键，避免字段内含分隔符时撞键。 */
        fun compositeKey(vararg parts: String): String =
            parts.joinToString("") { "${it.length}:${it}" }

        fun clientKey(issuer: String, clientId: String): String = compositeKey(issuer, clientId)

        fun tokenKey(binding: McpServerAuthBinding): String = compositeKey(
            binding.issuer,
            normalizeMcpResourceUrl(binding.resourceUrl) ?: binding.resourceUrl,
            binding.clientId
        )
    }

    private val mutex = Mutex()

    @Volatile
    private var cache: StoreRoot? = null

    suspend fun getClient(issuer: String, clientId: String): OAuthClientRegistration? {
        val stored = load().clients[clientKey(issuer, clientId)] ?: return null
        return stored.toRegistration(issuer)
    }

    /** 动态注册的客户端可被同 issuer、同 redirect 的其他 server 复用；预注册客户端不跨配置串用。 */
    suspend fun getDynamicClient(issuer: String, redirectUri: String): OAuthClientRegistration? =
        load().clients.values.firstOrNull {
            it.dynamic && it.issuer == issuer && it.redirectUri == redirectUri && it.clientId.isNotBlank()
        }?.toRegistration(issuer)

    /** 该 issuer 下任意动态注册客户端（仅用于复用其登记的回调端口）。 */
    suspend fun getAnyDynamicClient(issuer: String): OAuthClientRegistration? =
        load().clients.values.firstOrNull {
            it.dynamic && it.issuer == issuer && it.clientId.isNotBlank()
        }?.toRegistration(issuer)

    suspend fun putClient(registration: OAuthClientRegistration) = update { root ->
        root.copy(
            clients = root.clients + (clientKey(registration.issuer, registration.clientId) to
                StoredClient(
                    clientId = registration.clientId,
                    clientSecret = registration.clientSecret,
                    redirectUri = registration.redirectUri,
                    issuer = registration.issuer,
                    dynamic = registration.dynamic
                ))
        )
    }

    suspend fun getTokens(binding: McpServerAuthBinding): OAuthTokens? {
        val stored = load().tokens[tokenKey(binding)] ?: return null
        return OAuthTokens(stored.accessToken, stored.refreshToken, stored.expiresAt, stored.scope)
    }

    suspend fun putTokens(binding: McpServerAuthBinding, tokens: OAuthTokens) = update { root ->
        root.copy(
            tokens = root.tokens + (tokenKey(binding) to
                StoredTokens(tokens.accessToken, tokens.refreshToken, tokens.expiresAtEpochSeconds, tokens.scope))
        )
    }

    /** 清除某个客户端注册（回调端口变化需重新注册时用）；不影响同 issuer 的其他 client_id。 */
    suspend fun clearClient(issuer: String, clientId: String) = update { root ->
        root.copy(clients = root.clients - clientKey(issuer, clientId))
    }

    suspend fun getBinding(serverName: String): McpServerAuthBinding? =
        load().serverBindings[serverName]?.toBinding()

    /**
     * 写入 server 绑定；被替换的旧绑定若再无其他 server 引用，
     * 其令牌与客户端注册一并清理，避免改 URL 后旧令牌长期滞留。
     */
    suspend fun putBinding(serverName: String, binding: McpServerAuthBinding) = update { root ->
        val normalized = binding.copy(
            resourceUrl = normalizeMcpResourceUrl(binding.resourceUrl) ?: binding.resourceUrl
        )
        val old = root.serverBindings[serverName]?.toBinding()
        val nextBindings = root.serverBindings + (serverName to StoredBinding.from(normalized))
        cleanupUnreferenced(root.copy(serverBindings = nextBindings), old)
    }

    /**
     * 退出登录：只删本 server 的绑定；令牌/客户端注册仅在无其他绑定引用时删除，
     * 同 issuer 的其他 server 不受连带影响。旧版映射一并清理。
     */
    suspend fun clearBinding(serverName: String) = update { root ->
        val old = root.serverBindings[serverName]?.toBinding()
        var next = cleanupUnreferenced(
            root.copy(serverBindings = root.serverBindings - serverName), old
        )
        val legacyIssuer = next.serverIssuers[serverName]
        if (legacyIssuer != null) {
            val remaining = next.serverIssuers - serverName
            next = if (remaining.values.none { it == legacyIssuer }) {
                next.copy(
                    serverIssuers = remaining,
                    clients = next.clients - legacyIssuer,
                    tokens = next.tokens - legacyIssuer
                )
            } else {
                next.copy(serverIssuers = remaining)
            }
        }
        next
    }

    /** [removed] 的令牌/客户端在剩余绑定中无人引用时删除；只动这一组，不扫其他在途注册。 */
    private fun cleanupUnreferenced(root: StoreRoot, removed: McpServerAuthBinding?): StoreRoot {
        if (removed == null) return root
        val remaining = root.serverBindings.values.map { it.toBinding() }
        var next = root
        if (remaining.none { tokenKey(it) == tokenKey(removed) }) {
            next = next.copy(tokens = next.tokens - tokenKey(removed))
        }
        if (remaining.none { it.issuer == removed.issuer && it.clientId == removed.clientId }) {
            next = next.copy(clients = next.clients - clientKey(removed.issuer, removed.clientId))
        }
        return next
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
                root.serverIssuers.size <= MAX_ENTRIES &&
                root.serverBindings.size <= MAX_ENTRIES) { "OAuth 存储条目过多" }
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
    /** 旧版 server 名 -> issuer 映射，仅解码兼容与退出清理，不再据此恢复令牌。 */
    val serverIssuers: Map<String, String> = emptyMap(),
    val serverBindings: Map<String, StoredBinding> = emptyMap()
)

@Serializable
internal data class StoredBinding(
    val issuer: String,
    val resourceUrl: String,
    val clientId: String,
    val tokenEndpoint: String? = null
) {
    fun toBinding(): McpServerAuthBinding =
        McpServerAuthBinding(issuer, resourceUrl, clientId, tokenEndpoint)

    companion object {
        fun from(binding: McpServerAuthBinding): StoredBinding = StoredBinding(
            binding.issuer, binding.resourceUrl, binding.clientId, binding.tokenEndpoint
        )
    }
}

@Serializable
internal data class StoredClient(
    val clientId: String,
    val clientSecret: String? = null,
    val redirectUri: String,
    val issuer: String = "",
    val dynamic: Boolean = false
) {
    fun toRegistration(fallbackIssuer: String): OAuthClientRegistration = OAuthClientRegistration(
        issuer = issuer.ifBlank { fallbackIssuer },
        clientId = clientId,
        clientSecret = clientSecret,
        redirectUri = redirectUri,
        dynamic = dynamic
    )
}

@Serializable
internal data class StoredTokens(
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresAt: Long? = null,
    val scope: String? = null
)
