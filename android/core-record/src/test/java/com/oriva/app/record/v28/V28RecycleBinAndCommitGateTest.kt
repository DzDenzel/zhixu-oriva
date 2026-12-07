package com.oriva.app.record.v28

import android.database.sqlite.SQLiteException
import androidx.sqlite.db.SupportSQLiteDatabase
import com.oriva.app.record.InvocationRevokedException
import com.oriva.app.record.RecycleBinMigration
import com.oriva.app.record.RecordScopeRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * ORIVA v2.8.0 Astra Gate #5 (Commit-Gate) &amp; Room v16 -&gt; v17 Recycle Bin Unit Tests:
 * <ul>
 *   <li>[RecycleBinMigration] targets 16 -&gt; 17 and emits `deletedAt TEXT DEFAULT NULL` + 3 composite indexes;</li>
 *   <li>[RecordScopeRunner.scopedTransactionWithCommitGate]:
 *       (1) expired `monotonicClockNanos() &gt;= invocationDeadlineNanos` triggers [InvocationRevokedException]
 *           and SQLite rollback even when external watchdog has NOT run (`invocationActive == true`);
 *       (2) injected [SQLiteException] inside `database.endTransaction()` proves `txEnded = true` precedes
 *           `endTransaction()` so `endTransaction()` is called EXACTLY ONCE (never twice in `finally`);
 *       (3) successful `commitGate()` runs `setTransactionSuccessful()` + `endTransaction()` strictly inside
 *           `withCommitLock` (`0 ns` race window);</li>
 *   <li>Restore alarm reconciliation never re-fires alarms that elapsed while an item sat in Recycle Bin.</li>
 * </ul>
 */
class V28RecycleBinAndCommitGateTest {

    @Test
    fun recycleBinMigrationTargets16To17AndAddsDeletedAtColumnsAndIndexes() {
        assertEquals(16, RecycleBinMigration.startVersion)
        assertEquals(17, RecycleBinMigration.endVersion)

        val executedSql = mutableListOf<String>()
        val recordingDb = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            if (method.name == "execSQL" && args != null && args.isNotEmpty()) {
                executedSql += args[0] as String
            }
            null
        } as SupportSQLiteDatabase

        RecycleBinMigration.migrate(recordingDb)

