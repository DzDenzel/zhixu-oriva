package com.oriva.app.record

import com.oriva.app.api.AuthSession
import com.oriva.app.api.AuthState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ExecutionHistoryScopeTest {
    @Test fun newLoginWritesOnlyToCurrentScopeAndRetainsOtherPartitions() {
        val state = AuthState(AuthSession(userId = 22), dataOwner = 11, instanceId = "new", dataOwnerInstance = "old")
        assertFalse(state.ownershipMismatch)
        assertEquals("quarantine:unverified:new\n22", ownedHistoryScope(state, "new"))
        val verified = state.copy(namespaceId = "ns-new", identityVerified = true)
        assertEquals("ns-new\n22", ownedHistoryScope(verified, "new"))
        assertNotEquals(historyScopeKey("old", 11), ownedHistoryScope(verified, "new"))
    }
    @Test fun neverConnectedHistoryUsesUnownedLocalScopeUntilRegistration() {
        assertEquals("local\nlocal", ownedHistoryScope(AuthState(), null))
        assertEquals("local\nlocal", ownedHistoryScope(AuthState(instanceId = "backend"), "backend"))
        assertEquals("local\nlocal", visibleHistoryScope(AuthState(instanceId = "backend"), "backend"))
        assertEquals(
            "ns-backend\n1",
            ownedHistoryScope(AuthState(AuthSession(userId = 1), dataOwner = 1, dataOwnerInstance = "ns-backend", namespaceId = "ns-backend", identityVerified = true), "backend"),
        )
    }

    @Test fun historyCursorSamplesScopeOnceInsideScopedTransaction() = runBlocking {
        var currentScope = "ns-a\n10"
        var txDepth = 0
        var txEntered = 0
        var scopeReads = 0
        val cursor = ExecutionHistoryStore.sampleHistoryCursor(
            scopedTransaction = { block ->
                txEntered++
                txDepth++
                try { block() } finally { txDepth-- }
            },
            dataScope = {
                assertEquals(1, txDepth)
                scopeReads++
                currentScope
            },
            loadCursor = { queriedScope ->
                assertEquals("ns-a\n10", queriedScope)
                // Simulate concurrent scope switch mid-query; returned default cursor MUST use sampled scope!
                currentScope = "ns-b\n20"
                null
            },
        )
        assertEquals(1, txEntered)
        assertEquals(1, scopeReads)
        assertEquals("ns-a\n10", cursor.scope)
    }
}
