package com.hulicode.feature.agent.domain.phone

import com.hulicode.core.util.FileLogger
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Root 可用状态，供设置页展示与工具执行前判定。 */
enum class RootState {
    /** 尚未检测。 */
    UNKNOWN,

    /** 未检测到可用的 su 环境。 */
    UNAVAILABLE,

    /** 设备已 Root，但本应用尚未获得 root 授权。 */
    DENIED,

    /** 已获得 root 授权。 */
    READY
}

/** 一次 root 命令执行结果。[exitCode] 为 [RootManager.EXIT_TIMEOUT] 表示超时。 */
data class RootCommandResult(val output: String, val exitCode: Int)

/**
 * Root 执行后端：通过 `su -c` 以 root 身份执行宿主 Android 系统命令。
 *
 * 与 Shizuku 相互独立：Shizuku 以 adb shell（uid 2000）身份执行，Root 则拥有最高权限。
 * 仅由用户在工具授权弹窗中逐次批准后调用。
 */
@Singleton
class RootManager @Inject constructor() {
    private companion object {
        const val TAG = "RootManager"
        const val MAX_TIMEOUT_MS = 1_800_000L
        const val CHECK_TIMEOUT_MS = 30_000L
        const val READER_JOIN_TIMEOUT_MS = 2_000L
        const val MAX_OUTPUT_BYTES = 2 * 1024 * 1024
        const val EXIT_TIMEOUT = -1000

        val SU_CANDIDATES = listOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/su/bin/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/ap/bin/su",
            "/data/adb/magisk/su",
            "/debug_ramdisk/su"
        )
    }

    private val _state = MutableStateFlow(RootState.UNKNOWN)
    val state: StateFlow<RootState> = _state.asStateFlow()

    private val checkMutex = Mutex()

    private fun findSuBinary(): String? =
        SU_CANDIDATES.firstOrNull { runCatching { File(it).exists() }.getOrDefault(false) }

    private fun suCommand(): String = findSuBinary() ?: "su"

    /** 检测并请求 root 授权（部分 Root 管理器会在首次调用 su 时弹窗询问）。 */
    suspend fun checkRoot(): RootState = checkMutex.withLock {
        val result = try {
            withContext(Dispatchers.IO) { executeSu("id -u", CHECK_TIMEOUT_MS) }
        } catch (e: IOException) {
            FileLogger.w(TAG, "Root 探测失败: ${e.message}")
            _state.value = RootState.UNAVAILABLE
            return@withLock RootState.UNAVAILABLE
        }
        val next = if (result.exitCode == 0 && result.output.trim() == "0") {
            RootState.READY
        } else {
            RootState.DENIED
        }
        _state.value = next
        next
    }

    /** 以 root 身份执行命令；未就绪时抛异常，由调用方转成工具错误。 */
    suspend fun runCommand(command: String, timeoutMs: Long): RootCommandResult {
        val timeout = timeoutMs.coerceIn(1_000L, MAX_TIMEOUT_MS)
        return try {
            withContext(Dispatchers.IO) { executeSu(command, timeout) }
        } catch (e: IOException) {
            _state.value = RootState.UNAVAILABLE
            throw e
        }
    }

    private fun executeSu(command: String, timeoutMs: Long): RootCommandResult {
        val process = ProcessBuilder(suCommand(), "-c", command)
            .redirectErrorStream(true)
            .start()
        val output = ByteArrayOutputStream()
        val reader = Thread {
            runCatching {
                process.inputStream.use { input -> copyBounded(input, output) }
            }
        }.apply {
            isDaemon = true
            start()
        }
        return try {
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) process.destroyForcibly()
            reader.join(READER_JOIN_TIMEOUT_MS)
            RootCommandResult(
                output = output.toByteArray().toString(Charsets.UTF_8),
                exitCode = if (finished) process.exitValue() else EXIT_TIMEOUT
            )
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun copyBounded(input: InputStream, output: ByteArrayOutputStream) {
        val buffer = ByteArray(8 * 1024)
        var written = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            val remaining = MAX_OUTPUT_BYTES - written
            if (remaining > 0) {
                val count = minOf(read, remaining)
                output.write(buffer, 0, count)
                written += count
            }
        }
    }
}
