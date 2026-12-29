package com.hulicode.feature.credentials.data

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.hulicode.core.net.AppProxy
import com.hulicode.core.net.addCleartextPolicy
import com.hulicode.feature.agent.domain.tool.credential.GitHubRepoPort
import com.hulicode.feature.credentials.data.remote.readBoundedString
import com.hulicode.feature.credentials.domain.GITHUB_APP_INSTALL_URL
import com.hulicode.feature.credentials.domain.GITHUB_APP_SLUG
import com.hulicode.feature.credentials.domain.repository.CredentialRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

/**
 * AI 建仓的宿主侧实现：用凭据页已授权的 GitHub 令牌调 api.github.com。
 *
 * 一键授权是 GitHub App（hulicode-app）用户令牌，权限 = App 细粒度权限 ∩
 * 安装选中的仓库：没装 App / 只选了部分仓库 / App 没开 Contents 写权限时，
 * 建仓与 push 都会 403/404——这不是令牌失效，错误信息里明确告诉用户去哪补。
 * 令牌只在本类内使用，不回传 AI、不进容器环境。
 */
@Singleton
class GitHubRepoService @Inject constructor(
    private val repository: CredentialRepository,
    private val oauthRefresher: OAuthTokenRefresher
) : GitHubRepoPort {

    private companion object {
        const val API = "https://api.github.com"
        val JSON = "application/json; charset=utf-8".toMediaType()
        val REPO_NAME = Regex("[A-Za-z0-9._-]{1,100}")
        val CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder().addCleartextPolicy()
                .proxyAuthenticator(AppProxy.okHttpAuthenticator)
                .followRedirects(false).followSslRedirects(false)
                .build()
        }
    }

    private data class Auth(val username: String, val token: String)

    private suspend fun auth(): Auth {
        val cred = repository.findForHost("github.com")
            ?: throw IllegalStateException(
                "还没有 GitHub 授权：请用户先在「凭证」页点 github.com 一键授权，授权后还要安装 hulicode-app 并选择仓库（建议选 All repositories）。"
            )
        val refreshed = oauthRefresher.refreshIfExpired(cred)
        if (refreshed.token.isBlank()) throw IllegalStateException("GitHub 令牌为空，请用户在「凭证」页重新授权。")
        return Auth(refreshed.username, refreshed.token)
    }

    private fun request(auth: Auth, method: String, path: String, body: JsonObject? = null): Pair<Int, JsonObject?> {
        val builder = Request.Builder()
            .url(API + path)
            .header("Accept", "application/vnd.github+json")
            .header("Authorization", "Bearer ${auth.token}")
            .header("X-GitHub-Api-Version", "2022-11-28")
        when (method) {
            "GET" -> builder.get()
            "PUT" -> builder.put((body?.toString() ?: "").toRequestBody(JSON))
            else -> builder.post((body?.toString() ?: "{}").toRequestBody(JSON))
        }
        CLIENT.newCall(builder.build()).execute().use { resp ->
            val text = resp.readBoundedString()
            val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            return resp.code to obj
        }
    }

    private fun permissionHint(code: Int, obj: JsonObject?): String {
        val msg = obj?.str("message").orEmpty()
        return "GitHub API 返回 $code${if (msg.isNotBlank()) "：$msg" else ""}。" +
            "一键授权是 GitHub App 令牌，权限受 App 设置与安装范围限制：请用户确认 " +
            "① 已安装 hulicode-app 且仓库范围选 All repositories（安装页 $GITHUB_APP_INSTALL_URL）；" +
            "② App 权限已开 Contents: Read and write、Workflows: Read and write、" +
            "Repository creation: Read and write（最小权限；旧的 Administration 写权限也可），" +
            "改完权限后在安装设置里接受新权限、再在「凭证」页重新授权。" +
            "不要让用户把令牌粘贴到对话。"
    }

    override suspend fun status(): String = withContext(Dispatchers.IO) {
        val auth = auth()
        val (userCode, user) = request(auth, "GET", "/user")
        if (userCode != 200) throw IllegalStateException(permissionHint(userCode, user))
        val login = user?.str("login").orEmpty().ifBlank { auth.username }
        val (instCode, inst) = request(auth, "GET", "/user/installations?per_page=100")
        val installation = inst?.get("installations")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject }
            ?.firstOrNull { it.str("app_slug") == GITHUB_APP_SLUG }
        buildString {
            appendLine("GitHub 账号：$login（令牌有效，宿主侧使用，不回传明文）")
            if (instCode != 200 || installation == null) {
                append("hulicode-app 未安装或查不到安装：令牌没有仓库访问权，建仓/push 会失败。" +
                    "请用户打开安装页选择 All repositories：$GITHUB_APP_INSTALL_URL")
            } else {
                val selection = installation.str("repository_selection")
                val perms = installation.get("permissions")?.takeIf { it.isJsonObject }?.asJsonObject
                fun perm(key: String) = perms?.str(key).orEmpty().ifBlank { "无" }
                appendLine("hulicode-app 已安装，仓库范围：${if (selection == "all") "全部仓库" else "选中的仓库（新仓库需加入安装范围，create 会自动尝试加入）"}")
                append("权限：Contents=${perm("contents")}，Workflows=${perm("workflows")}，" +
                    "Repository creation=${perm("repository_creation")}，Administration=${perm("administration")}，" +
                    "Installation repositories=${perm("installation_repositories")}。" +
                    "建仓需要 Repository creation（或 Administration）写权限，push 需要 Contents 写权限（改工作流文件另需 Workflows 写权限）；缺哪项请用户去 App 设置补开、在安装设置接受新权限后重新授权。")
            }
        }
    }

    override suspend fun createRepo(
        name: String,
        privateRepo: Boolean,
        description: String
    ): GitHubRepoPort.RepoResult = withContext(Dispatchers.IO) {
        val repoName = name.trim()
        require(REPO_NAME.matches(repoName) && repoName != "." && repoName != "..") {
            "仓库名不合法：只能用字母、数字、. _ -，长度 1-100。"
        }
        val auth = auth()
        val body = JsonObject().apply {
            addProperty("name", repoName)
            addProperty("private", privateRepo)
            if (description.isNotBlank()) addProperty("description", description.take(350))
            addProperty("auto_init", false)
        }
        var (code, obj) = request(auth, "POST", "/user/repos", body)
        var created = code == 201
        if (code == 422) {
            // 多半是同名仓库已存在：查现有仓库，仅当可见性与本次请求一致
            // 才复用。请求私有却复用公开仓会让随后 push 的代码公开，
            // 请求公开却复用私有仓也会误导用户；不一致直接拒绝，且不
            // 扩大 App 安装范围、不做任何修改。
            val (getCode, getObj) = request(auth, "GET", "/repos/${auth.username}/$repoName")
            if (getCode == 200 && getObj != null) {
                val existingPrivate = getObj.get("private")
                    ?.takeIf { it.isJsonPrimitive }
                    ?.let { runCatching { it.asBoolean }.getOrNull() }
                // private 字段缺失/非布尔时 fail-closed：此前缺失按
                // 一致复用，请求私有却可能复用公开仓，随后 push 的
                // 代码直接公开。核实不了可见性就不复用、不改安装范围。
                if (existingPrivate == null) {
                    throw IllegalStateException(
                        "同名仓库 ${auth.username}/$repoName 已存在，但 GitHub 返回里" +
                            "缺少 private 可见性字段，无法核实与本次请求的" +
                            (if (privateRepo) "私有" else "公开") +
                            "是否一致，已拒绝复用且未做任何修改；请先在 GitHub 上" +
                            "确认该仓库可见性后再重试，或换仓库名。"
                    )
                }
                if (existingPrivate != privateRepo) {
                    throw IllegalStateException(
                        "同名仓库 ${auth.username}/$repoName 已存在且为" +
                            (if (existingPrivate) "私有" else "公开") +
                            "，与本次请求的" + (if (privateRepo) "私有" else "公开") +
                            "不一致，已拒绝复用且未做任何修改；请换仓库名，或先在 GitHub 上确认该仓库可见性后再重试。"
                    )
                }
                code = 200; obj = getObj; created = false
            }
        }
        if ((code != 201 && code != 200) || obj == null) {
            throw IllegalStateException(permissionHint(code, obj))
        }
        // 新建/复用都必须核实实际可见性与请求一致才继续（扩安装
        // 范围、返回 clone 地址供 push）：private 缺失此前默认按
        // 请求值回报，请求私有却建出公开仓也会被报成私有。
        val verifiedPrivate = obj.get("private")
            ?.takeIf { it.isJsonPrimitive }
            ?.let { runCatching { it.asBoolean }.getOrNull() }
        if (verifiedPrivate == null || verifiedPrivate != privateRepo) {
            throw IllegalStateException(
                "仓库 ${auth.username}/$repoName " +
                    (if (created) "已创建" else "已存在") +
                    "，但 GitHub 返回的可见性" +
                    (if (verifiedPrivate == null) "缺失、无法核实"
                    else "为" + (if (verifiedPrivate) "私有" else "公开")) +
                    "，与本次请求的" + (if (privateRepo) "私有" else "公开") +
                    "不一致或不可核实，已停止且未扩大 App 安装范围；" +
                    "请勿 push，先在 GitHub 上确认该仓库可见性，必要时改可见性或删除后重试。"
            )
        }
        val repoId = obj.get("id")?.takeIf { !it.isJsonNull }?.let { runCatching { it.asLong }.getOrNull() }
        val note = ensureInstalled(auth, repoId)
        GitHubRepoPort.RepoResult(
            fullName = obj.str("full_name").ifBlank { "${auth.username}/$repoName" },
            cloneUrl = obj.str("clone_url").ifBlank { "https://github.com/${auth.username}/$repoName.git" },
            htmlUrl = obj.str("html_url").ifBlank { "https://github.com/${auth.username}/$repoName" },
            privateRepo = verifiedPrivate,
            created = created,
            note = note
        )
    }

    /** 把仓库加入 App 安装范围（选了部分仓库时新仓默认不在范围内，push 会 403）。失败只提示不中断。 */
    private fun ensureInstalled(auth: Auth, repoId: Long?): String {
        if (repoId == null) return ""
        return runCatching {
            val (code, inst) = request(auth, "GET", "/user/installations?per_page=100")
            if (code != 200) return@runCatching ""
            val installation = inst?.get("installations")?.takeIf { it.isJsonArray }?.asJsonArray
                ?.mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject }
                ?.firstOrNull { it.str("app_slug") == GITHUB_APP_SLUG } ?: return@runCatching ""
            if (installation.str("repository_selection") == "all") return@runCatching ""
            val installationId = installation.get("id")?.let { runCatching { it.asLong }.getOrNull() }
                ?: return@runCatching ""
            val (putCode, _) = request(auth, "PUT", "/user/installations/$installationId/repositories/$repoId")
            if (putCode == 204) {
                "已把该仓库加入 hulicode-app 安装范围，可直接 push。"
            } else {
                "注意：没能自动把仓库加入 hulicode-app 安装范围（HTTP $putCode），push 若 403，请用户在安装页把该仓库勾上或改选 All repositories：$GITHUB_APP_INSTALL_URL"
            }
        }.getOrDefault("")
    }

    private fun JsonObject.str(key: String): String =
        get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }
            ?.let { runCatching { it.asString }.getOrNull() }.orEmpty()
}
