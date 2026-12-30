package com.hulicode.core.util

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
 *
 * 用法：CoroutineScope(SupervisorJob() + dispatcher + AppCoroutineExceptionHandler())
 * 另经 META-INF/services 注册为全局兜底，覆盖 viewModelScope/lifecycleScope/
 * rememberCoroutineScope 等改不了构造的作用域（需 public 无参构造供 ServiceLoader）。
 * 注意它只是安全网：各功能仍应就地处理错误并给用户提示，否则状态可能不一致。
 */
class AppCoroutineExceptionHandler :
    AbstractCoroutineContextElement(CoroutineExceptionHandler),
    CoroutineExceptionHandler {

    override fun handleException(context: CoroutineContext, exception: Throwable) {
        if (exception is CancellationException) return
        if (exception is Error) throw exception
        runCatching {
            FileLogger.e(TAG, "后台协程未捕获异常（已隔离，不闪退）", exception)
        }
    }

    private companion object {
        const val TAG = "AppCoroutine"
    }
}
