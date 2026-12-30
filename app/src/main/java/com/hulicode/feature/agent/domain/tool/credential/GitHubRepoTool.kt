package com.hulicode.feature.agent.domain.tool.credential

import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ParameterType
import com.hulicode.feature.agent.domain.tool.PendingToolPermission
import com.hulicode.feature.agent.domain.tool.ToolCapability
import com.hulicode.feature.agent.domain.tool.ToolParameter
import com.hulicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.hulicode.feature.agent.domain.tool.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

/**
 * GitHub 仓库端口：由 credentials feature 实现。令牌只在宿主侧使用，
 * 永不回传 AI / 容器；AI 拿到的是仓库地址，随后 git push 走 credential helper 注入。
 *
 * 背景：GitHub 一键授权是 GitHub App（hulicode-app）设备码流，令牌权限 =
 * App 细粒度权限 ∩ 安装时选中的仓库。AI 在容器里没有令牌明文（设计如此），
 * 因此无法用 gh/curl 调 API 建仓；建仓必须经本工具在宿主侧完成。
 */
interface GitHubRepoPort {
    data class RepoResult(
        val fullName: String,
        val cloneUrl: String,
        val htmlUrl: String,
        val privateRepo: Boolean,
        val created: Boolean,
        val note: String
    )

    /** 查看当前 GitHub 授权状态：账号、App 是否安装、安装范围与权限。 */
    suspend fun status(): String

    /** 在已授权账号下创建仓库（已存在则返回现有仓库），并尽量把仓库加入 App 安装范围。 */
    suspend fun createRepo(name: String, privateRepo: Boolean, description: String): RepoResult
}

class GitHubRepoTool @Inject constructor(
    private val port: GitHubRepoPort
) : AgentTool() {

    override val name = "githubRepo"
    override val description = "用软件里已授权的 GitHub 账号创建仓库 / 查看授权状态。令牌在宿主侧使用，不会给你明文：" +
        "不要用 gh、curl 或环境变量找 GitHub 令牌，也不要让用户把令牌粘贴到对话。" +
        "只有用户在对话里明确要求创建仓库时才能 action=create（name 必填，private 默认 true），" +
        "不得因为要保存/分享代码就擅自建仓；建仓批准不等于绑定或上传同意，" +
        "git remote add 与 git push 会另行逐次弹窗确认，未经用户同意不得执行。" +
        "action=status 查看授权账号、hulicode-app 是否安装及权限范围；建仓或推送报 403/404 时先 status 核对，再按返回提示让用户处理，不要反复重试。"
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.NETWORK_WRITE)

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> =
        if (normalizeAction(args) == "status") setOf(ToolCapability.NETWORK_READ) else capabilities

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            "action", ParameterType.STRING,
            "create=创建仓库；status=查看 GitHub 授权/安装/权限状态",
            enum = listOf("create", "status")
        ),
        "name" to ToolParameter("name", ParameterType.STRING, "仓库名（create 必填，仅字母/数字/._-）", required = false),
        "private" to ToolParameter("private", ParameterType.BOOLEAN, "是否私有仓库，默认 true", required = false),
        "description" to ToolParameter("description", ParameterType.STRING, "仓库描述（可选）", required = false)
    )

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val action = normalizeAction(args).ifBlank { "status" }
        val repoName = args["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            .filterNot { it.isISOControl() }.take(100)
        // 审批与执行同一解析口径：private 非布尔值时执行默认私有，审批
        // 也必须报私有；描述全量展示（执行超 350 字直接拒绝，不截断落盘）。
        val privateRepo = args["private"]?.jsonPrimitive?.booleanOrNull ?: true
        val visibility = if (action == "create") {
            if (privateRepo) "private" else "PUBLIC (anyone can see this repository)"
        } else {
            "-"
        }
        val description = args["description"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            .filterNot { it.isISOControl() && it != '\n' }
        val scopeNote = if (action == "create") {
            "If a same-name repository already exists it is reused ONLY when its " +
                "visibility matches the request above (mismatch is rejected, nothing is changed); " +
                "the repository may be added to the hulicode-app installation scope, " +
                "expanding which repositories the app token can access."
        } else {
            "-"
        }
        return PendingToolPermission(
            id = callId,
            toolName = name,
            titleRes = com.hulicode.R.string.tool_confirm_github_repo_title,
            summaryRes = if (action == "create") {
                com.hulicode.R.string.tool_confirm_github_repo_summary_create
            } else {
                com.hulicode.R.string.tool_confirm_github_repo_summary_status
            },
            summaryArgs = listOf(repoName, visibility),
            detailsRes = com.hulicode.R.string.tool_confirm_github_repo_details,
            detailsArgs = listOf(action, repoName, visibility, description.ifBlank { "-" }, scopeNote),
            argsPreview = argsPreview,
            // 建仓/扩大安装范围必须 App 内看完可见性再批准，通知不得盲批。
            requiresInAppConfirmation = action == "create"
        )
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val action = normalizeAction(args)
        return try {
            when (action) {
                "status" -> ToolResult.Success(JsonPrimitive(port.status()))
                "create" -> {
                    val repoName = args["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (repoName.isBlank()) return ToolResult.Error("create 缺少必需参数：name")
                    val privateRepo = args["private"]?.jsonPrimitive?.booleanOrNull ?: true
                    val description = args["description"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (description.length > 350) {
                        return ToolResult.Error("description 超过 350 字符上限，拒绝建仓（审批展示与落盘必须一致，不截断）")
                    }
                    val r = port.createRepo(repoName, privateRepo, description)
                    ToolResult.Success(JsonPrimitive(buildString {
                        appendLine(if (r.created) "已创建仓库 ${r.fullName}" else "仓库已存在 ${r.fullName}")
                        appendLine("clone 地址：${r.cloneUrl}")
                        appendLine("网页：${r.htmlUrl}（${if (r.privateRepo) "私有" else "公开"}）")
                        if (r.note.isNotBlank()) appendLine(r.note)
                        append("仓库尚未绑定到本对话、代码尚未上传。绑定远程（git remote add）与上传（git push）须经用户同意并会逐次弹窗确认，不要擅自执行；凭据由软件自动注入，不要找令牌明文。")
                    }))
                }
                else -> ToolResult.Error("未知的 action：$action（可用 create / status）")
            }
        } catch (e: CancellationException) {
            // 取消必须重抛：吞掉会让已取消的轮次继续把失败当普通
            // 工具结果回给模型，结构化并发也失去取消信号。
            throw e
        } catch (e: Exception) {
            ToolResult.Error(e.message ?: "GitHub 仓库操作失败")
        }
    }

    private companion object {
        fun normalizeAction(args: Map<String, JsonElement>): String =
            args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()
    }
}
