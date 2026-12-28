package com.hulicode.feature.agent.domain.notification

import com.hulicode.feature.agent.domain.model.AgentAttachment
import com.hulicode.feature.agent.domain.model.AgentImage
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 运行中插入的消息：用户在 AI 执行期间补充的输入，须作为普通用户消息进入当前轮，
 * 而不是像系统通知那样包一层前缀、或另起一轮重开。
 *
 * 与 [PendingNotification] 的区别：插话是用户输入，落库为普通用户气泡、在下一次请求模型前
 * 注入上下文；系统通知是异步事件，走搭车注入与兜底补发。
 *
 * @property message 用户原文（模型请求与落库均用此内容，不拼元信息）。
 * @property modelMessage 送入模型上下文的文本（默认同 [message]）。
 * @property dbId 落库时分配的消息 id，注入上下文时沿用，保证记录与请求一致。
 * @property seq [InterjectionQueue] 分配的单调序号，供 peek 后精确 ack。
 */
data class AgentInterjection(
    val message: String,
    val modelMessage: String = message,
    val inputImages: List<AgentImage> = emptyList(),
    val inputAttachments: List<AgentAttachment> = emptyList(),
    val dbId: String = "",
    val seq: Long = 0,
    /** 入队时刻：仅作记录；停止前/后的判定以 seq 水位为准，避免同毫秒入队误判。 */
    val enqueuedAtMs: Long = System.currentTimeMillis()
)

/**
 * 会话级插话队列：运行中插入的消息按到达顺序暂存，由 [StatefulAgentWorkflow][com.hulicode.feature.agent.domain.workflow.StatefulAgentWorkflow]
 * 在下一次请求模型前逐条注入上下文，注入后才 ack。
 *
 * 并发与 [AgentNotificationCenter] 一致：入队来自 UI 协程，peek/ack 来自工作流的 IO 协程，全部加锁。
 *
 * 丢弃水位：用户停止/回滚/删会话时把水位推进到当前最大 seq，水位及之前的插话
 * 一律视为已丢弃——不只从队列里删掉，之后被 claim 的旧插话 restore 回来、
 * 或入队线程迟到才把旧 seq 放进队列，也会被 peek/claim/pendingCount 过滤。
 * 这样停止前残留不会被后续命令收尾、失败收尾或下一轮的 peek 复活；
 * 水位之后新入队的插话（停止后新发）seq 更大，照常消费。
 */
@Singleton
class InterjectionQueue @Inject constructor() {

    private val lock = Any()
    private val queue = mutableMapOf<String, MutableList<AgentInterjection>>()
    private val seqGenerator = AtomicLong(0)

    /** 各会话的丢弃水位（seq <= 水位即丢弃）；clear 后保留，防 restore 复活。 */
    private val discardThroughSeq = mutableMapOf<String, Long>()

    /** clearAll 的全局丢弃水位，与会话水位取较大者。 */
    private var discardThroughSeqAll = 0L

    /** 入队一条插话，返回其序号。序号在锁内生成：与停止丢弃水位同锁串行，
     * 停止前开始入队但锁外生成序号的插话不会拿到水位之后的新序号复活已停运行。 */
    fun enqueue(sessionId: String, item: AgentInterjection): Long = synchronized(lock) {
        val seq = seqGenerator.incrementAndGet()
        val list = queue.getOrPut(sessionId) { mutableListOf() }
        list.add(item.copy(seq = seq))
        // 上限防无界增长（桥接/插件可高频注入插话撑爆内存）：每会话
        // 最多保留最近 MAX_PER_SESSION 条、总字符封顶，超限丢最旧。
        while (list.size > MAX_PER_SESSION) list.removeAt(0)
        while (list.size > 1 &&
            list.sumOf { it.message.length + it.modelMessage.length } > MAX_TOTAL_CHARS
        ) list.removeAt(0)
        seq
    }

