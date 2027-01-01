package com.hulicode.feature.plugin.presentation

import com.hulicode.core.util.FileLogger
import com.hulicode.feature.plugin.domain.PluginHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class PluginFileSubscriptions(
    private val scope: CoroutineScope,
    private val watch: (String, Boolean) -> Flow<JsonObject>,
    private val emit: (JsonObject) -> Unit
) {
    private data class Entry(
        val id: String,
        val path: String,
        val recursive: Boolean,
        var job: Job? = null
    )

    private val lock = Any()
    private val entries = linkedMapOf<String, Entry>()
    private var active = false
    private var generation = 0L
    private var closed = false

    fun add(id: String, path: String, recursive: Boolean) {
        if (!ID_PATTERN.matches(id)) throw PluginHostException("PARAM_INVALID", "invalid subscription id")
        synchronized(lock) {
            if (closed) throw PluginHostException("PAGE_CLOSED", "page bridge is closed")
            if (id in entries) throw PluginHostException("PARAM_INVALID", "subscription already exists")
            if (entries.size >= MAX_SUBSCRIPTIONS) {
                throw PluginHostException("TOO_MANY_WATCHES", "too many file subscriptions")
            }
        }
        watch(path, recursive)
        synchronized(lock) {
            if (closed) throw PluginHostException("PAGE_CLOSED", "page bridge is closed")
            if (id in entries || entries.size >= MAX_SUBSCRIPTIONS) {
                throw PluginHostException("TOO_MANY_WATCHES", "file subscription limit reached")
            }
            val entry = Entry(id, path, recursive)
            entries[id] = entry
            if (active) start(entry, generation)
        }
    }

    fun remove(id: String) {
        synchronized(lock) {
            runCatching { entries.remove(id)?.job?.cancel() }
                .onFailure { FileLogger.w(TAG, "取消插件文件订阅失败: $id", it) }
        }
    }

    fun setActive(value: Boolean, restart: Boolean = false) {
        synchronized(lock) {
            if (closed || (active == value && !restart)) return
            active = value
            generation++
            entries.values.forEach { entry ->
                runCatching { entry.job?.cancel() }
                    .onFailure { FileLogger.w(TAG, "取消插件文件订阅失败: ${entry.id}", it) }
                entry.job = null
            }
            if (value) entries.values.forEach { entry ->
                runCatching { start(entry, generation) }
                    .onFailure { FileLogger.w(TAG, "启动插件文件订阅失败: ${entry.id}", it) }
            }
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            active = false
            generation++
            entries.values.forEach { entry ->
                runCatching { entry.job?.cancel() }
                    .onFailure { FileLogger.w(TAG, "取消插件文件订阅失败: ${entry.id}", it) }
            }
            entries.clear()
        }
    }

    private fun start(entry: Entry, version: Long) {
        entry.job = scope.launch {
            try {
                watch(entry.path, entry.recursive).collect { payload ->
                    sendIfCurrent(entry, version, payload)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                FileLogger.w(TAG, "插件文件订阅失败: ${entry.id}", e)
                sendIfCurrent(entry, version, buildJsonObject {
                    put("error", buildJsonObject {
                        put("code", (e as? PluginHostException)?.code ?: "WATCH_FAILED")
                        put("message", e.message ?: "file subscription failed")
                    })
                })
            }
        }
    }

    private fun sendIfCurrent(entry: Entry, version: Long, payload: JsonObject) {
        synchronized(lock) {
            if (!active || closed || generation != version || entries[entry.id] !== entry) return
            // emit 回调隔离：抛错不能打断 watch 收集或持锁状态。
            runCatching {
                emit(buildJsonObject {
                    payload.forEach { (key, value) -> put(key, value) }
                    put("subscriptionId", entry.id)
                    put("path", entry.path)
                })
            }.onFailure { FileLogger.w(TAG, "投递插件文件订阅事件失败: ${entry.id}", it) }
        }
    }

    private companion object {
        const val TAG = "PluginFileSubscriptions"
        const val MAX_SUBSCRIPTIONS = 16
        val ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")
    }
}
