package com.oriva.plugin

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginStateStoreApprovalTest {
    private val signerOne = "10:BE:EA:48:DF:83:B6:F2:4B:60:04:84:FB:76:B6:11:05:DE:15:16:19:EF:04:14:41:19:7B:D7:0D:BD:B1:B9"
    private val signerTwo = "9E:F2:5D:86:1C:6F:56:A7:3D:49:49:10:66:28:7C:72:CA:8C:01:52:36:20:AC:33:CE:81:C4:5B:24:E4:1D:4B"

    @Test
    fun clearCloudUpdateApprovalRequiresPendingFlagAndExactArtifactIdentity() {
        val store = PluginStateStore(inMemorySharedPreferences())
        val scope = "inst\n10"
        val id = "custom-plugin"
        val identity = PluginArtifactIdentity(id, "custom-s", "1", signerTwo)
        val manifest = PluginManifest(id, "Custom", "1", 3, "main", "custom-s", PluginSourceType.THIRD_PARTY, type = PluginType.JS)

        store.switchScope(scope)
        store.projectAccount(scope, emptyMap())
        store.save(
            InstalledPluginRecord(
                manifest = manifest,
                path = "/tmp/plugin.pljs",
                sha256 = "abc",
                signerFingerprint = signerTwo,
                enabled = true,
                configJson = """{"owner":"B"}""",
                cloudUpdateNeedsApproval = true,
                syncVersion = 7L,
            ),
        )

        assertNull(store.clearCloudUpdateApproval(identity.copy(sourceId = "other-s")))
        assertNull(store.clearCloudUpdateApproval(identity.copy(version = "2")))
        assertNull(store.clearCloudUpdateApproval(identity.copy(signerSha256 = signerOne)))
        assertNull(store.clearCloudUpdateApproval(identity, expectedSyncVersion = 8L))
        assertTrue(checkNotNull(store.record(id)).cloudUpdateNeedsApproval)

        val cleared = store.clearCloudUpdateApproval(identity, expectedSyncVersion = 7L)
        assertNotNull(cleared)
        assertFalse(cleared!!.cloudUpdateNeedsApproval)
        assertEquals("""{"owner":"B"}""", cleared.configJson)
        assertFalse(checkNotNull(store.record(id)).cloudUpdateNeedsApproval)

        // A second concurrent confirmation after approval is already cleared must be rejected.
        assertNull(store.clearCloudUpdateApproval(identity, expectedSyncVersion = 7L))
    }

    @Test
    fun dismissPendingCloudApprovalRejectsDriftedSourceVersionAndClearedOrInstalledStates() {
        val store = PluginStateStore(inMemorySharedPreferences())
        val scope = "inst\n20"
        val id = "cloud-pending"

        store.switchScope(scope)
        store.projectAccount(
            scope,
            mapOf(
                id to PluginAccountState(
                    sourceId = "custom-b",
                    version = "3",
                    enabled = false,
                    configJson = null,
                    deleted = false,
                    signerSha256 = null,
                    cloudUpdateNeedsApproval = true,
                    syncVersion = 5L,
                ),
            ),
        )

        assertFalse(store.dismissPendingCloudApproval(id, expectedSourceId = "custom-a", expectedVersion = "3", expectedSyncVersion = 5L))
        assertFalse(store.dismissPendingCloudApproval(id, expectedSourceId = "custom-b", expectedVersion = "2", expectedSyncVersion = 5L))
        assertFalse(store.dismissPendingCloudApproval(id, expectedSourceId = "custom-b", expectedVersion = "3", expectedSignerSha256 = signerOne, expectedSyncVersion = 5L))
        assertFalse(store.dismissPendingCloudApproval(id, expectedSourceId = "custom-b", expectedVersion = "3", expectedSyncVersion = 4L))
        assertEquals(1, store.snapshot().pendingCloudApprovals.size)

        assertTrue(store.updateAccountState(id, PluginAccountState("custom-b", "3", cloudUpdateNeedsApproval = false, syncVersion = 5L)))
        assertFalse(store.dismissPendingCloudApproval(id, expectedSourceId = "custom-b", expectedVersion = "3", expectedSyncVersion = 5L))

        assertTrue(store.updateAccountState(id, PluginAccountState("custom-b", "3", cloudUpdateNeedsApproval = true, syncVersion = 5L)))
        assertTrue(store.dismissPendingCloudApproval(id, expectedSourceId = "custom-b", expectedVersion = "3", expectedSyncVersion = 5L))
        assertTrue(store.snapshot().pendingCloudApprovals.isEmpty())
        assertNull(store.accountState(id))

        assertTrue(store.syncAccountPlugin(id, PluginAccountState("custom-c", "4", cloudUpdateNeedsApproval = true, syncVersion = 6L)))
        assertEquals("custom-c", store.snapshot().pendingCloudApprovals.single().sourceId)
        assertEquals(6L, store.snapshot().pendingCloudApprovals.single().syncVersion)
    }

    private fun inMemorySharedPreferences(): SharedPreferences {
        val values = linkedMapOf<String, Any?>()
        lateinit var prefs: SharedPreferences
        fun newEditor(): SharedPreferences.Editor {
            val pending = linkedMapOf<String, Any?>()
            val removals = linkedSetOf<String>()
            var clear = false
            fun flush() {
                if (clear) values.clear()
                removals.forEach { values.remove(it) }
                pending.forEach { (k, v) ->
                    if (v == null) values.remove(k) else values[k] = v
                }
            }
            lateinit var editor: SharedPreferences.Editor
            editor = Proxy.newProxyInstance(
                SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "putString", "putBoolean", "putInt", "putLong", "putFloat" -> {
                        pending[args[0] as String] = args[1]
                        editor
                    }
                    "putStringSet" -> {
                        @Suppress("UNCHECKED_CAST")
                        pending[args[0] as String] = (args[1] as Set<String>?)?.toSet()
                        editor
                    }
                    "remove" -> {
                        removals += args[0] as String
                        editor
                    }
                    "clear" -> {
                        clear = true
                        editor
                    }
                    "commit" -> {
                        flush()
                        true
                    }
                    "apply" -> {
                        flush()
                        Unit
                    }
                    else -> error("Unsupported Editor method ${method.name}")
                }
            } as SharedPreferences.Editor
            return editor
        }

        prefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getAll" -> values.toMap()
                "getString" -> values[args[0] as String] as? String ?: args[1] as? String
                "getStringSet" -> {
                    @Suppress("UNCHECKED_CAST")
                    values[args[0] as String] as? Set<String> ?: args[1] as? Set<String>
                }
                "getBoolean" -> values[args[0] as String] as? Boolean ?: args[1] as Boolean
                "getInt" -> values[args[0] as String] as? Int ?: args[1] as Int
                "getLong" -> values[args[0] as String] as? Long ?: args[1] as Long
                "getFloat" -> values[args[0] as String] as? Float ?: args[1] as Float
                "contains" -> values.containsKey(args[0] as String)
                "edit" -> newEditor()
                "registerOnSharedPreferenceChangeListener",
                "unregisterOnSharedPreferenceChangeListener" -> Unit
                else -> error("Unsupported SharedPreferences method ${method.name}")
            }
        } as SharedPreferences
        return prefs
    }
}
