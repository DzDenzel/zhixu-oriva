package com.oriva.app

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.oriva.app.api.OrivaApi
import com.oriva.app.api.dto.ApiResponse
import com.oriva.app.api.dto.SyncItemResult
import com.oriva.app.api.dto.SyncPluginRecordView
import com.oriva.app.api.dto.SyncPullResponse
import com.oriva.app.api.dto.SyncPushRequest
import com.oriva.app.api.dto.SyncPushResponse
import com.oriva.app.api.dto.SyncUserPluginView
import com.oriva.app.api.mock.MockApi
import com.oriva.app.record.AccountScopeMigration
import com.oriva.app.record.BehaviorHistoryMigration
import com.oriva.app.record.JournalMigration
import com.oriva.app.record.OrivaDatabase
import com.oriva.app.record.PlanTypeMigration
import com.oriva.app.record.PluginSyncMigration
import com.oriva.app.record.RecycleBinMigration
import com.oriva.app.record.RecordStore
import com.oriva.app.record.ScheduleLocationMigration
import com.oriva.app.sync.SyncClient
import com.oriva.plugin.PluginTrustAnchors
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun migration13To14PinsOnlyImmutableBuiltInSigners() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "plugin-signer-migration-${UUID.randomUUID()}.db"
        val sources = PluginTrustAnchors.fingerprintsBySource.keys + "fixture-custom-source"
        val legacy = context.openOrCreateDatabase(name, 0, null)
        try {
            val entities = instrumentation.context.assets
                .open("com.oriva.app.record.OrivaDatabase/13.json")
                .bufferedReader().use { JSONObject(it.readText()) }
                .getJSONObject("database").getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                legacy.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = entity.getJSONArray("indices")
                for (j in 0 until indices.length()) {
                    legacy.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            for (source in sources) {
                legacy.execSQL(
                    "INSERT INTO user_plugins (scope, pluginId, pluginVersion, sourceId, enabled, configJson, syncVersion, deleted, synced) VALUES (?, ?, '1', ?, 1, '{}', 7, 0, 1)",
                    arrayOf("fixture\n1", source, source),
                )
            }
            legacy.version = 13
        } finally {
            legacy.close()
        }

        val db = Room.databaseBuilder(context, OrivaDatabase::class.java, name)
            .addMigrations(RecycleBinMigration).build()
        try {
            val records = RecordStore(db, { "fixture\n1" })
            for ((source, fingerprints) in PluginTrustAnchors.fingerprintsBySource) {
                val migrated = checkNotNull(records.userPlugin(source))
                assertEquals(fingerprints.single(), migrated.signerSha256)
                assertFalse(migrated.cloudUpdateNeedsApproval)
            }
            val custom = checkNotNull(records.userPlugin("fixture-custom-source"))
            assertNull(custom.signerSha256)
            assertEquals("{}", custom.configJson)
            assertTrue(custom.enabled)
            assertEquals(7L, custom.syncVersion)
            assertFalse(custom.cloudUpdateNeedsApproval)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun migration14To15PreservesBuiltInSignersAndQuarantinesCustomAuthorizations() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "plugin-approval-migration-${UUID.randomUUID()}.db"
        val customSigner = "9E:F2:5D:86:1C:6F:56:A7:3D:49:49:10:66:28:7C:72:CA:8C:01:52:36:20:AC:33:CE:81:C4:5B:24:E4:1D:4B"
        val legacy = context.openOrCreateDatabase(name, 0, null)
        try {
            val entities = instrumentation.context.assets
                .open("com.oriva.app.record.OrivaDatabase/14.json")
                .bufferedReader().use { JSONObject(it.readText()) }
                .getJSONObject("database").getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                legacy.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = entity.getJSONArray("indices")
                for (j in 0 until indices.length()) {
                    legacy.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            for ((source, fingerprints) in PluginTrustAnchors.fingerprintsBySource) {
                legacy.execSQL(
                    "INSERT INTO user_plugins (scope, pluginId, pluginVersion, sourceId, enabled, configJson, syncVersion, deleted, synced, signerSha256) VALUES (?, ?, '1', ?, 1, ?, 5, 0, 1, ?)",
                    arrayOf("fixture\n1", "built-in-$source", source, """{"src":"$source"}""", fingerprints.single()),
                )
            }
            legacy.execSQL(
                "INSERT INTO user_plugins (scope, pluginId, pluginVersion, sourceId, enabled, configJson, syncVersion, deleted, synced, signerSha256) VALUES (?, ?, '2', 'custom-s', 1, '{\"b\":2}', 8, 0, 1, ?)",
                arrayOf("fixture\n1", "custom-plugin", customSigner),
            )
            legacy.execSQL(
                "INSERT INTO user_plugins (scope, pluginId, pluginVersion, sourceId, enabled, configJson, syncVersion, deleted, synced, signerSha256) VALUES (?, ?, '2', 'custom-s', 0, NULL, 9, 1, 1, NULL)",
                arrayOf("fixture\n1", "custom-deleted"),
            )
            legacy.version = 14
        } finally {
            legacy.close()
        }

        val db = Room.databaseBuilder(context, OrivaDatabase::class.java, name)
            .addMigrations(RecycleBinMigration).build()
        try {
            val records = RecordStore(db, { "fixture\n1" })
            for ((source, fingerprints) in PluginTrustAnchors.fingerprintsBySource) {
                val builtIn = checkNotNull(records.userPlugin("built-in-$source"))
                assertTrue(builtIn.enabled)
                assertEquals(fingerprints.single(), builtIn.signerSha256)
                assertEquals("""{"src":"$source"}""", builtIn.configJson)
                assertFalse(builtIn.cloudUpdateNeedsApproval)
            }
            val custom = checkNotNull(records.userPlugin("custom-plugin"))
            assertFalse(custom.enabled)
            assertNull(custom.configJson)
            assertNull(custom.signerSha256)
            assertEquals(8L, custom.syncVersion)
            assertFalse(custom.deleted)
            assertTrue(custom.cloudUpdateNeedsApproval)

            val deleted = checkNotNull(records.userPlugin("custom-deleted"))
            assertTrue(deleted.deleted)
            assertNull(deleted.signerSha256)
            assertFalse(deleted.cloudUpdateNeedsApproval)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun migration12To13RetainsAllExistingTablesAndSupportsScopedPluginSync() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "plugin-sync-migration-${UUID.randomUUID()}.db"
        val legacy = context.openOrCreateDatabase(name, 0, null)
        try {
            val schema = JSONObject(
                InstrumentationRegistry.getInstrumentation().context.assets
                    .open("com.oriva.app.record.OrivaDatabase/12.json")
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

        val db = Room.databaseBuilder(context, OrivaDatabase::class.java, name)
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

            // 16 KiB UTF-8 limit & strict JSON checks
            val exact16KiB = "\"${"中".repeat(5460)}xx\""
            assertEquals(16 * 1024, exact16KiB.toByteArray(Charsets.UTF_8).size)
            store.setPluginRecord("quick-notes", "exact-16kib", exact16KiB)
            assertEquals(exact16KiB, store.getPluginRecord("quick-notes", "exact-16kib"))
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { store.setPluginRecord("quick-notes", "too-big", "\"${"中".repeat(5460)}xxx\"") }
            }
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { store.setPluginRecord("quick-notes", "bare-str", "hello") }
            }
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { store.setPluginRecord("quick-notes", "trailing", """{"a":1} extra""") }
            }
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { store.setPluginRecord("quick-notes", "nan", "NaN") }
            }
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { store.setPluginRecord("quick-notes", "surrogate", "\"bad-\uD800\"") }
            }

            // configJson preserved when toggling with preserveConfigWhenNull = true
            store.saveUserPlugin("quick-notes", "1.0.0", "official", enabled = true, configJson = """{"mode":"compact"}""")
            assertEquals("""{"mode":"compact"}""", store.userPlugin("quick-notes")?.configJson)
            store.saveUserPlugin("quick-notes", "1.0.0", "official", enabled = false)
            assertEquals("""{"mode":"compact"}""", store.userPlugin("quick-notes")?.configJson)
            store.saveUserPlugin("quick-notes", "1.0.0", "official", enabled = true)

            // UserPlugin + PluginRecord sync with 1409 version alignment on BOTH userPlugins and pluginRecords
            var remotePluginVersion = 0L
            var remoteRecordVersion = 0L
            var returnUserPlugin1409Once = true
            var returnRecord1409Once = true
            val api = object : OrivaApi by MockApi() {
                override suspend fun syncPush(req: SyncPushRequest): ApiResponse<SyncPushResponse> {
                    val results = mutableListOf<SyncItemResult>()
                    req.userPlugins?.forEach { item ->
                        if (returnUserPlugin1409Once) {
                            returnUserPlugin1409Once = false
                            remotePluginVersion = 3L
                            results += SyncItemResult(key = "userPlugin:${item.pluginId}", ok = false, code = 1409, version = 3L)
                        } else {
                            assertEquals(3L, item.baseVersion)
                            remotePluginVersion = 4L
                            results += SyncItemResult(key = "userPlugin:${item.pluginId}", ok = true, code = 0, version = 4L)
                        }
                    }
                    req.pluginRecords?.forEach { item ->
                        if (item.recordKey == "notes" && returnRecord1409Once) {
                            returnRecord1409Once = false
                            remoteRecordVersion = 2L
                            results += SyncItemResult(
                                key = "pluginRecord:${item.pluginId}:${item.recordKey}",
                                ok = false,
                                code = 1409,
                                version = 2L,
                                clientId = item.clientId,
                            )
                        } else {
                            remoteRecordVersion += 1L
                            results += SyncItemResult(
                                key = "pluginRecord:${item.pluginId}:${item.recordKey}",
                                ok = true,
                                code = 0,
                                version = remoteRecordVersion,
                                clientId = item.clientId,
                            )
                        }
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
                            SyncUserPluginView("quick-notes", "1.0.0", "official", enabled = false, configJson = """{"mode":"compact"}""", syncVersion = remotePluginVersion)
                        ),
                        pluginRecords = listOf(
                            SyncPluginRecordView("quick-notes", "notes", """[{"id":"1","text":"买牛奶"}]""", version = remoteRecordVersion)
                        ),
                    ),
                )
            }
            val client = SyncClient(api, store, owner = { 1L })
            client.pushPendingRecords()
            assertTrue(store.pending().isEmpty())
            assertEquals(4L, store.userPlugin("quick-notes")?.syncVersion)
            assertTrue(store.userPlugin("quick-notes")?.enabled == true)
            assertEquals("""{"mode":"compact"}""", store.userPlugin("quick-notes")?.configJson)

            // Pending local disable must survive pull returning stale enabled=true when push failed
            store.saveUserPlugin("quick-notes", "1.0.0", "official", enabled = false)
            val stalePullApi = object : OrivaApi by MockApi() {
                override suspend fun syncPull() = ApiResponse(
                    0,
                    "ok",
                    SyncPullResponse(
                        plans = emptyList(),
                        schedules = emptyList(),
                        strategies = emptyList(),
                        userPlugins = listOf(
                            SyncUserPluginView("quick-notes", "1.0.0", "official", enabled = true, configJson = """{"mode":"compact"}""", syncVersion = 99L)
                        ),
                    ),
                )
            }
            SyncClient(stalePullApi, store, owner = { 1L }).pull()
            val mergedAfterStalePull = store.effectiveUserPlugins().single { it.pluginId == "quick-notes" }
            assertEquals(false, mergedAfterStalePull.enabled)
            assertEquals("""{"mode":"compact"}""", mergedAfterStalePull.configJson)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
