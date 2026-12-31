package com.hulicode.core.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 救援失败处置：损坏库隔离重建、其他失败阻断重试达上限后降级，
 * 不永久卡死启动；失败计数跨启动持久化、成功后清零。
 */
class PaidProviderRescueTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun failed(kind: PaidProviderRescue.FailureKind) =
        PaidProviderRescue.SnapshotResult(
            PaidProviderRescue.SnapshotOutcome.FAILED, failureKind = kind
        )

    @Test
    fun decide_corruptDb_quarantineRebuildNotPermanentBlock() {
        val corrupt = failed(PaidProviderRescue.FailureKind.CORRUPT)
        assertEquals(
            PaidProviderRescue.Decision.QUARANTINE_REBUILD,
            PaidProviderRescue.decide(72, corrupt, failedAttempts = 1)
        )
        // 版本读不出（=0）的损坏库同样隔离重建，不每启动卡死。
        assertEquals(
            PaidProviderRescue.Decision.QUARANTINE_REBUILD,
            PaidProviderRescue.decide(0, corrupt, failedAttempts = 1)
        )
        assertFalse(PaidProviderRescue.shouldBlockMigration(0, corrupt))
    }

    @Test
    fun decide_otherFailure_blocksUntilAttemptCapThenDegrades() {
        val other = failed(PaidProviderRescue.FailureKind.OTHER)
        assertEquals(
            PaidProviderRescue.Decision.BLOCK_RETRY,
            PaidProviderRescue.decide(72, other, failedAttempts = 1)
        )
        assertTrue(
            PaidProviderRescue.shouldBlockMigration(72, other, failedAttempts = 1)
        )
        // 达上限且升级前备份完整：跳过救援继续迁移，Key 在备份里。
        assertEquals(
            PaidProviderRescue.Decision.SKIP_RESCUE_DEGRADED,
            PaidProviderRescue.decide(
                72, other,
                failedAttempts = PaidProviderRescue.MAX_SNAPSHOT_ATTEMPTS,
                preUpgradeBackupComplete = true
            )
        )
        // 达上限但备份不完整：隔离保留原库重建，仍不永久卡死。
        assertEquals(
            PaidProviderRescue.Decision.QUARANTINE_REBUILD,
            PaidProviderRescue.decide(
                72, other,
                failedAttempts = PaidProviderRescue.MAX_SNAPSHOT_ATTEMPTS,
                preUpgradeBackupComplete = false
            )
        )
    }

    @Test
    fun decide_successOrPastWindow_proceeds() {
        val ok = PaidProviderRescue.SnapshotResult(
            PaidProviderRescue.SnapshotOutcome.SNAPSHOT_OK, paidRows = 1
        )
        assertEquals(
            PaidProviderRescue.Decision.PROCEED,
            PaidProviderRescue.decide(72, ok)
        )
        assertEquals(
            PaidProviderRescue.Decision.PROCEED,
            PaidProviderRescue.decide(
                74, failed(PaidProviderRescue.FailureKind.CORRUPT)
            )
        )
    }

    @Test
    fun classifyFailure_corruptMessagesVsTransient() {
        assertEquals(
            PaidProviderRescue.FailureKind.CORRUPT,
            PaidProviderRescue.classifyFailure(
                RuntimeException("database disk image is malformed")
            )
        )
        assertEquals(
            PaidProviderRescue.FailureKind.CORRUPT,
            PaidProviderRescue.classifyFailure(
                IllegalStateException("ai_providers 表或 id 列缺失，无法确认付费行")
            )
        )
        assertEquals(
            PaidProviderRescue.FailureKind.CORRUPT,
            PaidProviderRescue.classifyFailure(
                RuntimeException(
                    "outer", RuntimeException("file is not a database")
                )
            )
        )
        assertEquals(
            PaidProviderRescue.FailureKind.OTHER,
            PaidProviderRescue.classifyFailure(
                RuntimeException("database is locked")
            )
        )
        assertEquals(
            PaidProviderRescue.FailureKind.OTHER,
            PaidProviderRescue.classifyFailure(
                RuntimeException("database or disk is full")
            )
        )
    }

    @Test
    fun failedAttempts_persistAcrossRestartsAndClearOnSuccess() {
        val dbFile = File(tmp.newFolder(), "agent.db")
        assertEquals(1, PaidProviderRescue.recordFailedAttempt(dbFile, 72))
        assertEquals(2, PaidProviderRescue.recordFailedAttempt(dbFile, 72))
        // 版本变化后重新计数。
        assertEquals(1, PaidProviderRescue.recordFailedAttempt(dbFile, 73))
        PaidProviderRescue.clearFailedAttempts(dbFile)
        assertEquals(1, PaidProviderRescue.recordFailedAttempt(dbFile, 73))
    }
}
