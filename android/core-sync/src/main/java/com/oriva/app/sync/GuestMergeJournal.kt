package com.oriva.app.sync

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

internal fun isOpaqueNamespaceId(namespaceId: String): Boolean =
    namespaceId.isNotBlank() &&
        '\n' !in namespaceId &&
        !namespaceId.startsWith("http://") &&
        !namespaceId.startsWith("https://") &&
        !namespaceId.startsWith("quarantine:") &&
        !namespaceId.endsWith(":pending")

internal fun isAllowedGuestMergeOffer(offer: GuestMergeOffer): Boolean {
    if (offer.accountScope.isBlank() || '\n' !in offer.accountScope) return false
    val accountNs = offer.accountScope.substringBefore('\n')
    if (!isOpaqueNamespaceId(accountNs)) return false
    return offer.sourceScopes.all { scope ->
        scope == "local\nlocal" ||
            (offer.guestId != null && scope == "$accountNs\n${offer.guestId}")
    }
}

/** Choice/proof durability is separate from the current login; retaining guests retains their proof. */
class GuestMergeJournal(private val preferences: DataStore<Preferences>) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Mutex()
    private fun key(scope: String) = stringPreferencesKey("pending_guest_merge:$scope")
    private fun proofKey(scope: String) = stringPreferencesKey("guest_merge_source_proof:$scope")
    private fun guestProofKey(namespaceId: String, guestId: Long): Preferences.Key<String> {
        require(isOpaqueNamespaceId(namespaceId)) { "Invalid namespaceId for guest proof" }
        return stringPreferencesKey("guest_merge_proof:$namespaceId:$guestId")
    }
    private fun legacyGuestProofByIdKey(guestId: Long) = stringPreferencesKey("guest_merge_id_proof:$guestId")

    suspend fun save(offer: GuestMergeOffer) = lock.withLock {
        preferences.edit { it[key(offer.accountScope)] = json.encodeToString(offer) }
    }

    suspend fun read(scope: String): GuestMergeOffer? = lock.withLock {
        val k = key(scope)
        val prefsSnapshot = preferences.data.first()
        val raw = prefsSnapshot[k] ?: return@withLock null
        val parsed = runCatching { json.decodeFromString<GuestMergeOffer>(raw) }.getOrNull()
            ?.takeIf { offer -> offer.accountScope == scope && isAllowedGuestMergeOffer(offer) }
        if (parsed == null) {
            preferences.edit { prefs -> if (prefs[k] == raw) prefs.remove(k) }
            return@withLock null
        }
        if (parsed.guestToken != null) {
            val accountNs = parsed.accountScope.substringBefore('\n', "")
            val verifiedProof = if (parsed.guestId != null && isOpaqueNamespaceId(accountNs)) {
                prefsSnapshot[guestProofKey(accountNs, parsed.guestId)]
            } else {
                null
            }
            if (verifiedProof == null || parsed.guestToken != verifiedProof) {
                val sanitized = parsed.copy(guestToken = null)
                val sanitizedRaw = json.encodeToString(sanitized)
                preferences.edit { prefs -> if (prefs[k] == raw) prefs[k] = sanitizedRaw }
                return@withLock sanitized
            }
        }
        parsed
    }

    suspend fun clear(scope: String) = lock.withLock {
        preferences.edit { it.remove(key(scope)) }
    }

    suspend fun saveProof(scope: String, token: String) = lock.withLock {
        preferences.edit { it[proofKey(scope)] = token }
    }

    suspend fun proof(scope: String): String? = lock.withLock {
        preferences.data.first()[proofKey(scope)]
    }

    suspend fun clearProof(scope: String) = lock.withLock {
        preferences.edit { it.remove(proofKey(scope)) }
    }

    suspend fun saveGuestProof(namespaceId: String, guestId: Long, token: String) = lock.withLock {
        val k = guestProofKey(namespaceId, guestId)
        preferences.edit { it[k] = token }
    }

    suspend fun guestProof(namespaceId: String, guestId: Long): String? = lock.withLock {
        if (!isOpaqueNamespaceId(namespaceId)) return@withLock null
        preferences.data.first()[guestProofKey(namespaceId, guestId)]
    }

    suspend fun clearGuestProof(namespaceId: String?, guestId: Long) = lock.withLock {
        preferences.edit { prefs ->
            if (namespaceId != null && isOpaqueNamespaceId(namespaceId)) {
                prefs.remove(guestProofKey(namespaceId, guestId))
            }
            prefs.remove(legacyGuestProofByIdKey(guestId))
        }
    }

    suspend fun clearOfferAndProofs(offer: GuestMergeOffer) = lock.withLock {
        val namespaceId = offer.accountScope.substringBefore('\n', "")
        preferences.edit { prefs ->
            prefs.remove(key(offer.accountScope))
            offer.sourceScopes.filter { it != "local\nlocal" }.forEach { src ->
                prefs.remove(proofKey(src))
            }
            offer.guestId?.let { gid ->
                if (isOpaqueNamespaceId(namespaceId)) {
                    prefs.remove(guestProofKey(namespaceId, gid))
                    prefs.remove(proofKey("$namespaceId\n$gid"))
                }
                prefs.remove(legacyGuestProofByIdKey(gid))
            }
        }
    }
}
