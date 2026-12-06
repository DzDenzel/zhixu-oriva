package com.oriva.app.sync

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

internal fun isAllowedGuestMergeOffer(offer: GuestMergeOffer): Boolean {
    if (offer.accountScope.isBlank() || '\n' !in offer.accountScope) return false
    val accountNs = offer.accountScope.substringBefore('\n')
    if (accountNs.isBlank() ||
        accountNs.startsWith("http://") ||
        accountNs.startsWith("https://") ||
        accountNs.startsWith("quarantine:")
    ) {
        return false
    }
    return offer.sourceScopes.all { scope ->
        scope == "local\nlocal" ||
            (scope.startsWith("$accountNs\n") &&
                !scope.startsWith("http://") &&
                !scope.startsWith("https://") &&
                !scope.startsWith("quarantine:") &&
                !scope.contains(":pending\n"))
    }
}

/** Choice/proof durability is separate from the current login; retaining guests retains their proof. */
class GuestMergeJournal(private val preferences: DataStore<Preferences>) {
    private val json = Json { ignoreUnknownKeys = true }
    private fun key(scope: String) = stringPreferencesKey("pending_guest_merge:$scope")
    private fun proofKey(scope: String) = stringPreferencesKey("guest_merge_source_proof:$scope")
    private fun guestProofByIdKey(guestId: Long) = stringPreferencesKey("guest_merge_id_proof:$guestId")
    suspend fun save(offer: GuestMergeOffer) { preferences.edit { it[key(offer.accountScope)] = json.encodeToString(offer) } }
    suspend fun read(scope: String): GuestMergeOffer? {
        val raw = preferences.data.first()[key(scope)] ?: return null
        val parsed = runCatching { json.decodeFromString<GuestMergeOffer>(raw) }.getOrNull()
            ?.takeIf { offer -> offer.accountScope == scope && isAllowedGuestMergeOffer(offer) }
        if (parsed == null) {
            preferences.edit { it.remove(key(scope)) }
            return null
        }
        return parsed
    }
    suspend fun clear(scope: String) { preferences.edit { it.remove(key(scope)) } }
    suspend fun saveProof(scope: String, token: String) { preferences.edit { it[proofKey(scope)] = token } }
    suspend fun proof(scope: String): String? = preferences.data.first()[proofKey(scope)]
    suspend fun saveGuestProof(guestId: Long, token: String) { preferences.edit { it[guestProofByIdKey(guestId)] = token } }
    suspend fun guestProof(guestId: Long): String? = preferences.data.first()[guestProofByIdKey(guestId)]
    suspend fun clearGuestProof(guestId: Long) { preferences.edit { it.remove(guestProofByIdKey(guestId)) } }
}
