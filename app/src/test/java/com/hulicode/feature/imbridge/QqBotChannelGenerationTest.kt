package com.hulicode.feature.imbridge

import com.hulicode.feature.imbridge.data.ConnectionGeneration
import com.hulicode.feature.imbridge.data.QqHeartbeatPolicy
import com.hulicode.feature.imbridge.data.SingleFlightGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class QqBotChannelGenerationTest {

    @Test
    fun oldGenerationEvents_areNotLiveAfterRestart() {
        val generations = ConnectionGeneration<Any>()
        val oldConnection = Any()
        val oldGen = generations.nextGeneration()
        assertTrue(generations.register(oldGen, oldConnection))
        assertTrue(generations.isLive(oldGen, oldConnection))

        // stop/start 快速重启：旧连接迟到事件凭代次+实例被隔离。
        val newConnection = Any()
        val newGen = generations.nextGeneration()
        assertTrue(generations.register(newGen, newConnection))
        assertFalse(generations.isLive(oldGen, oldConnection))
        assertTrue(generations.isLive(newGen, newConnection))
        assertSame(newConnection, generations.currentValue())

        // 旧代次不能再登记回来。
        assertFalse(generations.register(oldGen, oldConnection))
        assertSame(newConnection, generations.currentValue())
    }

    @Test
    fun oldConnectionCleanup_doesNotClearNewConnection() {
        val generations = ConnectionGeneration<Any>()
        val first = Any()
        val gen = generations.nextGeneration()
        assertTrue(generations.register(gen, first))

        // 同代重连替换上一条：旧连接收尾只清自己。
        val second = Any()
        assertTrue(generations.register(gen, second))
        assertFalse(generations.isLive(gen, first))
        assertFalse(generations.clearIfCurrent(first))
        assertSame(second, generations.currentValue())
        assertTrue(generations.clearIfCurrent(second))
        assertNull(generations.currentValue())
    }

    @Test
    fun terminalGate_onlyFirstTriggerWins() {
        val gate = SingleFlightGate()
        assertTrue(gate.tryEnter())
        assertFalse(gate.tryEnter())
        assertFalse(gate.tryEnter())
    }

    @Test
    fun heartbeatWatchdog_twoMissedAcksPlusGrace() {
        val interval = 30_000L
        val lastAck = 1_000_000L
        // 一个周期内、恰好两个周期都不算超时（ACK 可能在路上）。
        assertFalse(QqHeartbeatPolicy.isTimedOut(lastAck + interval, lastAck, interval))
        assertFalse(QqHeartbeatPolicy.isTimedOut(lastAck + interval * 2, lastAck, interval))
        assertFalse(
            QqHeartbeatPolicy.isTimedOut(
                lastAck + QqHeartbeatPolicy.timeoutMs(interval), lastAck, interval
            )
        )
        // 超过两个周期加宽限仍无 ACK：判定半开连接触发重连。
        assertTrue(
            QqHeartbeatPolicy.isTimedOut(
                lastAck + QqHeartbeatPolicy.timeoutMs(interval) + 1, lastAck, interval
            )
        )
        // 尚未收到过 ACK 基线（lastAck=0）不误判。
        assertFalse(QqHeartbeatPolicy.isTimedOut(lastAck, 0L, interval))
        assertEquals(65_000L, QqHeartbeatPolicy.timeoutMs(interval))
    }
}
