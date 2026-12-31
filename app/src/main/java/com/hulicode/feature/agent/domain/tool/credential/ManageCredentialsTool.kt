package com.hulicode.feature.agent.domain.tool.credential

import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ParameterType
import com.hulicode.feature.agent.domain.tool.PendingToolPermission
import com.hulicode.feature.agent.domain.tool.ToolCapability
import com.hulicode.feature.agent.domain.tool.ToolParameter
import com.hulicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.hulicode.feature.agent.domain.tool.ToolResult
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

/**
 * 通用凭据管理工具：列表（仅元数据）、添加（用户已给明文时）、请求用户弹窗添加、
 * 请求使用（审批后注入容器环境变量，明文不回传）、撤销注入。
 */
class ManageCredentialsTool @Inject constructor(
    private val port: CredentialToolPort
) : AgentTool() {

    override val name = "manageCredentials"
    override val description = "管理通用凭据（服务器登录、API 密钥、令牌等，非 Git 平台凭据）。" +
        "action=list 只返回名称/服务器/用户名/掩码，永不返回明文；" +
        "需要新凭据但用户没给明文时，先用 askUserQuestion 提问问清用途、服务器地址、是否需要用户名、凭据类型（已知项不要重复问），问完再用 request_add 弹窗并预填已知项让用户只填密钥，不要一上来就弹凭证窗，也不要索要明文粘贴到对话；" +
        "用户已在对话里明确给了明文时可用 add 保存（会弹审批）；" +
        "要用某条凭据时用 use 请求用户批准，批准后密钥注入容器环境变量，按返回的 source 命令在 Bash 里引用 ${"$"}变量名，不要 cat 环境文件、不要打印变量值；" +
        "用完可用 revoke 撤销注入。"
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.MODIFY_AGENT_CONFIG, ToolCapability.USER_INTERACTION)

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> =
        when (normalizeAction(args)) {
            "list" -> setOf(ToolCapability.READ_AGENT_CONFIG)
            else -> capabilities
        }

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action", type = ParameterType.STRING,
            description = "list=列出凭据元数据；add=保存用户已给的明文凭据；request_add=先 askUserQuestion 问清用途/服务器/用户名/类型后再弹窗请用户填写新凭据（预填已知项）；use=请求批准使用并注入本会话专属环境变量文件（批准只绑定弹窗展示的凭据值，审批期间凭据被修改需重新 use）；revoke=撤销注入",
            enum = listOf("list", "add", "request_add", "use", "revoke")
        ),
        "name" to ToolParameter("name", ParameterType.STRING, "凭据名称（add/request_add 必填；use 可用名称定位）", required = false),
        "server" to ToolParameter("server", ParameterType.STRING, "服务器地址，如 https://example.com 或 192.168.1.1:22（可选）", required = false),
        "username" to ToolParameter("username", ParameterType.STRING, "用户名（可选）", required = false),
        "secret" to ToolParameter("secret", ParameterType.STRING, "密码/密钥明文（仅 add 且用户已明确提供时填）", required = false),
        "note" to ToolParameter("note", ParameterType.STRING, "备注（可选）", required = false),
        "type" to ToolParameter(
            "type", ParameterType.STRING, "类型：PASSWORD/TOKEN/API_KEY/SSH_KEY/OTHER（默认 PASSWORD）",
            required = false, enum = listOf("PASSWORD", "TOKEN", "API_KEY", "SSH_KEY", "OTHER")
        ),
        "credential_id" to ToolParameter("credential_id", ParameterType.STRING, "凭据 id（use 时优先用，list 可查）", required = false),
        "reason" to ToolParameter("reason", ParameterType.STRING, "请求添加/使用的原因（use/request_add 必填，写清具体用途，会展示给用户；不填弹窗会明示未说明用途，用户可能拒绝）", required = false)
    )

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val action = normalizeAction(args).ifBlank { "list" }
        val credName = sanitizeForApproval(
            args["name"]?.jsonPrimitive?.contentOrNull
                ?: args["credential_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        )
        val summaryRes = when (action) {
            "add" -> com.hulicode.R.string.tool_confirm_credentials_summary_add
            "request_add" -> com.hulicode.R.string.tool_confirm_credentials_summary_request_add
            "use" -> com.hulicode.R.string.tool_confirm_credentials_summary_use
            "revoke" -> com.hulicode.R.string.tool_confirm_credentials_summary_revoke
            else -> com.hulicode.R.string.tool_confirm_credentials_summary_list
        }
        // 预览只保留 action 与清洗后的名称：note/reason/server 等字段若被
        // 模型塞入 secret 原文，原样透传会进审批预览与日志。
        val maskedPreview = JsonObject(
            mapOf("action" to JsonPrimitive(action), "name" to JsonPrimitive(credName))
        ).toString()
        return PendingToolPermission(
            id = callId,
            toolName = name,
            titleRes = com.hulicode.R.string.tool_confirm_credentials_title,
            summaryRes = summaryRes,
            summaryArgs = listOf(credName),
            detailsRes = com.hulicode.R.string.tool_confirm_credentials_details,
            detailsArgs = listOf(action, credName),
            argsPreview = maskedPreview
        )
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult = executeInternal(args, sessionId = "")

    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: com.hulicode.feature.agent.domain.model.AgentContext
    ): ToolResult = executeInternal(args, sessionId = context.sessionId.orEmpty())

    private suspend fun executeInternal(args: Map<String, JsonElement>, sessionId: String): ToolResult {
        fun str(key: String) = args[key]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val action = str("action").lowercase().ifBlank { return ToolResult.Error("缺少必需参数：action") }
        return try {
            when (action) {
                "list" -> {
                    val items = port.list()
                    if (items.isEmpty()) {
                        ToolResult.Success(JsonPrimitive("暂无通用凭据。用 request_add 请求用户添加，或让用户在聊天页右上角菜单「凭证」里手动添加。"))
                    } else {
                        val text = items.joinToString("\n") { c ->
                            "- id=${c.id} 名称=${c.name} 服务器=${c.server.ifBlank { "-" }} 用户名=${c.username.ifBlank { "-" }} 类型=${c.type} 密钥=${c.maskedSecret}"
                        }
                        ToolResult.Success(JsonPrimitive(text))
                    }
                }
                "add" -> {
                    val credName = str("name")
                    val secret = args["secret"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (credName.isBlank()) return ToolResult.Error("add 缺少必需参数：name")
                    if (secret.isBlank()) return ToolResult.Error("add 缺少 secret；用户没给明文时改用 request_add 弹窗填写，不要索要明文")
                    val meta = port.add(credName, str("server"), str("username"), secret, str("note"), str("type").ifBlank { "PASSWORD" })
                    ToolResult.Success(JsonPrimitive("已保存凭据「${meta.name}」（id=${meta.id}，密钥 ${meta.maskedSecret}）。后续用 use 请求使用，不要再索要明文。"))
                }
                "request_add" -> {
                    val credName = str("name")
                    if (credName.isBlank()) return ToolResult.Error("request_add 缺少必需参数：name")
                    when (val outcome = port.requestAdd(
                        credName, str("server"), str("username"), str("note"),
                        str("type").ifBlank { "PASSWORD" }, str("reason"), sessionId
                    )) {
                        is CredentialToolPort.RequestAddResult.Added -> {
                            val meta = outcome.meta
                            ToolResult.Success(JsonPrimitive("用户已添加凭据「${meta.name}」（id=${meta.id}，密钥 ${meta.maskedSecret}）。你没有拿到明文，需要使用时用 use 请求批准注入。"))
                        }
                        is CredentialToolPort.RequestAddResult.Failed -> ToolResult.Error(
                            when (outcome.failure) {
                                CredentialToolPort.Failure.USER_CANCELLED ->
                                    "用户取消了凭据添加。不要立即重试，先向用户确认是否还要添加。"
                                CredentialToolPort.Failure.TIMEOUT ->
                                    "凭据添加弹窗 5 分钟未处理已超时（不是用户拒绝）。需要时可重新发起 request_add 并提醒用户及时填写。"
                                CredentialToolPort.Failure.INVALID_REQUEST ->
                                    "凭据添加参数无效（名称为空或过长），修正后重试。"
                                else -> "凭据添加未完成（${outcome.failure}）。"
                            }
                        )
                    }
                }
                "use" -> {
                    val target = str("credential_id").ifBlank { str("name") }
                    if (target.isBlank()) return ToolResult.Error("use 缺少 credential_id 或 name，先 list 查看")
                    when (val outcome = port.requestUse(target, str("reason"), sessionId)) {
                        is CredentialToolPort.RequestUseResult.Approved -> {
                            val result = outcome.result
                            ToolResult.Success(JsonPrimitive(
                                "已批准并注入凭据「${result.name}」。在 Bash 里先执行 ${result.sourceCommand}，再用 \$${result.envVarName} 引用密钥（用户名/服务器变量为 \$${result.envVarName}_USERNAME / \$${result.envVarName}_SERVER）。" +
                                    "环境文件 source 后自删：必须在同一条 Bash 命令内先 source 再使用，跨命令再次使用需重新 use 批准。不要 cat 环境文件、不要 echo 变量值、不要把密钥写进代码或日志。用完调用 revoke 撤销。"
                            ))
                        }
                        is CredentialToolPort.RequestUseResult.Failed -> ToolResult.Error(
                            when (outcome.failure) {
                                CredentialToolPort.Failure.USER_REJECTED ->
                                    "用户在弹窗里拒绝了使用该凭据。不要立即重试，先向用户确认用途。"
                                CredentialToolPort.Failure.TIMEOUT ->
                                    "凭据使用弹窗 5 分钟未处理已超时（不是用户拒绝）。需要时可重新发起 use 并提醒用户及时批准。"
                                CredentialToolPort.Failure.NOT_FOUND ->
                                    "凭据不存在：没有 id 或名称为「$target」的自定义凭据（不是用户拒绝）。先 list 核对 id/名称再重试。"
                                CredentialToolPort.Failure.INVALID_REQUEST ->
                                    "凭据使用参数无效，修正后重试。"
                                CredentialToolPort.Failure.CREDENTIAL_CHANGED ->
                                    "凭据在审批期间被修改或删除，未注入（不是用户拒绝）。重新发起 use 审批即可。"
                                else -> "凭据使用未完成（${outcome.failure}）。"
                            }
                        )
                    }
                }
                "revoke" -> {
                    val done = port.revokeUse(sessionId)
                    ToolResult.Success(JsonPrimitive(if (done) "已撤销凭据注入环境文件。" else "当前没有已注入的凭据环境文件。"))
                }
                else -> ToolResult.Error("未知的 action：$action")
            }
        } catch (e: Exception) {
            FileLogger.e(TAG, "manageCredentials 执行失败 action=$action: ${e.message}", e)
            ToolResult.Error("凭据操作失败：${e.message}")
        }
    }

    private companion object {
        const val TAG = "ManageCredentialsTool"

        // action 单一规范化口径：审批/能力判定与执行一致，防 " add" 以 list 摘要骗批。
        fun normalizeAction(args: Map<String, JsonElement>): String =
            args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()

        /** 审批文案清洗：去控制/bidi/零宽字符并限长，防换行伪造字段。 */
        fun sanitizeForApproval(value: String): String = value
            .filterNot {
                it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' ||
                    it in '\u200B'..'\u200F' || it == '\uFEFF' || it == '\u2028' || it == '\u2029'
            }
            .trim()
            .take(64)
    }
}
