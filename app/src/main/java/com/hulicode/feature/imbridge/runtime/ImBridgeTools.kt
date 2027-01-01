package com.hulicode.feature.imbridge.runtime

import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ParameterType
import com.hulicode.feature.agent.domain.tool.ToolCapability
import com.hulicode.feature.agent.domain.tool.ToolParameter
import com.hulicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.hulicode.feature.agent.domain.tool.ToolResult
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** 查看原生 QQ / 微信 / 企业微信消息桥接状态。 */
class ImBridgeStatusTool @Inject constructor(
    private val manager: ImBridgeManager
) : AgentTool() {
    override val name = "ImBridgeStatus"
    override val description = "【仅 HuliCode 原生 QQ/微信/企业微信桥接】查看桥接状态（连接/启用/固定会话/QQ 白名单/待审批）。普通打开手机 QQ/微信 App、给联系人发消息不要用，应直接 PhoneControl；仅用户明确要求桥接相关时使用。"
    override val permissionPolicy = ToolPermissionPolicy.AUTO_APPROVE
    override val parameters: Map<String, ToolParameter> = emptyMap()

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult =
        try {
            ToolResult.Success(JsonPrimitive(manager.statusSummary()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.e("ImBridgeTools", "读取桥接状态失败", e)
            ToolResult.Error("读取桥接状态失败：${e.message ?: e.javaClass.simpleName}")
        }
}

/** 向已绑定的 QQ / 微信 / 企业微信对端发送一条消息。 */
class ImBridgeSendTool @Inject constructor(
    private val manager: ImBridgeManager
) : AgentTool() {
    override val name = "ImBridgeSend"
    override val description = "【仅 HuliCode 原生 QQ/微信/企业微信桥接】向已绑定的 qq/wx/wecom 机器人对端推送文本（省略 peerId 发最近活跃对端），用于向桥接聊天汇报进度/投递结果。不要用它在手机 App 里给普通联系人发消息，那类任务用 PhoneControl/Shizuku。"
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.NETWORK_WRITE)

    override val parameters: Map<String, ToolParameter> = mapOf(
        "text" to ToolParameter(
            name = "text",
            type = ParameterType.STRING,
            description = "要发送的文本消息",
            required = true
        ),
        "peerId" to ToolParameter(
            name = "peerId",
            type = ParameterType.STRING,
            description = "可选，形如 qq:<账号id>:c2c:<openid>、wx:<账号id>:<id> 或 wecom:<账号id>:<目标>；省略则发给最近活跃的对端",
            required = false
        )
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val text = args["text"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return ToolResult.Error("缺少必需参数：text")
        val peerId = args["peerId"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        return try {
            val (ok, message) = manager.sendToPeer(text, peerId)
            if (ok) ToolResult.Success(JsonPrimitive("已发送到 $message")) else ToolResult.Error(message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.e("ImBridgeTools", "桥接发送失败", e)
            ToolResult.Error("发送失败：${e.message ?: e.javaClass.simpleName}")
        }
    }
}
