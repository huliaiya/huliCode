package com.hulicode.core.util

import java.util.Collections
import java.util.ServiceLoader
import java.util.WeakHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler

/**
 * 全应用协程异常安全网。
 *
 * SupervisorJob 只阻止子协程互相取消，不吞异常：作用域里任一 launch 未捕获的
 * Exception 会逃逸到全局崩溃处理器，把「某个功能报错」升级成整应用闪退。
 * 本处理器把普通 Exception 只记日志、不杀进程；Error（OOM/StackOverflow 等）
 * 原样上抛走崩溃页，不掩盖真正的致命问题；CancellationException 本就不经此路。
 * Error/取消口径统一见 [rethrowIfFatalOrCancellation]，不要再各写内联
 * CoroutineExceptionHandler——内联 lambda 默认把 Error 一并吞掉。
 *
 * 用法：CoroutineScope(SupervisorJob() + dispatcher + AppCoroutineExceptionHandler())
 * 可传 [label] 标明子系统（如「桥接后台任务」），日志里带上便于定位是哪条作用域漏的。
 *
 * 另经 META-INF/services 注册为全局兜底，覆盖 viewModelScope/lifecycleScope/
 * rememberCoroutineScope 等改不了构造的作用域（需 public 无参构造供 ServiceLoader，
 * 故构造加 @JvmOverloads 保留真实无参构造；proguard-rules 已 keep 类名与无参构造，
 * packaging 已显式 merges 该 services 文件防被依赖同名文件覆盖）。
 *
 * 注意 Android 上 ServiceLoader 全局处理器本身并不能阻止闪退：
 * kotlinx-coroutines-android 的 handleCoroutineException 在依次调用全部
 * ServiceLoader 处理器后，仍会把异常转发给 Thread 默认未捕获处理器。
 * 故本处理器处理过的普通 Exception 会在 [GlobalCoroutineHandlerGuard] 里
 * 登记，崩溃处理器据此对后台线程的转发只记日志不杀进程（主线程 Looper
 * 已死，必须走崩溃页）；注册缺失时自检置兜底模式，见该对象说明。
 *
 * 它只是安全网：各功能仍应就地处理错误并给用户提示，否则状态可能不一致。
 */
class AppCoroutineExceptionHandler @JvmOverloads constructor(
    private val label: String = "后台协程"
) :
    AbstractCoroutineContextElement(CoroutineExceptionHandler),
    CoroutineExceptionHandler {

    override fun handleException(context: CoroutineContext, exception: Throwable) {
        if (exception is CancellationException) return
        if (exception.isFatalError()) throw exception
        // 先登记再记日志：Android 全局路径随后会把同一异常转发给未捕获
        // 处理器，登记是崩溃处理器识别「已隔离、勿杀进程」的依据。
        GlobalCoroutineHandlerGuard.markHandled(exception)
        try {
            FileLogger.e(TAG, "$label 未捕获异常（已隔离，不闪退）", exception)
        } catch (logFailure: Exception) {
            // 日志本身失败只吞 Exception；Error（如记录时 OOM）不掩盖，继续上抛。
        }
    }

    private companion object {
        const val TAG = "AppCoroutine"
    }
}

/**
 * 全局协程处理器（ServiceLoader 注册）的启动自检与缺失兜底。
 *
 * 自检：Application 最早入口调用 [installAndVerify]，实际用 ServiceLoader
 * 装载一次并确认 [AppCoroutineExceptionHandler] 在列。打包合并丢文件、
 * R8 改名、无参构造被混淆等都会在这里暴露并落日志，而不是等真崩时才发现
 * 全局兜底不存在。自检自身绝不拖垮启动：普通 Exception 与
 * ServiceConfigurationError（注册损坏正是要兜底的情形，属 Error 但此处
 * 刻意捕获，见 FatalErrorPolicy 的例外说明）只记日志并置兜底模式；
 * VirtualMachineError/ThreadDeath 仍上抛。
 *
 * 缺失兜底：[fallbackMode] 为 true 时，崩溃处理器对后台线程未捕获的
 * 普通 Exception 做堆栈识别——堆栈含 kotlinx.coroutines 帧的视为协程
 * 逃逸异常，只记日志不杀进程（后台线程池会补新线程）；主线程与 Error
 * 仍走崩溃页。注册正常时则靠 [markHandled] 的精确登记识别，不靠堆栈猜。
 */
object GlobalCoroutineHandlerGuard {

    private const val TAG = "AppCoroutine"

    /** 已被 [AppCoroutineExceptionHandler] 隔离处理、等待识别转发的异常（弱引用防泄漏）。 */
    private val handled: MutableSet<Throwable> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<Throwable, Boolean>()))

    /** ServiceLoader 注册缺失/损坏时为 true，崩溃处理器改走堆栈识别兜底。 */
    @Volatile
    var fallbackMode: Boolean = false
        private set

    @Volatile
    private var verified = false

    /**
     * 启动自检（幂等）：确认 ServiceLoader 能装载到全局处理器，
     * 缺失则置 [fallbackMode] 并落 ERROR 日志。须在崩溃处理器安装后调用。
     */
    fun installAndVerify() {
        if (verified) return
        verified = true
        val found = try {
            ServiceLoader.load(
                CoroutineExceptionHandler::class.java,
                CoroutineExceptionHandler::class.java.classLoader
            ).any { it is AppCoroutineExceptionHandler }
        } catch (t: Throwable) {
            // ServiceConfigurationError 是 Error 子类，但注册损坏正是自检
            // 要兜底的情形，刻意在此捕获；真正的致命 Error 仍上抛。
            if (t is VirtualMachineError || t is ThreadDeath) throw t
            try {
                FileLogger.e(TAG, "全局协程处理器 ServiceLoader 装载失败，启用缺失兜底", t)
            } catch (logFailure: Exception) {
                // 日志次级失败不拖垮启动。
            }
            false
        }
        if (found) {
            try {
                FileLogger.i(TAG, "全局协程处理器 ServiceLoader 自检通过")
            } catch (logFailure: Exception) {
                // 日志次级失败不拖垮启动。
            }
        } else {
            fallbackMode = true
            try {
                FileLogger.e(
                    TAG,
                    "全局协程处理器未在 ServiceLoader 注册中（META-INF/services 缺失或被覆盖），" +
                        "启用缺失兜底：后台协程异常只记日志不杀进程"
                )
            } catch (logFailure: Exception) {
                // 日志次级失败不拖垮启动。
            }
        }
    }

    /** 登记一个已被隔离处理的普通 Exception，供崩溃处理器识别 Android 的转发。 */
    fun markHandled(exception: Throwable) {
        handled.add(exception)
    }

    /**
     * 崩溃处理器入口判断：该未捕获异常是否应只记日志、不杀进程。
     *
     * 仅当同时满足才隔离：非主线程（主线程 Looper 已死，吞掉会留僵尸进程，
     * 必须走崩溃页）、非 Error、且（已被处理器登记过，或兜底模式下堆栈
     * 含协程帧）。登记命中即消费移除，同一异常对象被别处再抛不会二次误吞。
     * [isMainThread] 由调用方判定（崩溃处理器处比对 Looper 主线程）。
     */
    fun consumeIfIsolated(throwable: Throwable, isMainThread: Boolean): Boolean {
        if (isMainThread || throwable.isFatalError()) return false
        if (handled.remove(throwable)) return true
        if (!fallbackMode) return false
        if (throwable is CancellationException) return true
        return throwable.stackTrace.any { it.className.startsWith("kotlinx.coroutines.") }
    }
}
