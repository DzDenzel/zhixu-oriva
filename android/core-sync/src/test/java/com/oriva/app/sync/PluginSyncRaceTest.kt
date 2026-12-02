package com.oriva.app.sync

import com.oriva.app.record.entity.UserPluginEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginSyncRaceTest {
    private fun entity(id: String, enabled: Boolean) = UserPluginEntity(
        pluginId = id,
        pluginVersion = "1.0.0",
        sourceId = "official",
        enabled = enabled,
        configJson = null,
        syncVersion = 1L,
        deleted = false,
        synced = true,
        scope = "inst\n1",
    )

    @Test
    fun `concurrent refresh awaits in-flight plugin enable write before pushing and keeps enabled true`() = runBlocking {
        val queue = UserPluginWriteQueue(this)
        val dbWriteStarted = CompletableDeferred<Unit>()
        val allowDbWriteFinish = CompletableDeferred<Unit>()

        // Local runtime was already switched on immediately on UI; server still holds enabled=false.
        var runtimeEnabled = true
        var localDbEnabled = false
        var pendingUpsert = false
        var serverEnabled = false

        // 1. User toggles plugin ON -> fire-and-forget DB write starts slowly on background dispatcher.
        val writeJob = queue.enqueue {
            dbWriteStarted.complete(Unit)
            allowDbWriteFinish.await()
            localDbEnabled = true
            pendingUpsert = true
        }
        dbWriteStarted.await()

        // 2. User immediately triggers pull-to-refresh before DB write finishes.
        val refreshJob = launch(Dispatchers.Default) {
            queue.awaitIdle()
            val pushSucceeded = if (pendingUpsert) {
                serverEnabled = localDbEnabled
                pendingUpsert = false
                true
            } else {
                true
            }
            val pulled = listOf(entity("quick-notes", enabled = serverEnabled))
            val safe = selectSafePulledUserPlugins(
                pushSucceeded = pushSucceeded,
                hasPulledUserPlugins = true,
                awaitPendingWrites = { queue.awaitIdle() },
                pendingUserPluginIds = { if (pendingUpsert) setOf("quick-notes") else emptySet() },
                effectiveUserPlugins = { pulled },
            )
            safe?.forEach { if (it.pluginId == "quick-notes") runtimeEnabled = it.enabled }
        }

        // Let refresh reach awaitIdle(), then release the in-flight DB write.
        allowDbWriteFinish.complete(Unit)
        writeJob.join()
        refreshJob.join()

        assertTrue(localDbEnabled)
        assertTrue(serverEnabled)
        assertTrue(runtimeEnabled)
    }

    @Test
    fun `rapid enable disable enable writes execute strictly in enqueue order`() = runBlocking {
        val queue = UserPluginWriteQueue(this)
        val firstGate = CompletableDeferred<Unit>()
        val observed = mutableListOf<Boolean>()

        queue.enqueue {
            firstGate.await()
            observed += true
        }
        queue.enqueue {
            observed += false
        }
        queue.enqueue {
            observed += true
        }

        firstGate.complete(Unit)
        queue.awaitIdle()

        assertEquals(listOf(true, false, true), observed)
    }

    @Test
    fun `failed push blocks stale pulled enabled false from overwriting local runtime state`() = runBlocking {
        val queue = UserPluginWriteQueue(this)
        var runtimeEnabled = true

        val safe = selectSafePulledUserPlugins(
            pushSucceeded = false,
            hasPulledUserPlugins = true,
            awaitPendingWrites = { queue.awaitIdle() },
            pendingUserPluginIds = { setOf("quick-notes") },
            effectiveUserPlugins = { listOf(entity("quick-notes", enabled = false)) },
        )

        assertNull(safe)
        safe?.forEach { if (it.pluginId == "quick-notes") runtimeEnabled = it.enabled }
        assertTrue(runtimeEnabled)
    }

    @Test
    fun `pending user plugin upsert excludes only pending plugin from pulled reconciliation`() = runBlocking {
        val queue = UserPluginWriteQueue(this)
        var quickNotesRuntime = true
        var otherRuntime = false

        val safe = selectSafePulledUserPlugins(
            pushSucceeded = true,
            hasPulledUserPlugins = true,
            awaitPendingWrites = { queue.awaitIdle() },
            pendingUserPluginIds = { setOf("quick-notes") },
            effectiveUserPlugins = {
                listOf(
                    entity("quick-notes", enabled = false),
                    entity("other-plugin", enabled = true),
                )
            },
        )

        safe?.forEach {
            when (it.pluginId) {
                "quick-notes" -> quickNotesRuntime = it.enabled
                "other-plugin" -> otherRuntime = it.enabled
            }
        }
        assertTrue(quickNotesRuntime)
        assertTrue(otherRuntime)
    }
}
