package com.hulicode.feature.agent.domain.tool.phone

import android.content.Context
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.phone.RootManager
import com.hulicode.feature.agent.domain.phone.RootState
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ParameterType
import com.hulicode.feature.agent.domain.tool.PendingToolPermission
import com.hulicode.feature.agent.domain.tool.ToolCapability
import com.hulicode.feature.agent.domain.tool.ToolParameter
import com.hulicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.hulicode.feature.agent.domain.tool.ToolResult
import com.hulicode.feature.execution.domain.BoundedOutput
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * 通过 root 权限在宿主 Android 系统执行命令的工具。
 *
 * 需设备已 Root 且用户授予本应用 root 权限；按高危工具处理，每次调用均需用户确认且不可记忆。
 */
class RootTool @Inject constructor(
    private val rootManager: RootManager,
    @param:ApplicationContext private val context: Context
) : AgentTool() {
    private companion object {
        const val TAG = "RootTool"
        const val DEFAULT_TIMEOUT_SECONDS = 120L
        const val MAX_TIMEOUT_SECONDS = 1_800L
    }

    override val name = "Root"

    override val description =
        "通过 root 权限在宿主 Android 系统执行命令（如 pm/am/cmd、pm install -r 安装 APK、修改系统文件等）。" +
            "需设备已 Root 并授予本应用 root 权限；BUILD/AUTO 模式每次调用均需用户确认、不可记忆（设备类高危工具不随 AUTO 静默放行）。"

    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)

    override val parameters: Map<String, ToolParameter> = mapOf(
        "command" to ToolParameter(
            name = "command",
            type = ParameterType.STRING,
            description = "要通过 root 权限执行的 Shell 命令",
            required = true
        ),
        "timeout" to ToolParameter(
            name = "timeout",
            type = ParameterType.INTEGER,
            description = "命令最长执行时间（秒），超时将被强制终止。默认 $DEFAULT_TIMEOUT_SECONDS 秒，上限 $MAX_TIMEOUT_SECONDS 秒。",
            required = false
        )
    )

    private fun resolveTimeoutMs(args: Map<String, JsonElement>): Long {
        val seconds = args["timeout"]?.jsonPrimitive?.longOrNull ?: DEFAULT_TIMEOUT_SECONDS
        return seconds.coerceIn(1L, MAX_TIMEOUT_SECONDS) * 1000L
    }

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val command = args["command"]?.jsonPrimitive?.contentOrNull ?: "未知命令"
        val timeoutSeconds = resolveTimeoutMs(args) / 1000L
        return PendingToolPermission(
            id = callId,
            toolName = name,
            title = context.getString(R.string.tool_root_permission_title),
            summary = command,
            details = context.getString(R.string.tool_root_permission_details, timeoutSeconds),
            argsPreview = argsPreview
        )
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val command = args["command"]?.jsonPrimitive?.contentOrNull
            ?: return ToolResult.Error("缺少必需参数：command")

        val state = if (rootManager.state.value == RootState.READY) {
            RootState.READY
        } else {
            rootManager.checkRoot()
        }
        if (state != RootState.READY) {
            return ToolResult.Error("Root 未就绪：${stateHint(state)}", code = "ROOT_NOT_READY")
        }

        return try {
            val timeoutMs = resolveTimeoutMs(args)
            FileLogger.d(TAG, "Root exec (timeout=${timeoutMs}ms): $command")
            val result = rootManager.runCommand(command, timeoutMs)
            val output = BoundedOutput().apply { append(result.output) }.build()
            FileLogger.v(TAG, "Root exec 完成，输出 ${result.output.length} 字符，退出码 ${result.exitCode}")
            ToolResult.Success(JsonPrimitive(output))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "Root exec 失败: $command", e)
            ToolResult.Error("执行 Root 命令失败：${e.message}")
        }
    }

    private fun stateHint(state: RootState): String = when (state) {
        RootState.UNKNOWN -> "尚未检测 Root 权限，请在「设置 → 软件权限 → Root 权限」中检测并授权"
        RootState.UNAVAILABLE -> "未检测到可用的 Root 环境（设备未 Root 或 su 不可用）"
        RootState.DENIED -> "Root 权限未授予，请在 Root 管理器中允许本应用"
        RootState.READY -> ""
    }
}
