package com.hulicode.feature.agent.domain.session

import java.util.concurrent.ConcurrentHashMap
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

    fun markDeleted(ids: Collection<String>, nowMs: Long = System.currentTimeMillis()) {
        ids.forEach { deletedAt[it] = nowMs }
        if (deletedAt.size > MAX_ENTRIES) {
            val cutoff = nowMs - TTL_MS
            deletedAt.entries.removeIf { it.value < cutoff }
        }
    }

    fun isDeleted(id: String?): Boolean = id != null && deletedAt.containsKey(id)

    /** 删除未真正完成（会话行仍在）时撤销墓碑，避免误伤活会话。 */
    fun clear(ids: Collection<String>) {
        ids.forEach { deletedAt.remove(it) }
    }

    companion object {
        const val MAX_ENTRIES = 4096
        const val TTL_MS = 60L * 60_000L
    }
}
