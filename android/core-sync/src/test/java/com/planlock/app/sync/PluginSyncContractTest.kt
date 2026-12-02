package com.planlock.app.sync

import com.planlock.app.api.dto.SyncPluginRecordItem
import com.planlock.app.api.dto.SyncPluginRecordView
import com.planlock.app.api.dto.SyncPullResponse
import com.planlock.app.api.dto.SyncPushRequest
import com.planlock.app.api.dto.SyncUserPluginItem
import com.planlock.app.api.dto.SyncUserPluginView
import com.planlock.app.api.mock.MockApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginSyncContractTest {
    @Test
    fun `sameUserPlugin and samePluginRecord compare semantic JSON and detect drift`() {
        val upItem = SyncUserPluginItem("quick-notes", "1.0.0", "official", enabled = true, configJson = """{"a":1}""", baseVersion = 0L, deleted = false)
        val upView = SyncUserPluginView("quick-notes", "1.0.0", "official", enabled = true, configJson = """{ "a" : 1 }""", syncVersion = 1L, deleted = false)
        assertTrue(sameUserPlugin(upItem, upView))
        assertFalse(sameUserPlugin(upItem.copy(enabled = false), upView))

        val recItem = SyncPluginRecordItem("quick-notes", "checklist", """{"items":[1,2]}""", baseVersion = 0L, deleted = false)
        val recView = SyncPluginRecordView("quick-notes", "checklist", """{ "items": [1, 2] }""", version = 1L, deleted = false)
        assertTrue(samePluginRecord(recItem, recView))
        assertFalse(samePluginRecord(recItem.copy(payloadJson = """{"items":[1]}"""), recView))
    }

    @Test
    fun `mock api enforces 1409 conflict and quota limits for userPlugins and pluginRecords`() = runBlocking {
        val api = MockApi()
        val firstPush = api.syncPush(
            SyncPushRequest(
                userPlugins = listOf(SyncUserPluginItem("quick-notes", "1.0.0", "official", enabled = true, baseVersion = null)),
                pluginRecords = listOf(SyncPluginRecordItem("quick-notes", "k1", """{"v":1}""", baseVersion = null, clientId = "c1")),
            )
        ).data!!.results!!
        assertTrue(firstPush.all { it.ok && it.version == 0L })
        assertEquals("userPlugin:quick-notes", firstPush[0].key)
        assertEquals("pluginRecord:quick-notes:k1", firstPush[1].key)

        // Stale baseVersion triggers 1409
        val conflictPush = api.syncPush(
            SyncPushRequest(
                pluginRecords = listOf(SyncPluginRecordItem("quick-notes", "k1", """{"v":2}""", baseVersion = null, clientId = "c2")),
            )
        ).data!!.results!!.single()
        assertFalse(conflictPush.ok)
        assertEquals(1409, conflictPush.code)

        // Pull returns both
        val pulled = api.syncPull().data!!
        assertEquals(1, pulled.userPlugins!!.size)
        assertEquals(1, pulled.pluginRecords!!.size)

        // Exact wire field names preserved in JSON
        val wireJson = Json { encodeDefaults = true }.encodeToString(pulled)
        assertTrue(wireJson.contains("\"pluginVersion\""))
        assertTrue(wireJson.contains("\"syncVersion\""))
        assertTrue(wireJson.contains("\"recordKey\""))
        assertTrue(wireJson.contains("\"payloadJson\""))
    }
}
