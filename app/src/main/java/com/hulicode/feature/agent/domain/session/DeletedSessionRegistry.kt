package com.hulicode.feature.agent.domain.session

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 已删除会话墓碑注册表（进程级单例）：删除入口先落墓碑，之后所有仓储层
 * 直写（会话 upsert / 消息 / 待办 / 检查点）一律拒绝，防运行协程迟到落盘
 * 把已删除会话「复活」。此前墓碑只在 SessionUseCase.upsertSession 一处，
 * PlanModeTool/PlanApprovalManager/SessionCoordinator 等直写
 * ChatSessionRepository.upsert 的路径全部绕过。
 *
 * 误伤防护：
 * - 只清超过 [TTL_MS] 的旧墓碑；超限时若全是新鲜墓碑宁可暂时多留
 *   （每条只是一个 id+时间戳），也不清掉仍可能有迟到落盘的新墓碑。
 * - 删除失败且会话行仍在时由调用方 [clear] 撤销，避免活会话被永久封写。
 * id 为 UUID 不复用，进程内保留即可；备份还原走 DAO 直写不受影响。
 */
@Singleton
class DeletedSessionRegistry @Inject constructor() {

    private val deletedAt = ConcurrentHashMap<String, Long>()

    /**
     * 墓碑门：仓储写入（检查墓碑+落库）与落墓碑/撤销墓碑互斥。
     * 此前是 check-then-write 两步：写入方查到未删、删除方落墓碑并删行、
     * 写入方再落库，会话/消息/待办/检查点就被复活成孤儿（墓碑非原子）。
     * 现在写入方持门完成检查与落库，删除方落墓碑必须等在途写入收尾，
     * 之后删行能清掉它；落墓碑之后的新写入在门内查到墓碑直接拒绝。
     * 门只串行化仓储写与墓碑变更（SQLite 本身也串行写），不持门做
     * 停运行/删文件等长操作。门内禁止再调用另一个受门保护的写入（死锁）。
     */
    private val gate = Mutex()

    suspend fun markDeleted(ids: Collection<String>, nowMs: Long = System.currentTimeMillis()) {
        gate.withLock { markDeletedLocked(ids, nowMs) }
    }

    private fun markDeletedLocked(ids: Collection<String>, nowMs: Long) {
        ids.forEach { deletedAt[it] = nowMs }
        if (deletedAt.size > MAX_ENTRIES) {
            val cutoff = nowMs - TTL_MS
            deletedAt.entries.removeIf { it.value < cutoff }
        }
    }

    /**
     * [ids] 任一已落墓碑则拒绝执行 [block] 返回 false；否则持门执行
     * [block]（检查与落库原子相对落墓碑）返回 true。
     */
    suspend fun writeIfAlive(ids: Collection<String?>, block: suspend () -> Unit): Boolean =
        gate.withLock {
            if (ids.any { isDeleted(it) }) {
                false
            } else {
                block()
                true
            }
        }

    /**
     * 是否仍在墓碑期内。TTL 必须在这里生效：此前只在超限时清理，
     * 墓碑实际永久有效——备份还原同 id 会话后写入被永久封死。
     * 过期墓碑顺手移除。
     */
    fun isDeleted(id: String?, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (id == null) return false
        val at = deletedAt[id] ?: return false
        if (nowMs - at >= TTL_MS) {
            deletedAt.remove(id, at)
            return false
        }
        return true
    }

    /** 删除未真正完成（会话行仍在）时撤销墓碑，避免误伤活会话。与写入同门。 */
    suspend fun clear(ids: Collection<String>) {
        gate.withLock { ids.forEach { deletedAt.remove(it) } }
    }

    companion object {
        const val MAX_ENTRIES = 4096
        const val TTL_MS = 60L * 60_000L
    }
}
