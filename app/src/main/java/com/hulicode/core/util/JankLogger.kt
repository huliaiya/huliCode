package com.hulicode.core.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 卡顿日志：捕捉主线程帧间隔过长与主线程长时间无响应，落盘供日志页 / AI / 导出分析。
 *
 * 两路信号：
 * - Choreographer 帧回调：相邻帧间隔 > [FRAME_JANK_MS] 记一条（只在前台 start 后计，
 *   stop 后清基线，退后台/锁屏的长间隔不误报）；
 * - 看门狗线程：每 [WATCHDOG_POLL_MS] 向主线程投递心跳，心跳超过 [MAIN_BLOCK_MS]
 *   未执行即判定主线程被堵，**在堵塞当下**抓主线程堆栈落盘（帧回调事后抓不到现场）。
 *
 * 文件落在外部私有目录 `getExternalFilesDir/jank-logs/jank-yyyy-MM-dd.txt`
 * （不可用时回退内部 `filesDir/jank-logs/`），按天分文件，保留 [MAX_AGE_DAYS] 天，
 * 单文件超 [MAX_FILE_BYTES] 重置。写入串行化到单线程后台，不阻塞主线程；
 * 记录节流 [MIN_RECORD_INTERVAL_MS]，持续卡顿不刷爆磁盘。不受日志等级影响：
 * 卡顿是诊断信号，等级调到 NONE 时也要能查（与 AI 请求摘要、崩溃追踪同口径）。
 *
 * 使用前需在 [android.app.Application.onCreate] 前后调用一次 [init]，
 * Activity 前台 [start]、退后台 [stop]。
 */
object JankLogger {

