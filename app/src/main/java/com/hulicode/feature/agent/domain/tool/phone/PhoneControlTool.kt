package com.hulicode.feature.agent.domain.tool.phone

import android.content.Context
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.phone.AccessibilityControlManager
import com.hulicode.feature.agent.domain.phone.PhoneUiSelector
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ParameterType
import com.hulicode.feature.agent.domain.tool.PendingToolPermission
import com.hulicode.feature.agent.domain.tool.ToolCapability
import com.hulicode.feature.agent.domain.tool.ToolParameter
import com.hulicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.hulicode.feature.agent.domain.tool.ToolResult
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * 通过无障碍服务控制手机的工具：读取当前界面节点树，并执行点击、长按、滑动、文本输入与系统动作。
 *
 * 需用户在系统设置中开启 HuliCode 无障碍服务；按高危工具处理，每次调用均需用户确认且不可记忆。
 */
class PhoneControlTool @Inject constructor(
    private val accessibilityControlManager: AccessibilityControlManager,
    @param:ApplicationContext private val context: Context
) : AgentTool() {
    private companion object {
        const val TAG = "PhoneControlTool"
    }

    override val name = "PhoneControl"

    override val description =
        "通过无障碍服务直接控制手机界面：dump 读取当前界面节点树；tap/click/longClick/swipe 执行点击、长按、滑动；" +
            "inputText 向输入框输入文本；globalAction 执行返回/主页/最近任务等系统动作。" +
            "打开 QQ/微信等 App、给联系人发消息、点击/输入等手机界面操作应直接使用本工具，不要先检查 QQ/微信桥接（ImBridge*）。" +
            "给指定联系人发消息时优先点顶部搜索框输入联系人名，从搜索结果进入会话后输入并发送，不要先滚动会话列表或进入通讯录逐层找人。" +
            "需在「设置 → 软件权限 → 无障碍服务」中开启；BUILD/AUTO 模式每次调用均需用户确认、不可记忆（设备类高危工具不随 AUTO 静默放行）。建议先 dump 查看界面再操作。"

    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.CONTROL_DEVICE)

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "操作类型：dump（读取界面）、tap（点击坐标）、click（点击节点）、longClick（长按）、swipe（滑动）、inputText（输入文本）、globalAction（系统动作）",
            required = true,
            enum = listOf("dump", "tap", "click", "longClick", "swipe", "inputText", "globalAction")
        ),
        "x" to ToolParameter(
            name = "x",
            type = ParameterType.INTEGER,
            description = "点击或长按的屏幕 X 坐标",
            required = false
        ),
        "y" to ToolParameter(
            name = "y",
            type = ParameterType.INTEGER,
            description = "点击或长按的屏幕 Y 坐标",
            required = false
        ),
        "x1" to ToolParameter(
            name = "x1",
            type = ParameterType.INTEGER,
            description = "滑动的起始 X 坐标",
            required = false
        ),
        "y1" to ToolParameter(
            name = "y1",
            type = ParameterType.INTEGER,
            description = "滑动的起始 Y 坐标",
            required = false
        ),
        "x2" to ToolParameter(
            name = "x2",
            type = ParameterType.INTEGER,
            description = "滑动的结束 X 坐标",
            required = false
        ),
        "y2" to ToolParameter(
            name = "y2",
            type = ParameterType.INTEGER,
            description = "滑动的结束 Y 坐标",
            required = false
        ),
        "text" to ToolParameter(
            name = "text",
            type = ParameterType.STRING,
            description = "节点匹配文本（click/longClick 等）；inputText 时为要输入的文本",
            required = false
        ),
        "textContains" to ToolParameter(
            name = "textContains",
            type = ParameterType.STRING,
            description = "节点文本包含该子串（不区分大小写）",
            required = false
        ),
        "contentDescription" to ToolParameter(
            name = "contentDescription",
            type = ParameterType.STRING,
            description = "节点内容描述（无障碍描述）",
            required = false
        ),
        "viewId" to ToolParameter(
            name = "viewId",
            type = ParameterType.STRING,
            description = "节点资源 ID（完整名称或 :id/ 之后的短名）",
            required = false
        ),
        "index" to ToolParameter(
            name = "index",
            type = ParameterType.INTEGER,
            description = "多个节点匹配时选择第几个（从 0 开始，默认 0）",
            required = false
        ),
        "durationMs" to ToolParameter(
            name = "durationMs",
            type = ParameterType.INTEGER,
            description = "长按或滑动的持续时间（毫秒）",
            required = false
        ),
        "globalAction" to ToolParameter(
            name = "globalAction",
            type = ParameterType.STRING,
            description = "系统动作：back / home / recents / notifications / quickSettings / powerDialog / lockScreen",
            required = false,
            enum = listOf("back", "home", "recents", "notifications", "quickSettings", "powerDialog", "lockScreen")
        ),
        "maxNodes" to ToolParameter(
            name = "maxNodes",
            type = ParameterType.INTEGER,
            description = "dump 最多返回的节点数（默认 200，上限 500）",
            required = false
        )
    )

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val action = args["action"]?.jsonPrimitive?.contentOrNull ?: "未知动作"
        return PendingToolPermission(
            id = callId,
            toolName = name,
            title = context.getString(R.string.tool_phone_permission_title),
            summary = "$action ${argsPreview.take(200)}".trim(),
            details = context.getString(R.string.tool_phone_permission_details, action, argsPreview),
            argsPreview = argsPreview
        )
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?: return ToolResult.Error("缺少必需参数：action")
        return try {
            val message = when (action) {
                "dump" -> accessibilityControlManager.dumpUi(readInt(args, "maxNodes") ?: 200)
                "tap" -> {
                    val x = readInt(args, "x") ?: return ToolResult.Error("缺少必需参数：x")
                    val y = readInt(args, "y") ?: return ToolResult.Error("缺少必需参数：y")
                    accessibilityControlManager.tap(x, y)
                }
                "click" -> {
                    val selector = parseSelector(args)
                        ?: return ToolResult.Error("缺少节点选择条件：请提供 text、textContains、contentDescription 或 viewId")
                    accessibilityControlManager.click(selector)
                }
                "longClick" -> {
                    val selector = parseSelector(args)
                    val x = readInt(args, "x")
                    val y = readInt(args, "y")
                    if (selector == null && (x == null || y == null)) {
                        return ToolResult.Error("请提供节点选择条件或 x/y 坐标")
                    }
                    accessibilityControlManager.longClick(selector, x, y, readInt(args, "durationMs")?.toLong() ?: 600L)
                }
                "swipe" -> {
                    val x1 = readInt(args, "x1") ?: return ToolResult.Error("缺少必需参数：x1")
                    val y1 = readInt(args, "y1") ?: return ToolResult.Error("缺少必需参数：y1")
                    val x2 = readInt(args, "x2") ?: return ToolResult.Error("缺少必需参数：x2")
                    val y2 = readInt(args, "y2") ?: return ToolResult.Error("缺少必需参数：y2")
                    accessibilityControlManager.swipe(
                        x1, y1, x2, y2,
                        readInt(args, "durationMs")?.toLong() ?: 300L
                    )
                }
                "inputtext" -> {
                    val text = args["text"]?.jsonPrimitive?.contentOrNull
                        ?: return ToolResult.Error("缺少必需参数：text")
                    accessibilityControlManager.inputText(text, parseSelector(args, includeText = false))
                }
                "globalaction" -> {
                    val globalAction = args["globalAction"]?.jsonPrimitive?.contentOrNull?.trim()
                        ?: return ToolResult.Error("缺少必需参数：globalAction")
                    accessibilityControlManager.globalAction(globalAction)
                }
                else -> return ToolResult.Error("不支持的操作：$action")
            }
            ToolResult.Success(JsonPrimitive(message))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "PhoneControl $action 失败", e)
            ToolResult.Error("控制手机失败：${e.message}")
        }
    }

    private fun readInt(args: Map<String, JsonElement>, key: String): Int? =
        args[key]?.jsonPrimitive?.intOrNull

    private fun parseSelector(args: Map<String, JsonElement>, includeText: Boolean = true): PhoneUiSelector? {
        val selector = PhoneUiSelector(
            text = if (includeText) args["text"]?.jsonPrimitive?.contentOrNull else null,
            textContains = args["textContains"]?.jsonPrimitive?.contentOrNull,
            contentDescription = args["contentDescription"]?.jsonPrimitive?.contentOrNull,
            viewId = args["viewId"]?.jsonPrimitive?.contentOrNull,
            index = readInt(args, "index") ?: 0
        )
        return selector.takeUnless { it.isEmpty }
    }
}
