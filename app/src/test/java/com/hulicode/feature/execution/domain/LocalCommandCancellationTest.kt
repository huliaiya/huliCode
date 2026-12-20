package com.hulicode.feature.execution.domain
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LocalCommandCancellationTest {
    @Test
    fun cancellationTerminatesProcessWhileItsOutputIsIdle() = runBlocking {
        assumeTrue(File("/bin/sh").canExecute())
        val process = ProcessBuilder("/bin/sh", "-c", "echo ready; exec sleep 60").start()
        val ready = CompletableDeferred<String?>()
        val job = launch(Dispatchers.IO) {
            val cancellationHook = coroutineContext.job.terminateCommandOnCancellation(process)
            try {
                process.inputStream.bufferedReader().use { reader ->
                    ready.complete(reader.readLine())
                    reader.readLine()
                }
            } catch (_: java.io.IOException) {
                // 取消时 terminateCommandOnCancellation 会销毁进程并关闭输出流，阻塞中的 readLine 抛 IOException 属预期
            } finally {
                cancellationHook.dispose()
            }
        }
        try {
            assertEquals("ready", withTimeout(3_000) { ready.await() })
            withTimeout(3_000) { job.cancelAndJoin() }
            assertTrue(process.waitFor(1, TimeUnit.SECONDS))
        } finally {
            process.destroyForcibly()
            process.waitFor(3, TimeUnit.SECONDS)
        }
    }
}