    private const val TAG = "JankLogger"
    private const val MAX_AGE_DAYS = 7
    private const val MAX_FILE_BYTES = 2 * 1024 * 1024
    /** 帧间隔超过该值记卡顿（约 7 帧 60Hz）。 */
    private const val FRAME_JANK_MS = 120L
    /** 帧间隔超过该值视为暂停/切后台残留，不记。 */
    private const val FRAME_IGNORE_MS = 10_000L
    // 1 秒一轮足够检出 1.5 秒主线程阻塞；此前 500ms 唤醒投递心跳，
    // 前台常驻时无谓耗电翻倍。
    private const val WATCHDOG_POLL_MS = 1_000L
    /** 主线程心跳超过该时长未执行，判定被堵并抓栈。 */
    private const val MAIN_BLOCK_MS = 1_500L
    private const val MIN_RECORD_INTERVAL_MS = 2_000L
    private const val FRAME_BURST_MS = 500L
    private const val FRAME_BURST_PAUSE_MS = 1_500L

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "jank-logger").apply { isDaemon = true }
    }
    private val fileNameFormat =
        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(java.time.ZoneId.systemDefault())
    private val timestampFormat =
        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(java.time.ZoneId.systemDefault())

    @Volatile
    private var logDir: File? = null

    private val running = AtomicBoolean(false)
    @Volatile
    private var lastFrameNanos = 0L
    @Volatile
    private var lastHeartbeatMs = 0L
    @Volatile
    private var blockReportedForBeat = 0L
    private val lastRecordMsAtomic = java.util.concurrent.atomic.AtomicLong(0L)
    /** 节流窗口内被合并掉的卡顿次数，下次落盘时附带，避免低估持续卡顿。 */
    private val suppressedCount = java.util.concurrent.atomic.AtomicInteger(0)
    private var watchdogThread: Thread? = null

    // 帧采样改为突发式：连续采样 [FRAME_BURST_MS] 后暂停
    // [FRAME_BURST_PAUSE_MS]。此前每帧无条件 repost，前台常驻时
    // Choreographer 以 60~120Hz 持续唤醒主线程，卡顿监测本身
    // 就在耗电抢帧；突发采样仍能抓持续卡顿，长阻塞由看门狗兜底。
    private var burstStartNanos = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running.get()) return
            if (burstStartNanos == 0L) burstStartNanos = frameTimeNanos
            val last = lastFrameNanos
            lastFrameNanos = frameTimeNanos
            if (last != 0L) {
                val deltaMs = (frameTimeNanos - last) / 1_000_000L
                if (deltaMs in FRAME_JANK_MS..FRAME_IGNORE_MS) {
                    record("FRAME_JANK frameMs=$deltaMs")
                }
            }
            if (frameTimeNanos - burstStartNanos >= FRAME_BURST_MS * 1_000_000L) {
                burstStartNanos = 0L
                lastFrameNanos = 0L
                mainHandler.postDelayed({
                    if (running.get()) Choreographer.getInstance().postFrameCallback(this)
                }, FRAME_BURST_PAUSE_MS)
            } else {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    /** 初始化日志目录。重复调用安全。 */
    fun init(context: Context) {
        if (logDir != null) return
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "jank-logs").apply { mkdirs() }
        logDir = dir
        ioExecutor.execute { cleanupOldLogs(dir) }
    }

    /** 前台开始捕捉（主线程调用）。重复 start 安全。 */
    fun start() {
        if (logDir == null) return
        if (!running.compareAndSet(false, true)) return
        lastFrameNanos = 0L
        burstStartNanos = 0L
        lastHeartbeatMs = System.currentTimeMillis()
        blockReportedForBeat = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
        watchdogThread = Thread({ watchdogLoop() }, "jank-watchdog").apply {
            isDaemon = true
            start()
        }
    }

    /** 退后台停止捕捉，清帧基线避免回前台首帧误报。 */
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        mainHandler.removeCallbacksAndMessages(null)
        lastFrameNanos = 0L
        burstStartNanos = 0L
        watchdogThread?.interrupt()
        watchdogThread = null
    }

    private fun watchdogLoop() {
        val mainHandler = Handler(Looper.getMainLooper())
        while (running.get()) {
            val beatAt = System.currentTimeMillis()
            mainHandler.post { lastHeartbeatMs = System.currentTimeMillis() }
            try {
                Thread.sleep(WATCHDOG_POLL_MS)
            } catch (e: InterruptedException) {
                return
            }
            if (!running.get()) return
            val blockedMs = System.currentTimeMillis() - lastHeartbeatMs
            if (blockedMs >= MAIN_BLOCK_MS && blockReportedForBeat != lastHeartbeatMs) {
                blockReportedForBeat = lastHeartbeatMs
                val stack = Looper.getMainLooper().thread.stackTrace
                    .joinToString("\n") { "    at $it" }
                record(
                    "MAIN_BLOCK blockedMs>=$blockedMs (heartbeat age, still blocked at capture)\n" +
                        "  main thread stack:\n$stack",
                    force = true
                )
            }
            // beatAt 仅作节拍标记，避免编译器优化掉心跳投递时序判断。
            if (beatAt == Long.MIN_VALUE) return
        }
    }

    private fun record(message: String, force: Boolean = false) {
        val dir = logDir ?: return
        val nowMs = System.currentTimeMillis()
        if (!force) {
            // 原子节流：帧回调（主线程）与看门狗线程并发 record 时不重复记。
            while (true) {
                val last = lastRecordMsAtomic.get()
                if (nowMs - last < MIN_RECORD_INTERVAL_MS) {
                    suppressedCount.incrementAndGet()
                    return
                }
                if (lastRecordMsAtomic.compareAndSet(last, nowMs)) break
            }
        } else {
            lastRecordMsAtomic.set(nowMs)
        }
        // 格式化/脱敏/堆统计移 io 线程：此前在主线程做，卡顿日志本身加重卡顿。
        ioExecutor.execute {
            val runtime = Runtime.getRuntime()
            val heapMb = (runtime.totalMemory() - runtime.freeMemory()) / 1024 / 1024
            val maxMb = runtime.maxMemory() / 1024 / 1024
            val suppressed = suppressedCount.getAndSet(0)
            val suppressedNote = if (suppressed > 0) " suppressed=$suppressed" else ""
            val line = "${timestampFormat.format(java.time.Instant.ofEpochMilli(nowMs))} WARN [Jank] " +
                "${LogRedactor.redact(message)}$suppressedNote heap=${heapMb}/${maxMb}MB\n"
            runCatching {
                val file = File(dir, "jank-${fileNameFormat.format(java.time.Instant.ofEpochMilli(nowMs))}.txt")
                if (file.length() > MAX_FILE_BYTES) {
                    file.writeText("--- 卡顿日志超过 ${MAX_FILE_BYTES / 1024 / 1024}MB 已重置 ---\n")
                }
                FileOutputStream(file, true).bufferedWriter(Charsets.UTF_8).use { it.write(line) }
            }.onFailure { Log.e(TAG, "写入卡顿日志失败", it) }
        }
    }

    /** 卡顿日志目录（未初始化时为 null）。 */
    fun logDirectory(): File? = logDir

    /** 全部卡顿日志文件，按文件名（日期）排序。 */
    fun listLogFiles(): List<File> {
        val dir = logDir ?: return emptyList()
        return dir.listFiles { f -> f.isFile && f.name.startsWith("jank-") }
            ?.sortedBy { it.name }
            ?: emptyList()
    }

    /** 删除单个卡顿日志文件。 */
    fun deleteLogFile(fileName: String): Boolean {
        val dir = logDir ?: return false
        if (fileName.contains('/') || fileName.contains('\\') || !fileName.startsWith("jank-")) return false
        val target = File(dir, fileName)
        // 排 ioExecutor 与追加写串行，避免删后旧写入又把文件建回来。
        val deleted = java.util.concurrent.atomic.AtomicBoolean(false)
        val latch = java.util.concurrent.CountDownLatch(1)
        ioExecutor.execute {
            deleted.set(target.exists() && target.isFile &&
                runCatching { target.delete() }.getOrDefault(false))
            latch.countDown()
        }
        runCatching { latch.await(5, java.util.concurrent.TimeUnit.SECONDS) }
        return deleted.get()
    }

    /** 清空全部卡顿日志，返回释放字节数。 */
    fun clearLogs(): Long {
        val dir = logDir ?: return 0L
        val freed = java.util.concurrent.atomic.AtomicLong(0)
        val latch = java.util.concurrent.CountDownLatch(1)
        ioExecutor.execute {
            dir.listFiles { f -> f.isFile && f.name.startsWith("jank-") }?.forEach { file ->
                val size = file.length()
                if (runCatching { file.delete() }.getOrDefault(false)) freed.addAndGet(size)
            }
            latch.countDown()
        }
        runCatching { latch.await(5, java.util.concurrent.TimeUnit.SECONDS) }
        return freed.get()
    }

    private fun cleanupOldLogs(dir: File) {
        val cutoff = System.currentTimeMillis() - MAX_AGE_DAYS * 24L * 60 * 60 * 1000
        dir.listFiles { f -> f.isFile && f.name.startsWith("jank-") }?.forEach { file ->
            if (file.lastModified() < cutoff) runCatching { file.delete() }
        }
    }
}
