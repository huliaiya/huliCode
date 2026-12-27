package com.hulicode.feature.credentials.data.repository

import android.content.Context
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.hulicode.core.security.KeystoreCipher
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.credentials.data.CredentialPrivateDir
import com.hulicode.feature.credentials.domain.model.GenericCredential
import com.hulicode.feature.credentials.domain.model.GenericCredentialType
import com.hulicode.feature.credentials.domain.repository.GenericCredentialRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** 通用凭据 JSON 编解码（纯逻辑，可单测）。明文只在内存与加密前短暂存在。 */
object GenericCredentialCodec {
    fun encode(list: List<GenericCredential>): String {
        val array = JsonArray()
        list.forEach { c ->
            array.add(JsonObject().apply {
                addProperty("id", c.id)
                addProperty("name", c.name)
                addProperty("server", c.server)
                addProperty("username", c.username)
                addProperty("secret", c.secret)
                addProperty("note", c.note)
                addProperty("type", c.type.name)
                addProperty("createdAt", c.createdAt)
            })
        }
        return JsonObject().apply { add("credentials", array) }.toString()
    }

    fun decode(text: String): List<GenericCredential> {
        if (text.isBlank()) return emptyList()
        val root = JsonParser.parseString(text).asJsonObject
        val array = root.getAsJsonArray("credentials") ?: return emptyList()
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            fun str(key: String) = obj.get(key)?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            val id = str("id")
            val name = str("name")
            if (id.isBlank() || name.isBlank()) return@mapNotNull null
            GenericCredential(
                id = id,
                name = name,
                server = str("server"),
                username = str("username"),
                secret = str("secret"),
                note = str("note"),
                type = GenericCredentialType.fromName(str("type")),
                createdAt = obj.get("createdAt")?.takeIf { !it.isJsonNull }?.asLong ?: 0L
            )
        }
    }
}

/**
 * 通用凭据仓储：`filesDir/credentials-private/generic-credentials.json`（宿主私有目录，不绑定进容器；旧绑定目录文件启动时迁入并删除） 整文件经 [KeystoreCipher]
 * （AES-256-GCM + Android Keystore）加密落盘。加密不可用时拒绝保存，绝不退化明文；
 * 文件读不出来时拒绝写回，避免覆盖磁盘内容。不进 git-credentials 注入文件；仅勾选「包含凭证」的加密备份才带走。
 */
@Singleton
class FileGenericCredentialRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) : GenericCredentialRepository {

    private companion object {
        const val TAG = "GenericCredentialRepo"
        const val FILE_NAME = "generic-credentials.json"
    }

    private val file: File by lazy { CredentialPrivateDir.migrateFromLegacy(context, FILE_NAME) }
    private val mutex = Mutex()
    private val readable: Boolean
    private val _credentials = MutableStateFlow<List<GenericCredential>>(emptyList())

    init {
        val loaded = load()
        readable = loaded != null
        _credentials.value = loaded ?: emptyList()
    }

    override fun getAll(): Flow<List<GenericCredential>> = _credentials

    override suspend fun findById(id: String): GenericCredential? =
        _credentials.value.firstOrNull { it.id == id }

    override suspend fun save(credential: GenericCredential) = mutex.withLock {
        check(readable) { "generic credentials file unreadable" }
        val clean = credential.copy(
            name = credential.name.trim(),
            server = credential.server.trim(),
            username = credential.username.trim(),
            note = credential.note.trim()
        )
        require(GenericCredential.validate(clean.name, clean.secret) == null) { "invalid credential" }
        val existing = _credentials.value
        val index = existing.indexOfFirst { it.id == clean.id }
        val updated = if (index >= 0) {
            existing.toMutableList().also { it[index] = clean }
        } else {
            existing + clean
        }
        writeAll(updated)
        _credentials.value = updated
        FileLogger.i(TAG, "保存通用凭据 name=${clean.name} type=${clean.type.name}")
    }

    override suspend fun delete(id: String) = mutex.withLock {
        check(readable) { "generic credentials file unreadable" }
        val updated = _credentials.value.filterNot { it.id == id }
        writeAll(updated)
        _credentials.value = updated
        FileLogger.i(TAG, "删除通用凭据 id=$id")
    }

    private fun load(): List<GenericCredential>? {
        if (!file.isFile) return emptyList()
        return runCatching {
            val raw = file.readText()
            if (raw.isBlank()) return@runCatching emptyList()
            check(KeystoreCipher.isEncryptedString(raw)) { "not encrypted" }
            val plain = KeystoreCipher.decryptString(raw)
            check(plain.isNotBlank()) { "decrypt failed" }
            GenericCredentialCodec.decode(plain)
        }.onFailure {
            FileLogger.w(TAG, "读取通用凭据失败，拒绝写回以免覆盖: ${it.message}")
        }.getOrNull()
    }

    private fun writeAll(list: List<GenericCredential>) {
        val encrypted = KeystoreCipher.encryptString(GenericCredentialCodec.encode(list))
        check(KeystoreCipher.isEncryptedString(encrypted)) { "encryption unavailable" }
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "$FILE_NAME.tmp")
        tmp.writeText(encrypted)
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) {
            file.writeText(encrypted)
            tmp.delete()
        }
    }
}
