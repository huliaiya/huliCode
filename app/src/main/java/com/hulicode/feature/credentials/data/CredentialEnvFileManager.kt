package com.hulicode.feature.credentials.data

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.hulicode.feature.credentials.domain.model.GenericCredential
import java.io.File

/**
 * 已批准注入的通用凭据环境文件管理。
 *
 * 根因修复：此前 credential-env.sh 只在 use 批准那一刻写一次，之后用户手动修改
 * 密钥/服务器/用户名、重命名（环境变量名随名称变化）或备份还原，环境文件仍是旧值，
 * 只能重新添加再批准。现在记录已注入的凭据 id 与历次变量名（不含明文），
 * 仓储任何变更都按最新值重写环境文件；重命名后旧变量名保留为别名指向新值，
 * 已 source 过的脚本重新 source 即可继续用，无需重新添加。删除的凭据自动移除注入。
 */
class CredentialEnvFileManager(private val dir: File) {

    private val envFile: File get() = File(dir, "credential-env.sh")
    private val stateFile: File get() = File(dir, "credential-env-state.json")

    /** id -> 该凭据历次环境变量名（当前名 + 重命名前的旧名别名）。 */
    private var injected: MutableMap<String, MutableSet<String>> = loadState()

    @Synchronized
    fun inject(credential: GenericCredential, all: List<GenericCredential>) {
        injected.getOrPut(credential.id) { mutableSetOf() } += credential.envVarName
        refreshLocked(all)
    }

    /** 仓储变更后调用：按最新凭据值重写环境文件，失效（已删除）注入自动清除。 */
    @Synchronized
    fun refresh(all: List<GenericCredential>) {
        adoptLegacyEnvFile(all)
        refreshLocked(all)
    }

    @Synchronized
    fun revoke(): Boolean {
        val existed = envFile.exists() || injected.isNotEmpty()
        injected.clear()
        envFile.delete()
        stateFile.delete()
        return existed
    }

    private fun refreshLocked(all: List<GenericCredential>) {
        val byId = all.associateBy { it.id }
        injected.keys.retainAll(byId.keys)
        if (injected.isEmpty()) {
            envFile.delete()
            stateFile.delete()
            return
        }
        // 当前变量名入别名集：重命名后新旧名都导出最新值。
        injected.forEach { (id, aliases) -> byId[id]?.let { aliases += it.envVarName } }
        writeAtomically(envFile, render(injected.mapNotNull { (id, aliases) ->
            byId[id]?.let { it to aliases }
        }))
        saveState()
    }

    /** 旧版本只有 env 文件没有状态文件时，按变量名反查凭据接管注入记录。 */
    private fun adoptLegacyEnvFile(all: List<GenericCredential>) {
        if (injected.isNotEmpty() || !envFile.isFile) return
        val vars = Regex("""(?m)^export (HULICODE_CRED_[A-Z0-9_]+)=""")
            .findAll(runCatching { envFile.readText() }.getOrDefault(""))
            .map { it.groupValues[1] }
            .filterNot { it.endsWith("_USERNAME") || it.endsWith("_SERVER") }
            .toSet()
        all.filter { it.envVarName in vars }.forEach { cred ->
            injected.getOrPut(cred.id) { mutableSetOf() } += cred.envVarName
        }
    }

    private fun loadState(): MutableMap<String, MutableSet<String>> {
        if (!stateFile.isFile) return mutableMapOf()
        return runCatching {
            val root = JsonParser.parseString(stateFile.readText()).asJsonObject
            val map = mutableMapOf<String, MutableSet<String>>()
            root.entrySet().forEach { (id, value) ->
                map[id] = value.asJsonArray.map { it.asString }.toMutableSet()
            }
            map
        }.getOrDefault(mutableMapOf())
    }

    private fun saveState() {
        val root = JsonObject()
        injected.forEach { (id, aliases) ->
            root.add(id, JsonArray().apply { aliases.forEach { add(it) } })
        }
        writeAtomically(stateFile, root.toString())
    }

    private fun writeAtomically(file: File, content: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(content)
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) {
            file.writeText(content)
            tmp.delete()
        }
        runCatching { file.setReadable(true, true); file.setWritable(true, true) }
    }

    companion object {
        fun render(entries: List<Pair<GenericCredential, Set<String>>>): String {
            fun quoted(value: String) = "'" + value.replace("'", "'\\''") + "'"
            return buildString {
                appendLine("# 由 HuliCode 凭据审批注入，请勿打印或提交此文件；凭据修改后自动刷新，重新 source 即为最新值")
                entries.forEach { (credential, aliases) ->
                    aliases.sorted().forEach { envVar ->
                        appendLine("export $envVar=${quoted(credential.secret)}")
                        appendLine("export ${envVar}_USERNAME=${quoted(credential.username)}")
                        appendLine("export ${envVar}_SERVER=${quoted(credential.server)}")
                    }
                }
            }
        }
    }
}
