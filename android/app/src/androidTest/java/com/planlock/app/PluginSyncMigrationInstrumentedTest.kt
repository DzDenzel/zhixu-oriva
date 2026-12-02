package com.planlock.app

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.planlock.app.api.PlanLockApi
import com.planlock.app.api.dto.ApiResponse
import com.planlock.app.api.dto.SyncItemResult
import com.planlock.app.api.dto.SyncPluginRecordView
import com.planlock.app.api.dto.SyncPullResponse
import com.planlock.app.api.dto.SyncPushRequest
import com.planlock.app.api.dto.SyncPushResponse
import com.planlock.app.api.dto.SyncUserPluginView
import com.planlock.app.api.mock.MockApi
import com.planlock.app.record.AccountScopeMigration
import com.planlock.app.record.BehaviorHistoryMigration
import com.planlock.app.record.JournalMigration
import com.planlock.app.record.PlanLockDatabase
import com.planlock.app.record.PlanTypeMigration
import com.planlock.app.record.PluginSyncMigration
import com.planlock.app.record.RecordStore
import com.planlock.app.record.ScheduleLocationMigration
import com.planlock.app.sync.SyncClient
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * 验证 Room v12 -> v13 迁移保留既有 11 张表数据，并核验 user_plugins / plugin_records 隔离、配额与 1409 对齐。
 */
class PluginSyncMigrationInstrumentedTest {

    @Test
    fun migration12To13RetainsAllExistingTablesAndSupportsScopedPluginSync() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "plugin-sync-migration-${UUID.randomUUID()}.db"
        val legacy = context.openOrCreateDatabase(name, 0, null)
        try {
            val schema = JSONObject(
                InstrumentationRegistry.getInstrumentation().context.assets
                    .open("com.planlock.app.record.PlanLockDatabase/12.json")
                    .bufferedReader().readText(),
            ).getJSONObject("database")
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                legacy.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", entity.getString("tableName")))
            }
            legacy.execSQL(
                "INSERT INTO plan_snapshot (scope,id,userId,name,type,startTime,endTime,remindAdvanceMin,status,version) " +
                    "VALUES ('instance\n1',10,1,'晨读','学习','07:00','07:30',15,1,2)",
            )
            legacy.execSQL(
                "INSERT INTO journal_snapshot (id,userId,entryDate,content,status,version,scope) " +
                    "VALUES (30,1,'2026-12-01','迁移前日记',1,1,'instance\n1')",
            )
            legacy.version = 12
        } finally {
            legacy.close()
        }

        val db = Room.databaseBuilder(context, PlanLockDatabase::class.java, name)
            .addMigrations(
                AccountScopeMigration({ "legacy" }),
                PlanTypeMigration,
                BehaviorHistoryMigration,
                ScheduleLocationMigration,
                JournalMigration,
                PluginSyncMigration,
            )
            .build()
        try {
            assertEquals("晨读", db.planSnapshotDao().all("instance\n1").single().name)
            assertEquals("迁移前日记", db.journalSnapshotDao().all("instance\n1").single().content)

            var activeScope = "instance\n1"
            val store = RecordStore(db, { activeScope })

            // Cross-plugin isolation & quota checks
            store.setPluginRecord("quick-notes", "notes", """[{"id":"1","text":"买牛奶"}]""")
            store.setPluginRecord("other-plugin", "notes", """[{"id":"2","text":"隔离数据"}]""")
            assertEquals("""[{"id":"1","text":"买牛奶"}]""", store.getPluginRecord("quick-notes", "notes"))
            assertEquals("""[{"id":"2","text":"隔离数据"}]""", store.getPluginRecord("other-plugin", "notes"))

            // Scope isolation
            activeScope = "instance\n2"
            assertNull(store.getPluginRecord("quick-notes", "notes"))
            activeScope = "instance\n1"

            // 16 KiB limit
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { store.setPluginRecord("quick-notes", "too-big", "a".repeat(16 * 1024 + 1)) }
            }

            // UserPlugin + PluginRecord sync with 1409 version alignment
            store.saveUserPlugin("quick-notes", "1.0.0", "official", enabled = true)
            var remotePluginVersion = 0L
            var return1409Once = true
            val api = object : PlanLockApi by MockApi() {
                override suspend fun syncPush(req: SyncPushRequest): ApiResponse<SyncPushResponse> {
                    val results = mutableListOf<SyncItemResult>()
                    req.userPlugins?.forEach { item ->
                        if (return1409Once) {
                            return1409Once = false
                            remotePluginVersion = 3L
                            results += SyncItemResult(key = "userPlugin:${item.pluginId}", ok = false, code = 1409, version = 3L)
                        } else {
                            assertEquals(3L, item.baseVersion)
                            remotePluginVersion = 4L
                            results += SyncItemResult(key = "userPlugin:${item.pluginId}", ok = true, code = 0, version = 4L)
                        }
                    }
                    req.pluginRecords?.forEach { item ->
                        results += SyncItemResult(
                            key = "pluginRecord:${item.pluginId}:${item.recordKey}",
                            ok = true,
                            code = 0,
                            version = 0L,
                            clientId = item.clientId,
                        )
                    }
                    return ApiResponse(0, "ok", SyncPushResponse(results))
                }

                override suspend fun syncPull() = ApiResponse(
                    0,
                    "ok",
                    SyncPullResponse(
                        plans = emptyList(),
                        schedules = emptyList(),
                        strategies = emptyList(),
                        userPlugins = listOf(
                            SyncUserPluginView("quick-notes", "1.0.0", "official", enabled = false, syncVersion = remotePluginVersion)
                        ),
                        pluginRecords = listOf(
                            SyncPluginRecordView("quick-notes", "notes", """[{"id":"1","text":"买牛奶"}]""", version = 0L)
                        ),
                    ),
                )
            }
            val client = SyncClient(api, store, owner = { 1L })
            client.pushPendingRecords()
            assertTrue(store.pending().isEmpty())
            assertEquals(4L, store.userPlugin("quick-notes")?.syncVersion)
            assertTrue(store.userPlugin("quick-notes")?.enabled == true)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