    private companion object {
        const val MAX_PER_SESSION = 64
        const val MAX_TOTAL_CHARS = 2_000_000
    }

    private fun watermarkLocked(sessionId: String): Long =
        maxOf(discardThroughSeqAll, discardThroughSeq[sessionId] ?: 0L)

    /** 剔除已丢弃的残留，返回仍有效的队列（调用方须持有 [lock]）。 */
    private fun liveLocked(sessionId: String): MutableList<AgentInterjection>? {
        val list = queue[sessionId] ?: return null
        val watermark = watermarkLocked(sessionId)
        if (watermark > 0L) list.removeAll { it.seq <= watermark }
        if (list.isEmpty()) {
            queue.remove(sessionId)
            return null
        }
        return list
    }

    /** 读取该会话按序暂存的插话（不移除，已丢弃的残留不返回）。 */
    fun peek(sessionId: String): List<AgentInterjection> = synchronized(lock) {
        liveLocked(sessionId)?.toList() ?: emptyList()
    }

    /** 确认已注入上下文：按序号移除，peek 之后新入队的插话不受影响。 */
    fun ack(sessionId: String, seqs: Collection<Long>) {
        if (seqs.isEmpty()) return
        synchronized(lock) {
            val list = queue[sessionId] ?: return
            list.removeAll { it.seq in seqs }
            if (list.isEmpty()) queue.remove(sessionId)
        }
    }

    fun pendingCount(sessionId: String): Int = synchronized(lock) {
        liveLocked(sessionId)?.size ?: 0
    }

    /**
     * 原子认领待补发插话（运行已结束、无下一次模型请求可注入时由运行器补发一轮）。
     * 认领即移除，避免补发轮次的首次模型请求又 peek 到同一批重复注入；
     * 启动失败时用 [restore] 原序放回。onlyAfterMs 非空时只认领该时刻之后入队的；
     * 丢弃水位之前的残留无论如何都不认领。
     */
    fun claim(sessionId: String, onlyAfterMs: Long? = null): List<AgentInterjection> = synchronized(lock) {
        val list = liveLocked(sessionId) ?: return emptyList()
        val claimed = list.filter { onlyAfterMs == null || it.enqueuedAtMs > onlyAfterMs }
        if (claimed.isEmpty()) return emptyList()
        list.removeAll(claimed.toSet())
        if (list.isEmpty()) queue.remove(sessionId)
        claimed
    }

    /** 补发启动失败时把认领的插话按原序放回队首；已越过丢弃水位的（停止/回滚后）不放回。 */
    fun restore(sessionId: String, items: List<AgentInterjection>) {
        if (items.isEmpty()) return
        synchronized(lock) {
            val watermark = watermarkLocked(sessionId)
            val live = items.filter { it.seq > watermark }
            if (live.isEmpty()) return
            val list = queue.getOrPut(sessionId) { mutableListOf() }
            list.addAll(0, live)
            while (list.size > MAX_PER_SESSION) list.removeAt(list.lastIndex)
        }
    }

    /**
     * 丢弃该会话截至当前入队（或已 claim 未启动）的全部插话：用户点停止时调用，
     * 停止前插入的不复活已停运行；此后新入队的照常消费。
     */
    fun discardUpToNow(sessionId: String) {
        synchronized(lock) {
            val watermark = maxOf(watermarkLocked(sessionId), seqGenerator.get())
            discardThroughSeq[sessionId] = watermark
            liveLocked(sessionId)
        }
    }

    /** 清空该会话插话并推进丢弃水位（回滚/删会话）：已 claim 的旧插话 restore 也回不来。 */
    fun clear(sessionId: String) = discardUpToNow(sessionId)

    /** 清空全部插话并推进全局丢弃水位（停止全部运行）。 */
    fun clearAll() {
        synchronized(lock) {
            discardThroughSeqAll = maxOf(discardThroughSeqAll, seqGenerator.get())
            queue.clear()
        }
    }
}
