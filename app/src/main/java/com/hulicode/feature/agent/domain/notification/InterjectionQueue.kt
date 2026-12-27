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
    /** 入队时刻：区分「停止前插入」（停止后不复活）与「停止后新发」（应正常启动）。 */
    val enqueuedAtMs: Long = System.currentTimeMillis()
)

/**
 * 会话级插话队列：运行中插入的消息按到达顺序暂存，由 [StatefulAgentWorkflow][com.hulicode.feature.agent.domain.workflow.StatefulAgentWorkflow]
 * 在下一次请求模型前逐条注入上下文，注入后才 ack。
 *
 * 并发与 [AgentNotificationCenter] 一致：入队来自 UI 协程，peek/ack 来自工作流的 IO 协程，全部加锁。
 */
@Singleton
class InterjectionQueue @Inject constructor() {

    private val lock = Any()
    private val queue = mutableMapOf<String, MutableList<AgentInterjection>>()
    private val seqGenerator = AtomicLong(0)

    /** 入队一条插话，返回其序号。 */
    fun enqueue(sessionId: String, item: AgentInterjection): Long {
        val seq = seqGenerator.incrementAndGet()
        synchronized(lock) {
            queue.getOrPut(sessionId) { mutableListOf() }.add(item.copy(seq = seq))
        }
        return seq
    }

    /** 读取该会话按序暂存的插话（不移除）。 */
    fun peek(sessionId: String): List<AgentInterjection> = synchronized(lock) {
        queue[sessionId]?.toList() ?: emptyList()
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
        queue[sessionId]?.size ?: 0
    }

    /**
     * 原子认领待补发插话（运行已结束、无下一次模型请求可注入时由运行器补发一轮）。
     * 认领即移除，避免补发轮次的首次模型请求又 peek 到同一批重复注入；
     * 启动失败时用 [restore] 原序放回。onlyAfterMs 非空时只认领该时刻之后入队的
     * （用户点停止后新发的消息），停止前插入的留在队列里不复活已停的运行。
     */
    fun claim(sessionId: String, onlyAfterMs: Long? = null): List<AgentInterjection> = synchronized(lock) {
        val list = queue[sessionId] ?: return emptyList()
        val claimed = list.filter { onlyAfterMs == null || it.enqueuedAtMs > onlyAfterMs }
        if (claimed.isEmpty()) return emptyList()
        list.removeAll(claimed.toSet())
        if (list.isEmpty()) queue.remove(sessionId)
        claimed
    }

    /** 补发启动失败时把认领的插话按原序放回队首。 */
    fun restore(sessionId: String, items: List<AgentInterjection>) {
        if (items.isEmpty()) return
        synchronized(lock) {
            val list = queue.getOrPut(sessionId) { mutableListOf() }
            list.addAll(0, items)
        }
    }

    fun clear(sessionId: String) {
        synchronized(lock) { queue.remove(sessionId) }
    }

    fun clearAll() {
        synchronized(lock) { queue.clear() }
    }
}
