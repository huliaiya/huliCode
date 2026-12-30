package com.hulicode.feature.agent.presentation.run

import com.hulicode.feature.agent.presentation.QueuedRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 会话请求队列：按会话保存待执行的请求，提供入队、取出队首、删除、排序、改写与清空。
 *
 * 纯状态机，不决定何时出队——准入与消费时机由 [AgentRunManager] 掌握，这里只保证队列本身的原子更新。
 */
internal class RequestQueue {
    private val _requests = MutableStateFlow<Map<String, List<QueuedRequest>>>(emptyMap())

    val requests: StateFlow<Map<String, List<QueuedRequest>>> = _requests.asStateFlow()

    fun head(sessionId: String): QueuedRequest? = _requests.value[sessionId]?.firstOrNull()

    fun find(sessionId: String, id: String): QueuedRequest? =
        _requests.value[sessionId]?.firstOrNull { it.id == id }

    /**
     * 入队；超上限拒绝并返回 false（调用方须告知用户，不静默丢）。
     * 此前无界：插件/桥接高频注入可把队列（含图片 base64）撑爆内存。
     */
    fun add(sessionId: String, request: QueuedRequest): Boolean {
        // CAS 循环原子判定：不能在 StateFlow.update 的 lambda 里写外部
        // accepted 变量——CAS 竞争时 lambda 会以新值重试，先前一轮写入的
        // true 不会回滚，超限被拒也误报 accepted，请求静默丢失。
        // 这里只有 compareAndSet 真正成功才返回 true，被拒当场返回 false。
        while (true) {
            val all = _requests.value
            val queue = all[sessionId] ?: emptyList()
            val chars = queue.sumOf { requestChars(it) } + requestChars(request)
            if (queue.size >= MAX_PER_SESSION || chars > MAX_TOTAL_CHARS) return false
            if (_requests.compareAndSet(all, all + (sessionId to (queue + request)))) return true
        }
    }

    private fun requestChars(request: QueuedRequest): Long =
        request.request.length.toLong() + request.modelRequest.length +
            request.inputImages.sumOf { it.base64Data.length.toLong() }

    private companion object {
        const val MAX_PER_SESSION = 32
        const val MAX_TOTAL_CHARS = 4_000_000L
    }

    fun remove(sessionId: String, id: String) {
        _requests.update { all ->
            val queue = all[sessionId] ?: return@update all
            val remaining = queue.filterNot { it.id == id }
            if (remaining.isEmpty()) all - sessionId
            else all + (sessionId to remaining)
        }
    }

    fun move(sessionId: String, fromIndex: Int, toIndex: Int) {
        _requests.update { all ->
            val queue = all[sessionId] ?: return@update all
            if (fromIndex !in queue.indices || toIndex !in queue.indices || fromIndex == toIndex) return@update all
            all + (sessionId to queue.toMutableList().apply { add(toIndex, removeAt(fromIndex)) })
        }
    }

    fun updateText(sessionId: String, id: String, newText: String) {
        val text = newText.trim()
        if (text.isEmpty()) return
        _requests.update { all ->
            val queue = all[sessionId] ?: return@update all
            all + (
                sessionId to queue.map { req ->
                    if (req.id != id) req
                    else req.copy(request = text, modelRequest = syncModelRequest(req, text))
                }
                )
        }
    }

    fun clear(sessionId: String) {
        _requests.update { it - sessionId }
    }

    fun clearAll() {
        _requests.value = emptyMap()
    }

    private fun syncModelRequest(req: QueuedRequest, newText: String): String {
        if (req.modelRequest == req.request) return newText
        val prefix = req.request.trimEnd()
        return if (req.modelRequest.startsWith(prefix)) {
            newText.trimEnd() + req.modelRequest.removePrefix(prefix)
        } else {
            newText
        }
    }
}
