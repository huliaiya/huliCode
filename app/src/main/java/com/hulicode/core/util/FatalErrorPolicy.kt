package com.hulicode.core.util

import kotlinx.coroutines.CancellationException

/**
 * 全应用统一的致命错误 / 取消策略助手。
 *
 * 口径（与 [AppCoroutineExceptionHandler] 一致，不要再各写一套）：
 * - 普通 [Exception]：可隔离——记日志、降级、返回兜底值，不杀进程；
 * - [Error]（OOM、StackOverflow、LinkageError、AssertionError 等）：致命，
 *   一律原样上抛走崩溃页，绝不吞掉掩盖真正的致命问题；
 * - [CancellationException]：协程取消信号，不是错误，一律原样上抛，
 *   吞掉它会让已取消的协程继续跑、状态不一致甚至死循环重试。
 *
 * 例外（刻意不套用本策略、代码处须注明理由）：日志落盘与崩溃处理器自身的
 * 次级失败（记录崩溃时再抛 Error 会掩盖原始崩溃）、ServiceLoader 自检时
 * 的 ServiceConfigurationError（注册缺失正是自检要兜底的情形）、可降级
 * 场景的 OutOfMemoryError（图片解码/代码高亮等退纯文本或占位图）——
 * 后者必须显式 `catch (e: OutOfMemoryError)`，不得借裸 runCatching
 * 把取消与其它 Error 一并吞掉。
 */

/** 是否为致命 [Error]：上抛走崩溃页，不隔离。 */
fun Throwable.isFatalError(): Boolean = this is Error

/** 致命 [Error] 或协程取消时原样上抛；普通 Exception 返回后由调用方隔离处理。 */
fun Throwable.rethrowIfFatalOrCancellation() {
    if (this is CancellationException || this is Error) throw this
}

/**
 * [runCatching] 的合规替代：普通 Exception 包装为 [Result.failure]，
 * 但 [CancellationException] 与 [Error] 原样上抛。
 *
 * 裸 `runCatching {}` 会把取消信号与 OOM 一并吞成 failure——在协程里
 * 包住挂起点（await/collect/first/withContext 等）时取消被吞、协程
 * 误以为操作失败继续执行，是反复出现的闪退/状态错乱来源。协程内
 * 一律用本函数；纯同步代码也优先用它，统一 Error 口径。
 *
 * inline 保证挂起调用可直接写在 block 内（与 runCatching 相同）。
 */
inline fun <T> runCatchingNonFatal(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (t: Throwable) {
        t.rethrowIfFatalOrCancellation()
        Result.failure(t)
    }

/**
 * 非协程系统回调（BroadcastReceiver / Service / WebViewClient /
 * DocumentsProvider 等）的隔离执行：普通 Exception 记日志并返回
 * [fallback]，不让单个回调把整个进程带崩；[Error] 与取消仍上抛。
 *
 * [fallback] 必须选 fail-closed 的值（如 WebView 拦截返回 403、
 * 导航拦截返回 true），隔离不能变成放行。
 */
inline fun <T> runIsolatedCallback(label: String, fallback: T, block: () -> T): T =
    try {
        block()
    } catch (t: Throwable) {
        t.rethrowIfFatalOrCancellation()
        try {
            FileLogger.e("CallbackIsolation", "$label 回调异常（已隔离，不闪退）", t)
        } catch (logFailure: Exception) {
            // 日志次级失败不掩盖隔离结果；Error 已由上面口径决定是否上抛，
            // 此处只吞 Exception 避免回调隔离本身再崩。
        }
        fallback
    }
