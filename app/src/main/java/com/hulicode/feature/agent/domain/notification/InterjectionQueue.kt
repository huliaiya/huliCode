package com.hulicode.feature.agent.domain.notification

import com.hulicode.feature.agent.domain.model.AgentAttachment
import com.hulicode.feature.agent.domain.model.AgentImage
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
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
 * 一次插话入队的结果。[accepted] 为 false 时插话没有进队列（队列已满/
 * 体量超限），调用方必须明确告知用户，不能静默丢弃——此前超限丢最旧，
 * 用户插的话无声消失、模型永远看不到。
 */
data class InterjectionEnqueueResult(
    val seq: Long,
    val accepted: Boolean,
    /** 拒绝原因：queue_full / too_large；accepted 时为 null。 */
    val rejectReason: String? = null
)

/**
 * 会话级插话队列：运行中插入的消息按到达顺序暂存，由 [StatefulAgentWorkflow][com.hulicode.feature.agent.domain.workflow.StatefulAgentWorkflow]
 * 注入上下文，注入后才 ack。插话入队即经 [version] 发信号：模型生成阶段
 * 工作流据此立即打断当前生成带插话重发（直接插入）；工具阶段（权限确认 +
 * 工具批执行）不打断，插话留在队列，本批跑完后在下一次请求模型前注入。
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

    /**
     * 各会话的丢弃水位（seq <= 水位即丢弃）；clear 后保留，防 restore 复活。
     * 有界保留最近 [MAX_DISCARD_WATERMARKS] 个会话（插入序淘汰最旧）：此前只增不删，
     * 长期多会话缓慢涨内存。被淘汰会话的旧插话 restore 时另有
     * [MAX_RESTORE_AGE_MS] 过期过滤兜底，不会复活陈年残留。
     */
    private val discardThroughSeq = LinkedHashMap<String, Long>()

    /** clearAll 的全局丢弃水位，与会话水位取较大者。 */
    private var discardThroughSeqAll = 0L

    /** 入队信号：每次有插话真正进队列递增，工作流在模型请求阶段挂起等它来打断当前生成。 */
    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version

    /** 已按过期舍弃过的 restore seq（有界）：同批重复 restore 不重复计数/告知。 */
    private val expiredRestoreSeqs = LinkedHashSet<Long>()

    /**
     * 入队一条插话并回报是否接受。序号在锁内生成：与停止丢弃水位同锁串行，
     * 停止前开始入队但锁外生成序号的插话不会拿到水位之后的新序号复活已停运行。
     *
     * 上限防无界增长（桥接/插件可高频注入插话撑爆内存）：每会话最多
     * [MAX_PER_SESSION] 条、总字符（含图片 base64）[MAX_TOTAL_CHARS]、
     * 待处理图片 [MAX_IMAGES_PER_SESSION] 张。超限时拒绝新入队并回报
     * 原因（保留先到的插话），不再静默丢最旧；单条自身超限同样拒绝。
     * 图片 base64 计入字符预算：此前只算文本，几十张大图可绕过上限撑爆内存。
     */
    fun enqueueWithResult(sessionId: String, item: AgentInterjection): InterjectionEnqueueResult =
        synchronized(lock) {
            val seq = seqGenerator.incrementAndGet()
            val list = liveLocked(sessionId) ?: mutableListOf<AgentInterjection>().also {
                queue[sessionId] = it
            }
            val itemChars = itemSizeChars(item)
            if (itemChars > MAX_TOTAL_CHARS ||
                item.inputImages.size > MAX_IMAGES_PER_SESSION
            ) {
                if (list.isEmpty()) queue.remove(sessionId)
                return InterjectionEnqueueResult(seq, accepted = false, rejectReason = "too_large")
            }
            if (list.size >= MAX_PER_SESSION ||
                list.sumOf { itemSizeChars(it) } + itemChars > MAX_TOTAL_CHARS ||
                list.sumOf { it.inputImages.size } + item.inputImages.size >
                MAX_IMAGES_PER_SESSION
            ) {
                return InterjectionEnqueueResult(seq, accepted = false, rejectReason = "queue_full")
            }
            list.add(item.copy(seq = seq))
            _version.value += 1
            InterjectionEnqueueResult(seq, accepted = true)
        }

    /**
     * 入队一条插话，返回其序号。注意：本方法吞掉拒绝结果（队列满/体量超限时
     * 插话没有进队列却仍返回序号），仅供测试与不关心丢弃的内部注入使用；
     * 用户插话必须走 [enqueueWithResult] 并把拒绝明确告知用户。
     */
    fun enqueue(sessionId: String, item: AgentInterjection): Long =
        enqueueWithResult(sessionId, item).seq

    /** 单条插话的内存体量（字符口径）：文本 + 图片 base64 + 附件元数据。 */
    private fun itemSizeChars(item: AgentInterjection): Long {
        var total = item.message.length.toLong() + item.modelMessage.length
        item.inputImages.forEach { image ->
            total += image.base64Data.length + image.mimeType.length + image.path.length
        }
        item.inputAttachments.forEach { attachment ->
            // 附件本体在磁盘上，只算元数据；图片附件的 base64 已在 inputImages 计入。
            total += attachment.fileName.length + attachment.containerPath.length +
                attachment.localPath.length + attachment.mimeType.length
        }
        return total
    }

    private companion object {
        const val MAX_PER_SESSION = 64
        const val MAX_TOTAL_CHARS = 2_000_000L
        const val MAX_IMAGES_PER_SESSION = 32

        /** restore 可接受的最大插话年龄：超此视为过期残留不复活。 */
        const val MAX_RESTORE_AGE_MS = 15 * 60 * 1000L
        const val MAX_EXPIRED_RESTORE_SEQS = 1024

        /** 丢弃水位表保留的会话数上限，超出淘汰最旧。 */
        const val MAX_DISCARD_WATERMARKS = 1024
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
     * 挂起等该会话出现待读插话（已有则立即返回）。以 [version] 为信号源：
     * 先查 pendingCount 再等版本变化，入队与检查之间的竞态由 StateFlow
     * 当前值兜底，不会漏信号干等到下一步自然结束。
     */
    suspend fun awaitPending(sessionId: String) {
        version.first { pendingCount(sessionId) > 0 }
    }

    /** 当前最大已分配序号：CallLlm 在 peek/ack 前取作 watcher 基线。 */
    fun currentSeq(): Long = seqGenerator.get()

    /**
     * 只等基线之后新入队的插话。已 peek/ack 的、以及 claim 失败被 restore
     * 放回的旧插话 seq 都不大于基线，不会误打断刚启动的请求（此前
     * restore 递增 version 会唤醒正在运行的 watcher 取消无关请求）；
     * 它们在下一次 CallLlm 的 peek 时照常注入。
     */
    suspend fun awaitPendingAfter(sessionId: String, afterSeq: Long) {
        version.first { peek(sessionId).any { it.seq > afterSeq } }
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

    /**
     * 补发启动失败时把认领的插话按原序放回队首；已越过丢弃水位的（停止/回滚后）不放回。
     * 已过期的（入队超过 [MAX_RESTORE_AGE_MS]，如补发启动长时间被拒后
     * 才放回）同样不放回：过期残留会在无关的后续轮次被当作新插话注入，
     * 上下文早已对不上。已在队列中或本批重复的 seq 去重，重复 restore
     * 不产生副本。放回时同样受条数/字符/图片上限约束（期间可能已有新
     * 插话入队）：放不下的从队尾（最新）开始舍弃并返回舍弃条数，
     * 调用方应告知用户，不静默丢。
     * 返回实际舍弃的条数（过期计入；水位过滤与去重不算，前者是用户
     * 停止的主动丢弃，后者原条目仍在队列）。
     */
    fun restore(
        sessionId: String,
        items: List<AgentInterjection>,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        if (items.isEmpty()) return 0
        synchronized(lock) {
            val watermark = watermarkLocked(sessionId)
            val queuedSeqs = queue[sessionId]?.map { it.seq }?.toHashSet() ?: hashSetOf()
            var expired = 0
            val seen = HashSet<Long>()
            val live = items.filter { item ->
                when {
                    item.seq <= watermark || item.seq <= 0L -> false
                    item.seq in queuedSeqs || item.seq in expiredRestoreSeqs ||
                        !seen.add(item.seq) -> false
                    nowMs - item.enqueuedAtMs > MAX_RESTORE_AGE_MS -> {
                        expired++
                        expiredRestoreSeqs.add(item.seq)
                        while (expiredRestoreSeqs.size > MAX_EXPIRED_RESTORE_SEQS) {
                            expiredRestoreSeqs.remove(expiredRestoreSeqs.first())
                        }
                        false
                    }
                    else -> true
                }
            }
            if (live.isEmpty()) return expired
            val list = queue.getOrPut(sessionId) { mutableListOf() }
            // 只舍弃本批放回的尾部，绝不淘汰期间新入队、已回报
            // accepted 的插话（此前从队尾裁会误伤最新插话）。
            val kept = live.toMutableList()
            var dropped = expired
            while (kept.isNotEmpty() && (list.size + kept.size > MAX_PER_SESSION ||
                list.sumOf { itemSizeChars(it) } + kept.sumOf { itemSizeChars(it) } > MAX_TOTAL_CHARS ||
                list.sumOf { it.inputImages.size } + kept.sumOf { it.inputImages.size } >
                MAX_IMAGES_PER_SESSION)
            ) {
                kept.removeAt(kept.lastIndex)
                dropped++
            }
            list.addAll(0, kept)
            if (list.isEmpty()) queue.remove(sessionId) else _version.value += 1
            return dropped
        }
    }

    /**
     * 丢弃该会话截至当前入队（或已 claim 未启动）的全部插话：用户点停止时调用，
     * 停止前插入的不复活已停运行；此后新入队的照常消费。
     */
    fun discardUpToNow(sessionId: String) {
        synchronized(lock) {
            val watermark = maxOf(watermarkLocked(sessionId), seqGenerator.get())
            // remove+put 刷新插入序，淘汰时先走最久未丢弃的会话。
            discardThroughSeq.remove(sessionId)
            discardThroughSeq[sessionId] = watermark
            while (discardThroughSeq.size > MAX_DISCARD_WATERMARKS) {
                discardThroughSeq.remove(discardThroughSeq.keys.first())
            }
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
            // 全局水位已覆盖全部会话水位，逐会话表可清空防只增不删。
            discardThroughSeq.clear()
        }
    }
}
