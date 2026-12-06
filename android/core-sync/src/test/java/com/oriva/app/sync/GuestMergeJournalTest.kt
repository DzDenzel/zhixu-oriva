package com.oriva.app.sync

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class GuestMergeJournalTest {
    @Test fun pendingChoiceSurvivesRestartAndCannotAppearForAnotherAccount() = runBlocking {
        val disk = object : DataStore<Preferences> {
            override val data = MutableStateFlow<Preferences>(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(data.value).also { data.value = it }
        }
        val offer = GuestMergeOffer(listOf("local\nlocal", "instance\n7"), 7, 3, "instance\n9")
        GuestMergeJournal(disk).save(offer)
        assertEquals(offer, GuestMergeJournal(disk).read("instance\n9"))
        assertNull(GuestMergeJournal(disk).read("instance\n10"))
        GuestMergeJournal(disk).clear("instance\n9")
        assertNull(GuestMergeJournal(disk).read("instance\n9"))
    }

    @Test fun rejectsLegacyUrlAndQuarantineSourceScopesAndDeletesPersistedOffer() = runBlocking {
        val disk = object : DataStore<Preferences> {
            override val data = MutableStateFlow<Preferences>(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(data.value).also { data.value = it }
        }
        val journal = GuestMergeJournal(disk)

        val badUrlOffer = GuestMergeOffer(listOf("local\nlocal", "https://example.com\n7"), 7, 3, "ns:123\n9", "tok-7")
        journal.save(badUrlOffer)
        assertNull(journal.read("ns:123\n9"))
        assertTrue(disk.data.value.asMap().isEmpty())

        val badQuarantineOffer = GuestMergeOffer(listOf("quarantine:pending\n7"), 7, 2, "ns:123\n9", "tok-7")
        journal.save(badQuarantineOffer)
        assertNull(journal.read("ns:123\n9"))
        assertTrue(disk.data.value.asMap().isEmpty())

        val wrongUserSameNsOffer = GuestMergeOffer(listOf("local\nlocal", "ns:123\n999"), 7, 3, "ns:123\n42", "tok-7")
        journal.save(wrongUserSameNsOffer)
        assertNull(journal.read("ns:123\n42"))
        assertTrue(disk.data.value.asMap().isEmpty())

        val validOffer = GuestMergeOffer(listOf("local\nlocal", "ns:123\n7"), 7, 4, "ns:123\n9", "tok-7")
        journal.save(validOffer)
        assertEquals(validOffer, journal.read("ns:123\n9"))

        journal.saveGuestProof("ns:123", 7L, "tok-7")
        assertEquals("tok-7", journal.guestProof("ns:123", 7L))
        assertNull(journal.guestProof("ns:other", 7L))
        journal.clearGuestProof("ns:123", 7L)
        assertNull(journal.guestProof("ns:123", 7L))
    }

    @Test fun concurrentReadCleanupPreservesNewerValidOffer() = runBlocking {
        val k = stringPreferencesKey("pending_guest_merge:ns:123\n9")
        val staleBadOffer = GuestMergeOffer(listOf("https://evil.example\n7"), 7, 1, "ns:123\n9", "stale-tok")
        val freshValidOffer = GuestMergeOffer(listOf("local\nlocal", "ns:123\n7"), 7, 2, "ns:123\n9", "fresh-tok")
        val freshRaw = kotlinx.serialization.json.Json.encodeToString(freshValidOffer)
        var injected = false
        val racingDisk = object : DataStore<Preferences> {
            override val data = MutableStateFlow<Preferences>(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                if (!injected && data.value[k]?.contains("evil.example") == true) {
                    // Simulate another writer persisting freshValidOffer after read() observed staleBadOffer
                    injected = true
                    data.value = data.value.toMutablePreferences().apply { this[k] = freshRaw }
                }
                return transform(data.value).also { data.value = it }
            }
        }
        val journal = GuestMergeJournal(racingDisk)
        journal.save(staleBadOffer)
        assertNull(journal.read("ns:123\n9"))
        assertEquals(freshValidOffer, journal.read("ns:123\n9"))
    }
}
