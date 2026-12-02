package com.planlock.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class PluginV3ContractAndStorageTest {
    private val v3ManifestJson = """
        {
          "id": "quick-notes",
          "name": "无闹钟便签与每日轻单",
          "version": "1.0.0",
          "contractVersion": 3,
          "type": "js",
          "entryPoint": "entryPoint",
          "sourceId": "official",
          "sourceType": "OFFICIAL",
          "requiredCapabilities": ["STORAGE", "FEEDBACK"],
          "description": "轻单与便签",
          "contributions": [
            {
              "kind": "Checklist",
              "id": "today-list",
              "slot": "today.section",
              "title": "今日轻单",
              "items": [{"id": "1", "text": "喝水", "checked": false, "actionLabel": "转计划", "actionPayload": "喝水"}],
              "allowAdd": true,
              "toggleEvent": "list.toggle",
              "addEvent": "list.add",
              "deleteEvent": "list.delete",
              "itemActionEvent": "list.toPlan",
              "badge": {"text": "0/1", "tone": "active"}
            },
            {
              "kind": "QuickCapture",
              "id": "ext-capture",
              "slot": "nav.extension",
              "placeholder": "记一条便签…",
              "submitLabel": "记下",
              "submitEvent": "note.add"
            },
            {
              "kind": "NoteCards",
              "id": "ext-notes",
              "slot": "nav.extension",
              "title": "随手便签",
              "notes": [{"id": "n1", "text": "整理书桌", "pinned": true, "meta": "今天", "actionLabel": "转计划", "actionPayload": "整理书桌"}],
              "pinEvent": "note.pin",
              "deleteEvent": "note.delete",
              "itemActionEvent": "note.toPlan"
            },
            {
              "kind": "Badge",
              "id": "ext-badge",
              "slot": "nav.extension",
              "text": "已同步",
              "tone": "neutral"
            },
            {
              "kind": "AssistantTool",
              "id": "note-tool",
              "slot": "assistant.tool",
              "toolName": "quick_note",
              "label": "记便签",
              "description": "记一条随手便签",
              "actionId": "assistant.note",
              "hints": ["记便签：买牛奶", "查看轻单"]
            }
          ]
        }
    """.trimIndent()

    @Test
    fun decodesV3ManifestWithAllNewSlotsShapesAndStorageCapability() {
        val manifest = PluginManifestCodec.decode(v3ManifestJson)
        assertEquals(3, manifest.contractVersion)
        assertTrue(PluginCapability.STORAGE in manifest.requiredCapabilities)
        assertEquals(5, manifest.contributions.size)
        assertEquals(1, manifest.contributions.count { it.slot == PluginSlots.TODAY_SECTION })
        assertEquals(3, manifest.contributions.count { it.slot == PluginSlots.NAV_EXTENSION })
        assertEquals(1, manifest.contributions.count { it.slot == PluginSlots.ASSISTANT_TOOL })
    }

    @Test
    fun rejectsV3SlotsAndShapesOnContractV2() {
        val v2WithToday = """{"id":"bad","name":"Bad","version":"1.0","contractVersion":2,"type":"js","entryPoint":"main","sourceId":"official","sourceType":"OFFICIAL","contributions":[{"kind":"Badge","id":"b","slot":"today.section","text":"hi"}]}"""
        assertThrows(IllegalArgumentException::class.java) { PluginManifestCodec.decode(v2WithToday) }

        val v2WithChecklist = """{"id":"bad2","name":"Bad","version":"1.0","contractVersion":2,"type":"js","entryPoint":"main","sourceId":"official","sourceType":"OFFICIAL","contributions":[{"kind":"Checklist","id":"c","slot":"plan.detail.protection","title":"T","toggleEvent":"t","addEvent":"a"}]}"""
        assertThrows(IllegalArgumentException::class.java) { PluginManifestCodec.decode(v2WithChecklist) }
    }

    @Test
    fun hostStorageEnforcesBoundPluginIdAndNeverAllowsParameterOverride() {
        val backing = linkedMapOf<Pair<String, String>, String>()
        backing["victim" to "secret"] = "\"do-not-leak\""
        val provider = object : PluginStorageProvider {
            override fun get(pluginId: String, key: String): String? = backing[pluginId to key]
            override fun set(pluginId: String, key: String, valueJson: String) {
                if ((pluginId to key) !in backing && backing.keys.count { it.first == pluginId } >= JsPluginBridge.MAX_STORAGE_KEYS) {
                    throw IllegalArgumentException("单插件存储键数量已达上限（200 条）")
                }
                backing[pluginId to key] = valueJson
            }
            override fun remove(pluginId: String, key: String) { backing.remove(pluginId to key) }
            override fun list(pluginId: String, prefix: String?): List<Pair<String, String>> =
                backing.entries.filter { it.key.first == pluginId && (prefix.isNullOrEmpty() || it.key.second.startsWith(prefix)) }
                    .map { it.key.second to it.value }
                    .sortedBy { it.first }
        }

        // Undeclared STORAGE capability is blocked
        val denied = JsPluginBridge(setOf(PluginCapability.QUERY_TODAY), EmptyPluginCapabilities, EmptyPluginQueryProvider, "attacker", provider)
        assertTrue(denied.postMessage("""{"op":"storage.get","args":{"key":"secret"}}""").contains("CAPABILITY_NOT_DECLARED"))

        // Declared STORAGE cannot override pluginId via args
        val bridge = JsPluginBridge(setOf(PluginCapability.STORAGE), EmptyPluginCapabilities, EmptyPluginQueryProvider, "attacker", provider)
        val crossRead = Json.parseToJsonElement(bridge.postMessage("""{"op":"storage.get","args":{"pluginId":"victim","key":"secret"}}""")).jsonObject
        assertEquals("true", crossRead["ok"]!!.jsonPrimitive.content)
        assertEquals("null", crossRead["data"]!!.jsonObject["value"].toString())

        bridge.postMessage("""{"op":"storage.set","args":{"pluginId":"victim","key":"secret","value":"\"own\""}}""")
        assertEquals("\"do-not-leak\"", backing["victim" to "secret"])
        assertEquals("\"own\"", backing["attacker" to "secret"])

        val listed = Json.parseToJsonElement(bridge.postMessage("""{"op":"storage.list","args":{"pluginId":"victim"}}""")).jsonObject
        val items = listed["data"]!!.jsonObject["items"]!!.jsonArray
        assertEquals(1, items.size)
        assertEquals("secret", items[0].jsonObject["key"]!!.jsonPrimitive.content)
        assertEquals("\"own\"", items[0].jsonObject["value"]!!.jsonPrimitive.content)

        // > 16 KiB payload is rejected
        val oversized = "x".repeat(16 * 1024 + 1)
        assertTrue(bridge.postMessage("""{"op":"storage.set","args":{"key":"big","value":"$oversized"}}""").contains("INVALID_REQUEST"))

        // > 200 keys is rejected with QUOTA_EXCEEDED
        repeat(199) { idx ->
            assertTrue(bridge.postMessage("""{"op":"storage.set","args":{"key":"k$idx","value":"1"}}""").contains("\"ok\":true"))
        }
        assertTrue(bridge.postMessage("""{"op":"storage.set","args":{"key":"overflow","value":"1"}}""").contains("QUOTA_EXCEEDED"))
    }

    @Test
    fun v3EventsDispatchWithDraftPlanAndDisappearOnUnload() {
        val manifest = PluginManifestCodec.decode(v3ManifestJson)
        val handler = object : PlanLockPlugin, PluginRichActionHandler {
            override fun onDecision(decision: PluginDecision, capabilities: PluginCapabilities) = Unit
            override fun onActionResult(event: PluginActionEvent): PluginActionResult = when (event.actionId) {
                "note.toPlan" -> PluginActionResult(PluginActionStatus.EXECUTED, "已生成计划草稿", DraftPlanAction(event.payload.orEmpty()))
                "assistant.note" -> PluginActionResult(PluginActionStatus.EXECUTED, "已记下：${event.queryText}")
                else -> PluginActionResult(PluginActionStatus.EXECUTED, "ok")
            }
        }
        val loaded = listOf(LoadedPlugin(manifest, handler))

        assertEquals(1, projectContributions(loaded, PluginSlots.TODAY_SECTION).size)
        assertEquals(3, projectContributions(loaded, PluginSlots.NAV_EXTENSION).size)
        assertEquals(1, projectContributions(loaded, PluginSlots.ASSISTANT_TOOL).size)

        val draftResult = dispatchContributionAction(loaded, "quick-notes", PluginActionEvent(actionId = "note.toPlan", itemId = "n1", payload = "整理书桌"))
        assertEquals(PluginActionStatus.EXECUTED, draftResult.status)
        assertEquals("整理书桌", draftResult.draftPlan?.title)

        val assistantResult = dispatchContributionAction(loaded, "quick-notes", PluginActionEvent(actionId = "assistant.note", kind = "assistant", queryText = "买牛奶"))
        assertEquals(PluginActionStatus.EXECUTED, assistantResult.status)
        assertEquals("已记下：买牛奶", assistantResult.message)

        // Unloading leaves empty slots everywhere
        assertTrue(projectContributions(emptyList(), PluginSlots.TODAY_SECTION).isEmpty())
        assertTrue(projectContributions(emptyList(), PluginSlots.NAV_EXTENSION).isEmpty())
        assertTrue(projectContributions(emptyList(), PluginSlots.ASSISTANT_TOOL).isEmpty())
    }

    @Test
    fun builtInTrustAnchorsAndFallbackCatalogCodecWork() {
        assertTrue("official" in PluginTrustAnchors.fingerprintsBySource)
        assertTrue("third-party" in PluginTrustAnchors.fingerprintsBySource)
        assertTrue("oriva-community-examples" in PluginTrustAnchors.fingerprintsBySource)

        val rawOfficial = """
            {
              "plugins": [
                {
                  "artifact": "plugin-focus-advice-0.1.0.pljs",
                  "id": "focus-advice",
                  "name": "专注建议",
                  "version": "0.1.0",
                  "contractVersion": 2,
                  "entryPoint": "entryPoint",
                  "requiredCapabilities": ["QUERY_TODAY"],
                  "description": "desc"
                }
              ]
            }
        """.trimIndent()
        // Direct decode still requires explicit sourceId/sourceType
        assertThrows(IllegalArgumentException::class.java) { PluginCatalogCodec.decode(rawOfficial) }
        // Fallback decode injects sourceId/sourceType and resolves artifact to ./<artifact>
        val decoded = PluginCatalogCodec.decode(rawOfficial, fallbackSourceId = "official", fallbackSourceType = PluginSourceType.OFFICIAL)
        assertEquals("official", decoded.sourceId)
        assertEquals("./plugin-focus-advice-0.1.0.pljs", decoded.plugins.single().downloadUrl)
        assertEquals(PluginType.JS, decoded.plugins.single().type)
    }

    @Test
    fun storageSetEnforcesStrictSingleRootJsonAndExact16KiBUtf8Boundary() {
        val backing = linkedMapOf<Pair<String, String>, String>()
        val provider = object : PluginStorageProvider {
            override fun get(pluginId: String, key: String): String? = backing[pluginId to key]
            override fun set(pluginId: String, key: String, valueJson: String) { backing[pluginId to key] = valueJson }
            override fun remove(pluginId: String, key: String) { backing.remove(pluginId to key) }
            override fun list(pluginId: String, prefix: String?): List<Pair<String, String>> = emptyList()
        }
        val bridge = JsPluginBridge(setOf(PluginCapability.STORAGE), EmptyPluginCapabilities, EmptyPluginQueryProvider, "quick-notes", provider)

        // Reject bare string, blank, trailing tokens, NaN, and invalid UTF-16 surrogates
        assertTrue(bridge.postMessage("""{"op":"storage.set","args":{"key":"k1","value":"hello"}}""").contains("INVALID_REQUEST"))
        assertTrue(bridge.postMessage("""{"op":"storage.set","args":{"key":"k1","value":""}}""").contains("INVALID_REQUEST"))
        assertTrue(bridge.postMessage("""{"op":"storage.set","args":{"key":"k1","value":"   "}}""").contains("INVALID_REQUEST"))
        assertTrue(bridge.postMessage("""{"op":"storage.set","args":{"key":"k1","value":"{\"a\":1} extra"}}""").contains("INVALID_REQUEST"))
        assertTrue(bridge.postMessage("""{"op":"storage.set","args":{"key":"k1","value":"NaN"}}""").contains("INVALID_REQUEST"))
        assertTrue(bridge.postMessage("""{"op":"storage.set","args":{"key":"k1","value":"\"broken-\uD800\""}}""").contains("INVALID_REQUEST"))
        assertNull(backing["quick-notes" to "k1"])

        // Exact 16384 UTF-8 bytes with multibyte CJK characters:
        // quotes (2) + 5460 * 3 bytes ("中") + 2 bytes ("xx") = 16384 bytes
        val exact16KiB = "\"${"中".repeat(5460)}xx\""
        assertEquals(16 * 1024, exact16KiB.toByteArray(Charsets.UTF_8).size)
        val okReq = Json.parseToJsonElement(
            kotlinx.serialization.json.buildJsonObject {
                put("op", kotlinx.serialization.json.JsonPrimitive("storage.set"))
                put("args", kotlinx.serialization.json.buildJsonObject {
                    put("key", kotlinx.serialization.json.JsonPrimitive("exact"))
                    put("value", kotlinx.serialization.json.JsonPrimitive(exact16KiB))
                })
            }.toString()
        )
        val exactResp = bridge.postMessage(okReq.toString())
        assertTrue(exactResp, exactResp.contains("\"ok\":true"))

        // 16385 UTF-8 bytes fails
        val over16KiB = "\"${"中".repeat(5460)}xxx\""
        assertEquals(16 * 1024 + 1, over16KiB.toByteArray(Charsets.UTF_8).size)
        val overReq = kotlinx.serialization.json.buildJsonObject {
            put("op", kotlinx.serialization.json.JsonPrimitive("storage.set"))
            put("args", kotlinx.serialization.json.buildJsonObject {
                put("key", kotlinx.serialization.json.JsonPrimitive("over"))
                put("value", kotlinx.serialization.json.JsonPrimitive(over16KiB))
            })
        }.toString()
        assertTrue(bridge.postMessage(overReq).contains("INVALID_REQUEST"))
    }

    @Test
    fun jsRuntimeReadsInstallConfigDefaultsAndMergesPerPlanConfiguration() {
        val manifest = PluginManifestCodec.decode(v3ManifestJson)
        val previousReader = PluginHostConfiguration.read
        try {
            PluginHostConfiguration.read = { _, planId ->
                if (planId == 42L) mapOf("mode" to "strict") else emptyMap()
            }
            val runtime = JsPluginRuntime(
                manifest = manifest,
                source = "function entryPoint() {}",
                queries = EmptyPluginQueryProvider,
                installConfigJson = """{"mode":"gentle","dailyGoal":3,"enabled":true}""",
            )
            val parsedConfig = runtime.resolveInstallConfigElement().jsonObject
            assertEquals("gentle", parsedConfig["mode"]!!.jsonPrimitive.content)
            assertEquals("3", parsedConfig["dailyGoal"]!!.jsonPrimitive.content)

            val defaultsOnly = runtime.configuration(planId = 1L)
            assertEquals("gentle", defaultsOnly["mode"]!!.jsonPrimitive.content)
            assertEquals("3", defaultsOnly["dailyGoal"]!!.jsonPrimitive.content)
            assertEquals("true", defaultsOnly["enabled"]!!.jsonPrimitive.content)

            val overridden = runtime.configuration(planId = 42L)
            assertEquals("strict", overridden["mode"]!!.jsonPrimitive.content)
            assertEquals("3", overridden["dailyGoal"]!!.jsonPrimitive.content)
        } finally {
            PluginHostConfiguration.read = previousReader
        }
    }
}
