package com.planlock.app.record

import com.planlock.app.api.dto.SyncPluginRecordItem
import com.planlock.app.api.dto.SyncUserPluginItem
import com.planlock.app.record.entity.PendingRecordEntity
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class PluginSyncMigrationTest {
    @Test
    fun `plugin sync migration targets version 12 to 13`() {
        assertEquals(12, PluginSyncMigration.startVersion)
        assertEquals(13, PluginSyncMigration.endVersion)
    }

    @Test
    fun `sync entity keys and storage quotas match v26 specification`() {
        assertEquals(16 * 1024, RecordStore.MAX_PLUGIN_RECORD_JSON_BYTES)
        assertEquals(200, RecordStore.MAX_PLUGIN_RECORDS_PER_PLUGIN)

        val pluginPending = PendingRecordEntity(
            type = "user_plugin_upsert",
            planId = null,
            clientId = "up-1",
            payload = Json.encodeToString(
                UserPluginPendingUpsert(
                    SyncUserPluginItem(
                        pluginId = "quick-notes",
                        pluginVersion = "1.0.0",
                        sourceId = "official",
                        enabled = true,
                        baseVersion = null,
                        deleted = false,
                    )
                )
            ),
        )
        assertEquals("userPlugin:quick-notes", pluginPending.syncEntityKey())

        val recordPending = PendingRecordEntity(
            type = "plugin_record_upsert",
            planId = null,
            clientId = "pr-1",
            payload = Json.encodeToString(
                PluginRecordPendingUpsert(
                    SyncPluginRecordItem(
                        pluginId = "quick-notes",
                        recordKey = "notes",
                        payloadJson = "[]",
                        baseVersion = 0L,
                        deleted = false,
                        clientId = "pr-1",
                    )
                )
            ),
        )
        assertEquals("pluginRecord:quick-notes:notes", recordPending.syncEntityKey())
    }
}
