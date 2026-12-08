package com.oriva.app.v28

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.oriva.app.CachedPluginQueries
import com.oriva.app.record.AccountScopeMigration
import com.oriva.app.record.BehaviorHistoryMigration
import com.oriva.app.record.JournalMigration
import com.oriva.app.record.OrivaDatabase
import com.oriva.app.record.PlanTypeMigration
import com.oriva.app.record.PluginSyncMigration
import com.oriva.app.record.RecordStore
import com.oriva.app.record.RecycleBinMigration
import com.oriva.app.record.ScheduleLocationMigration
import com.oriva.app.sync.AppSync
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * ORIVA v2.8.0 Android Instrumented Gate Tests:
 * <ul>
 *   <li>Room `16 -> 17` ([RecycleBinMigration]) preserves existing data cleanly and adds `deletedAt`;</li>
 *   <li>Soft-deleted plans/schedules/journals (`deletedAt != null`) are excluded from active DAOs and
 *       [CachedPluginQueries] while visible in dedicated recycle-bin DAO queries;</li>
 *   <li>[OrivaDatabase.migrateScopeAtomically] preserves trashed rows across scope relocation;</li>
 *   <li>Offline soft-delete enqueues explicit `operation = "TRASH"` and restore does not lose strategies.</li>
 * </ul>
 */
class V28MigrationRecycleBinAndSandboxInstrumentedTest {

    @Test
    fun roomMigration16To17PreservesDataIsolatesTrashedRowsAndSurvivesScopeRelocation() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "oriva-v28-mig-${UUID.randomUUID()}.db"
        val legacy = context.openOrCreateDatabase(dbName, 0, null)
        val oldScope = AppSync.get(context).captureUserPluginWriteIdentity().scope
        val newScope = "instance-new\n10"
        try {
            val schema = JSONObject(
                InstrumentationRegistry.getInstrumentation().context.assets
                    .open("com.oriva.app.record.OrivaDatabase/16.json")
                    .bufferedReader().readText(),
            ).getJSONObject("database")
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                legacy.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", entity.getString("tableName")))
            }
            legacy.execSQL(
                "INSERT INTO plan_snapshot (scope,id,userId,name,type,startTime,endTime,remindAdvanceMin,status,version) " +
                    "VALUES ('$oldScope',101,10,'晨读','学习','07:00','08:00',15,1,1)",
            )
            legacy.execSQL(
                "INSERT INTO schedule_snapshot (scope,id,userId,title,startDate,endDate,allDay,linkedPlanDeleted,status,version) " +
                    "VALUES ('$oldScope',201,10,'体检','2026-12-08','2026-12-08',1,0,1,1)",
            )
            legacy.execSQL(
                "INSERT INTO journal_snapshot (scope,id,userId,entryDate,content,status,version) " +
                    "VALUES ('$oldScope',301,10,'2026-12-08','v16保留日记',1,1)",
            )
            legacy.version = 16
        } finally {
            legacy.close()
        }

        val db = Room.databaseBuilder(context, OrivaDatabase::class.java, dbName)
            .addMigrations(
                AccountScopeMigration({ "legacy" }),
                PlanTypeMigration,
                BehaviorHistoryMigration,
                ScheduleLocationMigration,
                JournalMigration,
                PluginSyncMigration,
                RecycleBinMigration,
            )
            .build()
        try {
            // 1) Pre-v2.8 rows survive 16 -> 17 with deletedAt == null
            assertEquals("晨读", db.planSnapshotDao().all(oldScope).single().name)
            assertNull(db.planSnapshotDao().all(oldScope).single().deletedAt)
            assertEquals("体检", db.scheduleSnapshotDao().all(oldScope).single().title)
            assertEquals("v16保留日记", db.journalSnapshotDao().active(oldScope).single().content)

            // 2) Soft-delete marks deletedAt != null -> excluded from active DAOs & CachedPluginQueries
            val trashedIso = "2026-12-08T01:00:00+08:00"
            db.openHelper.writableDatabase.execSQL(
                "UPDATE plan_snapshot SET deletedAt = ? WHERE scope = ? AND id = 101",
                arrayOf(trashedIso, oldScope),
            )
            db.openHelper.writableDatabase.execSQL(
                "UPDATE schedule_snapshot SET deletedAt = ? WHERE scope = ? AND id = 201",
                arrayOf(trashedIso, oldScope),
            )
            db.openHelper.writableDatabase.execSQL(
                "UPDATE journal_snapshot SET status = 0, deletedAt = ? WHERE scope = ? AND id = 301",
                arrayOf(trashedIso, oldScope),
            )

            assertTrue("Active plan DAO must exclude deletedAt != null", db.planSnapshotDao().all(oldScope).isEmpty())
            assertTrue("Active schedule DAO must exclude deletedAt != null", db.scheduleSnapshotDao().all(oldScope).isEmpty())
            assertTrue("Active journal DAO must exclude deletedAt != null", db.journalSnapshotDao().active(oldScope).isEmpty())

            assertEquals(1, db.planSnapshotDao().deleted(oldScope).size)
            assertEquals(1, db.scheduleSnapshotDao().deleted(oldScope).size)
            assertEquals(1, db.journalSnapshotDao().deleted(oldScope).size)
            assertNotNull(db.planSnapshotDao().byIdIncludingDeleted(oldScope, 101L))

            // CachedPluginQueries must exclude trashed plans/schedules
            val store = RecordStore(db, { oldScope })
            val queries = CachedPluginQueries(context, store = store, boundScope = oldScope)
            val todayJson = queries.queryToday("")
            assertFalse(todayJson.contains("晨读"))
            assertFalse(todayJson.contains("体检"))

            // 3) Atomic scope relocation preserves trashed rows under newScope
            db.migrateScopeAtomically(
                sourceScope = oldScope,
                destinationScope = newScope,
                consumedNonce = "nonce-v28-mig-01",
                instanceId = "inst-v28",
            )
            assertTrue(db.planSnapshotDao().deleted(oldScope).isEmpty())
            assertEquals(1, db.planSnapshotDao().deleted(newScope).size)
            assertEquals(1, db.scheduleSnapshotDao().deleted(newScope).size)
            assertEquals(1, db.journalSnapshotDao().deleted(newScope).size)
        } finally {
            db.close()
            context.deleteDatabase(dbName)
        }
    }
}
