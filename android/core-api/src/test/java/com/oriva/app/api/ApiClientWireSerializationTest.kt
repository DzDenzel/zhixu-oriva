package com.oriva.app.api

import com.oriva.app.api.dto.ScheduleUpsertRequest
import com.oriva.app.api.dto.SyncPushRequest
import com.oriva.app.api.dto.SyncUserPluginItem
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiClientWireSerializationTest {

    @Test
    fun `wireJson encodes boolean defaults and omits nulls on SyncPushRequest`() {
        val payload = SyncPushRequest(
            userPlugins = listOf(
                SyncUserPluginItem(
                    pluginId = "quick-notes",
                    pluginVersion = "0.1.0",
                    sourceId = "official",
                    enabled = true,
                    baseVersion = 2L,
                    deleted = false,
                ),
            ),
        )

        val encoded = ApiClient.wireJson.encodeToString(payload)
        val root = Json.parseToJsonElement(encoded).jsonObject
        assertFalse(root.containsKey("plans"))
        assertFalse(root.containsKey("journals"))
        assertFalse(root.containsKey("pluginRecords"))

        val plugin = root.getValue("userPlugins").jsonArray.single().jsonObject
        assertTrue(plugin.containsKey("enabled"))
        assertEquals(true, plugin.getValue("enabled").jsonPrimitive.booleanOrNull)
        assertTrue(plugin.containsKey("deleted"))
        assertEquals(false, plugin.getValue("deleted").jsonPrimitive.booleanOrNull)
        assertFalse(plugin.containsKey("configJson"))
    }

    @Test
    fun `wireJson encodes allDay default on ScheduleUpsertRequest while omitting nulls`() {
        val request = ScheduleUpsertRequest(
            title = "晚间复盘",
            startDate = "2026-12-03",
            endDate = "2026-12-03",
            allDay = false,
        )

        val encoded = ApiClient.wireJson.encodeToString(request)
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertTrue(obj.containsKey("allDay"))
        assertEquals(false, obj.getValue("allDay").jsonPrimitive.booleanOrNull)
        assertFalse(obj.containsKey("startTime"))
        assertFalse(obj.containsKey("location"))
    }
}