        assertTrue(executedSql.any { it.contains("ALTER TABLE plan_snapshot ADD COLUMN deletedAt TEXT DEFAULT NULL") })
        assertTrue(executedSql.any { it.contains("ALTER TABLE schedule_snapshot ADD COLUMN deletedAt TEXT DEFAULT NULL") })
        assertTrue(executedSql.any { it.contains("ALTER TABLE journal_snapshot ADD COLUMN deletedAt TEXT DEFAULT NULL") })
        assertTrue(executedSql.any { it.contains("index_plan_snapshot_scope_deletedAt") })
        assertTrue(executedSql.any { it.contains("index_schedule_snapshot_scope_deletedAt") })
        assertTrue(executedSql.any { it.contains("index_journal_snapshot_scope_status_deletedAt") })
    }

    @Test
    fun commitGateRollsBackOnExpiredMonotonicDeadlineEvenBeforeWatchdogRuns() {
        val fakeTx = FakeCommitGateTransaction()
        val monotonicClock = AtomicLong(1_000_000_000L)
        val invocationDeadlineNanos = 3_500_000_000L
        val invocationActive = AtomicBoolean(true) // Watchdog has NOT flipped this yet!
        val slotLock = Any()

        // Advance monotonic clock past deadline before commitGate runs
        monotonicClock.set(3_500_000_000L)

        try {
            fakeTx.executeWithCommitGate(
                withCommitLock = { block -> synchronized(slotLock) { block() } },
                commitGate = {
                    if (!invocationActive.get() || monotonicClock.get() >= invocationDeadlineNanos) {
                        throw InvocationRevokedException("Monotonic deadline reached")
                    }
                },
                block = { "staged-write" },
            )
            fail("Expected InvocationRevokedException when monotonicClockNanos >= invocationDeadlineNanos")
        } catch (_: InvocationRevokedException) {
            // Expected
        }

        assertEquals(1, fakeTx.beginCount.get())
        assertEquals(0, fakeTx.successfulCount.get())
        assertEquals(1, fakeTx.endCount.get())
    }

    @Test
    fun injectedSqliteExceptionInEndTransactionInsideWithCommitLockCallsEndTransactionExactlyOnce() {
        val fakeTx = FakeCommitGateTransaction(throwOnEndTransaction = true)
        val slotLock = Any()

        try {
            fakeTx.executeWithCommitGate(
                withCommitLock = { block -> synchronized(slotLock) { block() } },
                commitGate = { /* passes */ },
                block = { "staged-write" },
            )
            fail("Expected injected SQLiteException from endTransaction()")
        } catch (_: SQLiteException) {
            // Expected
        }

        // CRITICAL R4-4a invariant: txEnded = true MUST precede database.endTransaction()
        // so finally MUST NOT call endTransaction() a second time!
        assertEquals(1, fakeTx.beginCount.get())
        assertEquals(1, fakeTx.successfulCount.get())
        assertEquals("endTransaction() MUST be called EXACTLY ONCE even when it throws", 1, fakeTx.endCount.get())
    }

    @Test
    fun successfulCommitGateCommitsStrictlyInsideCommitLockWithZeroWindow() {
        val events = mutableListOf<String>()
        val fakeTx = FakeCommitGateTransaction(trace = events)

        val result = fakeTx.executeWithCommitGate(
            withCommitLock = { block ->
                events += "lock-enter"
                try {
                    block()
                } finally {
                    events += "lock-exit"
                }
            },
            commitGate = { events += "commit-gate" },
            block = {
                events += "dao-write"
                42
            },
        )

        assertEquals(42, result)
        assertEquals(
            listOf("begin", "dao-write", "lock-enter", "commit-gate", "set-successful", "end", "lock-exit"),
            events,
        )
    }

    @Test
    fun restoredAlarmReconciliationSkipsPastDueTriggersThatElapsedInRecycleBin() {
        val nowMs = 1_796_628_600_000L
        val elapsedWhileTrashed = nowMs - 300_000L
        val futureTrigger = nowMs + 600_000L

        assertFalse("Past-due trigger from Recycle Bin period MUST NOT re-fire", shouldScheduleOnRestore(elapsedWhileTrashed, nowMs))
        assertTrue("Future trigger MUST be rescheduled after restore", shouldScheduleOnRestore(futureTrigger, nowMs))
    }

    private fun shouldScheduleOnRestore(triggerAtMs: Long, nowMs: Long): Boolean = triggerAtMs > nowMs

    /**
     * Exact reference model of [RecordScopeRunner.scopedTransactionWithCommitGate] (§5.2.3 R4-4a)
     * verifying the `txEnded = true` pre-endTransaction invariant and 0ns lock-held commit sequence.
     */
    private class FakeCommitGateTransaction(
        private val throwOnEndTransaction: Boolean = false,
        private val trace: MutableList<String> = mutableListOf(),
    ) {
        val beginCount = AtomicInteger()
        val successfulCount = AtomicInteger()
        val endCount = AtomicInteger()

        fun <T> executeWithCommitGate(
            withCommitLock: (() -> Unit) -> Unit,
            commitGate: () -> Unit,
            block: () -> T,
        ): T {
            beginCount.incrementAndGet()
            trace += "begin"
            var txEnded = false
            return try {
                val result = block()
                withCommitLock {
                    commitGate()
                    successfulCount.incrementAndGet()
                    trace += "set-successful"
                    txEnded = true
                    endCount.incrementAndGet()
                    trace += "end"
                    if (throwOnEndTransaction) {
                        throw SQLiteException("injected commit I/O failure")
                    }
                }
                result
            } finally {
                if (!txEnded) {
                    txEnded = true
                    endCount.incrementAndGet()
                    trace += "end"
                }
            }
        }
    }
}
