package com.hulicode.feature.agent.presentation.run

import android.content.Context
import android.os.PowerManager
import com.hulicode.feature.agent.domain.run.RunKeepalive
import com.hulicode.feature.terminal.service.TerminalKeepaliveService
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RunKeepaliveTest {

    private val events = ConcurrentLinkedQueue<String>()
    private lateinit var keepalive: RunKeepalive

    @Before
    fun setUp() {
        mockkObject(TerminalKeepaliveService.Companion)
        val wakeLock = mockk<PowerManager.WakeLock>(relaxed = true) {
            every { isHeld } returns false
        }
        val powerManager = mockk<PowerManager>(relaxed = true) {
            every { newWakeLock(any(), any()) } returns wakeLock
        }
        val context = mockk<Context>(relaxed = true) {
            every { getSystemService(Context.POWER_SERVICE) } returns powerManager
        }
        keepalive = RunKeepalive(context)
    }

    @After
    fun tearDown() {
        unmockkObject(TerminalKeepaliveService.Companion)
    }

    @Test
    fun releaseToZeroStopAndNextAcquireStart_areSerializedWithGeneration() {
        every { TerminalKeepaliveService.startSession(any(), any(), any()) } answers {
            events.add("start:${thirdArg<Long?>()}")
            true
        }
        val stopEntered = CountDownLatch(1)
        val stopRelease = CountDownLatch(1)
        every { TerminalKeepaliveService.stopSession(any(), any(), any()) } answers {
            events.add("stop:${thirdArg<Long?>()}")
            stopEntered.countDown()
            stopRelease.await(5, TimeUnit.SECONDS)
        }

        keepalive.acquire()
        assertEquals(listOf("start:1"), events.toList())

        // release 归零的 stop 发出期间，新一轮 acquire 不能越过它先 start：
        // 否则旧 stop 后到会摘掉新一轮的 owner 登记。
        val releaser = thread { keepalive.release() }
        assertTrue(stopEntered.await(5, TimeUnit.SECONDS))
        val acquirerDone = CountDownLatch(1)
        val acquirer = thread {
            keepalive.acquire()
            acquirerDone.countDown()
        }
        assertFalse(
            "acquire 不应越过未完成的 stop",
            acquirerDone.await(300, TimeUnit.MILLISECONDS)
        )
        assertEquals(listOf("start:1", "stop:2"), events.toList())

        stopRelease.countDown()
        releaser.join(5_000)
        acquirer.join(5_000)
        assertEquals(listOf("start:1", "stop:2", "start:3"), events.toList())

        // 收尾释放，取消看门狗。
        every { TerminalKeepaliveService.stopSession(any(), any(), any()) } answers {
            events.add("stop:${thirdArg<Long?>()}")
        }
        keepalive.release()
        assertEquals("stop:4", events.last())
    }

    @Test
    fun nestedAcquireRelease_onlyStartsAndStopsOnce() {
        every { TerminalKeepaliveService.startSession(any(), any(), any()) } answers {
            events.add("start:${thirdArg<Long?>()}")
            true
        }
        every { TerminalKeepaliveService.stopSession(any(), any(), any()) } answers {
            events.add("stop:${thirdArg<Long?>()}")
        }

        keepalive.acquire()
        keepalive.acquire()
        keepalive.release()
        assertEquals(listOf("start:1"), events.toList())
        keepalive.release()
        assertEquals(listOf("start:1", "stop:2"), events.toList())
        // 多余 release 不再发出 stop。
        keepalive.release()
        assertEquals(listOf("start:1", "stop:2"), events.toList())
    }
}
