package com.hulicode.feature.settings.domain.service

import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.shellQuote
import com.hulicode.feature.agent.domain.phone.RootManager
import com.hulicode.feature.agent.domain.phone.RootState
import com.hulicode.feature.agent.domain.shizuku.ShizukuManager
import com.hulicode.feature.agent.domain.shizuku.ShizukuState
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * 应用内更新的静默安装入口：Root → Shizuku → 系统安装器。
 *
 * 系统安装器回退由 [com.hulicode.core.util.ApkInstaller] 负责；这里只在静默通道可用时
 * 返回 [Result.Installed]，否则返回 [Result.Unavailable] 让调用方继续走系统安装器。
 * 静默安装失败不直接向用户报错，避免在部分 ROM 上阻断原本可用的系统安装路径。
 */
@Singleton
class UpdateApkInstaller @Inject constructor(
    private val rootManager: RootManager,
    private val shizukuManager: ShizukuManager
) {
    enum class Method {
        ROOT,
        SHIZUKU
    }

    sealed interface Result {
        data class Installed(val method: Method) : Result
        data object Unavailable : Result
    }

    private companion object {
        const val TAG = "UpdateApkInstaller"
        const val INSTALL_TIMEOUT_MS = 120_000L
    }

    /** 当前已知可用的静默安装方式；不触发 Root 授权弹窗。 */
    fun hasReadySilentInstaller(): Boolean =
        rootManager.state.value == RootState.READY ||
            shizukuManager.state.value == ShizukuState.READY

    suspend fun install(apk: File): Result {
        if (!apk.isFile) return Result.Unavailable

        // Root 已授权时优先 Root；若 Root 尚未检测而 Shizuku 已就绪，先用 Shizuku，避免无谓的 Root 授权弹窗。
        if (rootManager.state.value == RootState.READY) {
            val result = attemptRoot(apk)
            if (result != null) return result
        }

        try {
            shizukuManager.refreshState()
        } catch (e: Exception) {
            FileLogger.w(TAG, "刷新 Shizuku 状态失败：${e.message}")
        }
        if (shizukuManager.state.value == ShizukuState.READY) {
            val failure = tryShizukuInstall(apk)
            if (failure == null) return Result.Installed(Method.SHIZUKU)
            FileLogger.w(TAG, "Shizuku 安装失败，尝试其他方式：$failure")
        }

        if (rootManager.state.value == RootState.UNKNOWN) {
            val rootState = try {
                rootManager.checkRoot()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "Root 探测失败，跳过 Root 安装：${e.message}")
                rootManager.state.value
            }
            if (rootState == RootState.READY) {
                val result = attemptRoot(apk)
                if (result != null) return result
            }
        }
        return Result.Unavailable
    }

    private suspend fun attemptRoot(apk: File): Result? {
        val failure = tryRootInstall(apk)
        if (failure == null) return Result.Installed(Method.ROOT)
        FileLogger.w(TAG, "Root 安装失败，尝试其他方式：$failure")
        return null
    }

    private suspend fun tryRootInstall(apk: File): String? = try {
        val result = rootManager.runCommand(
            "pm install -r ${shellQuote(apk.absolutePath)}",
            INSTALL_TIMEOUT_MS
        )
        if (isPmInstallSuccess(result.exitCode, result.output)) null
        else "exit=${result.exitCode}, output=${result.output.take(200)}"
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e.message ?: e.javaClass.simpleName
    }

    private suspend fun tryShizukuInstall(apk: File): String? = try {
        val result = shizukuManager.installApk(apk, INSTALL_TIMEOUT_MS)
        if (isPmInstallSuccess(result.exitCode, result.output)) null
        else "exit=${result.exitCode}, output=${result.output.take(200)}"
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e.message ?: e.javaClass.simpleName
    }
}

/** `pm install` 可能退出码为 0 但输出 Failure；两类失败都要识别。 */
internal fun isPmInstallSuccess(exitCode: Int, output: String): Boolean {
    if (exitCode != 0) return false
    val lower = output.lowercase()
    return "failure" !in lower && "failed" !in lower &&
        "install_failed" !in lower && "error:" !in lower && "exception" !in lower
}
