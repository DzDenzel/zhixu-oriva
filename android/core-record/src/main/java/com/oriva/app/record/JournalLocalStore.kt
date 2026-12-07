package com.oriva.app.record

import com.oriva.app.api.JournalExportItem
import com.oriva.app.api.JournalRules
import com.oriva.app.api.dto.SyncJournalItem
import com.oriva.app.record.entity.JournalSnapshotEntity
import com.oriva.app.record.entity.PendingRecordEntity
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * Local-first storage, queries, outbox intents, and markdown export for REQ-039 journal entries.
 */
internal class JournalLocalStore(
    private val runner: RecordScopeRunner,
    private val pendingById: suspend (Long) -> PendingRecordEntity?,
) {
    private val journalDao get() = runner.journalDao
    private val pendingDao get() = runner.pendingDao

    suspend fun journals(mood: String? = null, query: String? = null): List<JournalSnapshotEntity> {
        val normalizedMood = JournalRules.normalizeMood(mood)
        val needle = query?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
        return journalDao.active()
            .filter { row -> normalizedMood == null || row.mood == normalizedMood }
            .filter { row ->
                if (needle == null) true
                else {
                    val tags = JournalRules.parseTagsJson(row.tagsJson)
                    row.content.lowercase().contains(needle) ||
                        row.mood.orEmpty().lowercase().contains(needle) ||
                        row.entryDate.lowercase().contains(needle) ||
                        tags.any { it.lowercase().contains(needle) }
                }
            }
    }

    suspend fun trashedJournals(): List<JournalSnapshotEntity> = runner.scopedTransaction { journalDao.deleted() }

    suspend fun journal(id: Long): JournalSnapshotEntity? = runner.scopedTransaction {
        journalDao.activeById(runner.resolveJournalId(id))
    }

    suspend fun journalIncludingDeleted(id: Long): JournalSnapshotEntity? = runner.scopedTransaction {
        journalDao.byId(runner.resolveJournalId(id))
    }

    suspend fun saveJournalChange(
        entryDate: String,
        mood: String? = null,
        tags: List<String> = emptyList(),
        content: String,
        id: Long? = null,
        expectedScope: String? = null,
    ): Long = runner.scopedTransaction {
        check(expectedScope == null || expectedScope == runner.dataScope()) { "账号已变化，请重新打开编辑页" }
        require(JournalRules.isValidIsoDate(entryDate)) { "记录日期无效" }
        val cleanMood = JournalRules.normalizeMood(mood)
        val cleanTags = JournalRules.normalizeTags(tags)
        val cleanTagsJson = JournalRules.encodeTagsJson(cleanTags)
        val cleanContent = JournalRules.normalizeContent(content)
        val owner = scopeOwner(runner.dataScope())

        val canonicalId = if (id == null) {
            -(UUID.randomUUID().mostSignificantBits and Long.MAX_VALUE).coerceAtLeast(1L)
        } else {
            runner.resolveJournalId(id)
        }
        val existing = if (id != null) journalDao.byId(canonicalId) else null
        if (id != null) {
            check(existing != null && existing.status == 1) { "日常记录不存在或已删除" }
        }
        val baseVersion = if (canonicalId > 0) {
            runner.rebasedVersion("journal", canonicalId, existing?.version, existing?.version)
        } else {
            null
        }
        val marker = "journal-${UUID.randomUUID()}"
        val previousPending = pendingDao.all().firstOrNull {
            it.type == "journal_upsert" && Json.decodeFromString<JournalPendingUpsert>(it.payload.orEmpty()).localId == canonicalId
        }
        val stableClientId = existing?.clientId
            ?: previousPending?.let { Json.decodeFromString<JournalPendingUpsert>(it.payload.orEmpty()).item.clientId }
            ?: marker

        val entity = JournalSnapshotEntity(
            id = canonicalId,
            userId = owner,
            clientId = stableClientId,
            entryDate = entryDate,
            mood = cleanMood,
            tagsJson = cleanTagsJson,
            content = cleanContent,
            status = 1,
            version = existing?.version ?: 0L,
            createdAt = existing?.createdAt,
            updatedAt = existing?.updatedAt,
            scope = runner.dataScope(),
        )
        journalDao.upsertAll(listOf(entity))
        val syncItem = SyncJournalItem(
            id = canonicalId.takeIf { it > 0 },
            baseVersion = baseVersion,
            clientId = stableClientId,
            entryDate = entryDate,
            mood = cleanMood,
            tags = cleanTags,
            content = cleanContent,
            status = 1,
        )
        pendingDao.insert(
            PendingRecordEntity(
                type = "journal_upsert",
                planId = null,
                clientId = marker,
                payload = Json.encodeToString(JournalPendingUpsert(canonicalId, baseVersion, syncItem)),
            )
        )
        canonicalId
    }

    /** Record pre-flight network attempt before sending a create so a lost response still keeps tombstone intent. */
    suspend fun prepareJournalSend(pendingId: Long): PendingRecordEntity? = runner.scopedTransaction {
        val live = pendingById(pendingId) ?: return@scopedTransaction null
        if (live.type == "journal_upsert") {
            val queued = Json.decodeFromString<JournalPendingUpsert>(live.payload.orEmpty())
            val cid = queued.item.clientId
            if (queued.item.id == null && !cid.isNullOrBlank() && pendingDao.byClientId("journal-attempted:$cid") == null) {
                pendingDao.insert(
                    PendingRecordEntity(
                        type = "journal_attempted",
                        planId = null,
                        clientId = "journal-attempted:$cid",
                        payload = queued.localId.toString(),
                    )
                )
            }
        }
        live
    }

    suspend fun softDeleteJournal(inputId: Long, expectedScope: String? = null) = runner.scopedTransaction {
        check(expectedScope == null || expectedScope == runner.dataScope()) { "账号已变化，请重新打开编辑页" }
        val id = runner.resolveJournalId(inputId)
        val existing = journalDao.byId(id) ?: return@scopedTransaction
        if (existing.status == 0) return@scopedTransaction
        val queuedRows = pendingDao.all().filter {
            it.type == "journal_upsert" && Json.decodeFromString<JournalPendingUpsert>(it.payload.orEmpty()).localId == id
        }
        val stableClientId = existing.clientId
            ?: queuedRows.firstNotNullOfOrNull { Json.decodeFromString<JournalPendingUpsert>(it.payload.orEmpty()).item.clientId }
        val hasIdentity = id > 0 || pendingDao.byClientId("journal-identity-$id") != null
        val hasAttempted = !stableClientId.isNullOrBlank() && pendingDao.byClientId("journal-attempted:$stableClientId") != null
        if (id < 0 && !hasIdentity && !hasAttempted) {
            // Never sent over network: purge draft & queued creates cleanly with zero content upload.
            pendingDao.delete(queuedRows.map { it.id })
            journalDao.delete(id)
            return@scopedTransaction
        }
        val tags = JournalRules.parseTagsJson(existing.tagsJson)
        val nowIso = currentLocalIsoTimestamp()
        journalDao.upsertAll(listOf(existing.copy(status = 0, deletedAt = nowIso)))
        if (id < 0 && !hasIdentity) {
            // Network attempt already occurred: retain durable soft-delete intent so a lost create ACKs cleanly.
            if (queuedRows.isNotEmpty()) {
                queuedRows.forEach { row ->
                    val queued = Json.decodeFromString<JournalPendingUpsert>(row.payload.orEmpty())
                    pendingDao.update(
                        row.copy(
                            payload = Json.encodeToString(
                                queued.copy(item = queued.item.copy(status = 0, operation = "TRASH"))
                            )
                        )
                    )
                }
            } else {
                val clientId = stableClientId ?: "journal-${UUID.randomUUID()}"
                val syncItem = SyncJournalItem(
                    id = null,
                    baseVersion = null,
                    clientId = clientId,
                    entryDate = existing.entryDate,
                    mood = existing.mood,
                    tags = tags,
                    content = existing.content,
                    status = 0,
                    operation = "TRASH",
                )
                pendingDao.insert(
                    PendingRecordEntity(
                        type = "journal_upsert",
                        planId = null,
                        clientId = "journal-delete-${UUID.randomUUID()}",
                        payload = Json.encodeToString(JournalPendingUpsert(id, null, syncItem)),
                    )
                )
            }
            return@scopedTransaction
        }
        val baseVersion = runner.rebasedVersion("journal", id, existing.version, existing.version)
        val marker = "journal-delete-${UUID.randomUUID()}"
        val syncItem = SyncJournalItem(
            id = id,
            baseVersion = baseVersion,
            clientId = stableClientId,
            entryDate = existing.entryDate,
            mood = existing.mood,
            tags = tags,
            content = existing.content,
            status = 0,
            operation = "TRASH",
        )
        pendingDao.insert(
            PendingRecordEntity(
                type = "journal_upsert",
                planId = null,
                clientId = marker,
                payload = Json.encodeToString(JournalPendingUpsert(id, baseVersion, syncItem)),
            )
        )
    }

    suspend fun restoreJournal(inputId: Long, expectedScope: String? = null) = runner.scopedTransaction {
        check(expectedScope == null || expectedScope == runner.dataScope()) { "账号已变化，请重新打开编辑页" }
        val id = runner.resolveJournalId(inputId)
        val existing = journalDao.byId(id) ?: return@scopedTransaction
        if (existing.status == 1 && existing.deletedAt == null) return@scopedTransaction
        check(existing.deletedAt != null) { "该记录已被彻底删除，无法恢复" }
        val restored = existing.copy(status = 1, deletedAt = null)
        journalDao.upsertAll(listOf(restored))
        val tags = JournalRules.parseTagsJson(existing.tagsJson)
        val clientId = existing.clientId ?: "journal-${UUID.randomUUID()}"
        if (id < 0) {
            pendingDao.delete(
                pendingDao.all().filter {
                    it.type == "journal_upsert" && Json.decodeFromString<JournalPendingUpsert>(it.payload.orEmpty()).localId == id
                }.map { it.id }
            )
            val syncItem = SyncJournalItem(
                id = null,
                baseVersion = null,
                clientId = clientId,
                entryDate = existing.entryDate,
                mood = existing.mood,
                tags = tags,
                content = existing.content,
                status = 1,
                operation = "UPSERT",
            )
            pendingDao.insert(
                PendingRecordEntity(
                    type = "journal_upsert",
                    planId = null,
                    clientId = clientId,
                    payload = Json.encodeToString(JournalPendingUpsert(id, null, syncItem)),
                )
            )
        } else {
            val baseVersion = runner.rebasedVersion("journal", id, existing.version, existing.version)
            val syncItem = SyncJournalItem(
                id = id,
                baseVersion = baseVersion,
                clientId = clientId,
                entryDate = existing.entryDate,
                mood = existing.mood,
                tags = tags,
                content = existing.content,
                status = 1,
                operation = "RESTORE",
            )
            pendingDao.insert(
                PendingRecordEntity(
                    type = "journal_upsert",
                    planId = null,
                    clientId = "journal-restore-${UUID.randomUUID()}",
                    payload = Json.encodeToString(JournalPendingUpsert(id, baseVersion, syncItem)),
                )
            )
        }
    }

    suspend fun purgeJournal(inputId: Long, expectedScope: String? = null) = runner.scopedTransaction {
        check(expectedScope == null || expectedScope == runner.dataScope()) { "账号已变化，请重新打开编辑页" }
        val id = runner.resolveJournalId(inputId)
        val existing = journalDao.byId(id)
        val queuedRows = pendingDao.all().filter {
            it.type == "journal_upsert" && Json.decodeFromString<JournalPendingUpsert>(it.payload.orEmpty()).localId == id
        }
        val stableClientId = existing?.clientId
            ?: queuedRows.firstNotNullOfOrNull { Json.decodeFromString<JournalPendingUpsert>(it.payload.orEmpty()).item.clientId }
        pendingDao.delete(queuedRows.map { it.id })
        if (id < 0) {
            journalDao.delete(id)
            stableClientId?.let { pendingDao.deleteByClientId("journal-attempted:$it") }
            return@scopedTransaction
        }
        if (existing != null) {
            journalDao.upsertAll(
                listOf(
                    existing.copy(
                        status = 0,
                        deletedAt = null,
                        mood = null,
                        tagsJson = null,
                        content = "",
                    )
                )
            )
        }
        val baseVersion = existing?.version ?: runner.rebasedVersion("journal", id, null, null) ?: 0L
        val syncItem = SyncJournalItem(
            id = id,
            baseVersion = baseVersion,
            clientId = stableClientId,
            entryDate = existing?.entryDate ?: "1970-01-01",
            mood = null,
            tags = emptyList(),
            content = "",
            status = 0,
            operation = "PURGE",
        )
        pendingDao.insert(
            PendingRecordEntity(
                type = "journal_upsert",
                planId = null,
                clientId = "journal-purge-${UUID.randomUUID()}",
                payload = Json.encodeToString(JournalPendingUpsert(id, baseVersion, syncItem)),
            )
        )
    }

    suspend fun acknowledgeJournal(
        sent: PendingRecordEntity,
        serverId: Long,
        version: Long,
        remoteStatus: Int? = null,
    ) = runner.scopedTransaction {
        check(sent.scope == runner.dataScope()) { "上传身份已变化" }
        require(serverId > 0 && version >= 0)
        val queued = Json.decodeFromString<JournalPendingUpsert>(sent.payload.orEmpty())
        if (queued.localId != serverId) {
            require(queued.localId < 0 && runner.resolveJournalId(queued.localId) in setOf(queued.localId, serverId)) { "Conflicting journal identity" }
            if (pendingDao.countByClientId("journal-identity-${queued.localId}") == 0) {
                pendingDao.insert(
                    PendingRecordEntity(
                        type = "journal_identity",
                        planId = serverId,
                        clientId = "journal-identity-${queued.localId}",
                        payload = queued.localId.toString(),
                    )
                )
            }
        }
        queued.item.clientId?.takeIf { it.isNotBlank() }?.let { cid ->
            pendingDao.deleteByClientId("journal-attempted:$cid")
        }
        runner.recordAcknowledgement("journal", serverId, queued.baseVersion, version)
        val current = journalDao.byId(queued.localId)
        val localIsDeleted = current == null || current.status == 0
        val needsRemoteDelete = localIsDeleted && when (remoteStatus) {
            0 -> false
            null -> queued.item.id == null || queued.item.status != 0
            else -> true
        }
        if (queued.localId != serverId) journalDao.delete(serverId)
        if (current != null) {
            journalDao.delete(queued.localId)
            journalDao.upsertAll(listOf(current.copy(id = serverId, version = version, clientId = current.clientId ?: queued.item.clientId)))
        }
        pendingDao.delete(listOf(sent.id))
        var hasQueuedDelete = false
        pendingDao.all().filter { it.type == "journal_upsert" }.forEach { p ->
            val later = Json.decodeFromString<JournalPendingUpsert>(p.payload.orEmpty())
            if (later.localId == queued.localId || later.localId == serverId) {
                if (later.item.status == 0) hasQueuedDelete = true
                pendingDao.update(
                    p.copy(
                        payload = Json.encodeToString(
                            later.copy(
                                localId = serverId,
                                baseVersion = version,
                                item = later.item.copy(id = serverId, baseVersion = version),
                            )
                        )
                    )
                )
            }
        }
        if (needsRemoteDelete && !hasQueuedDelete) {
            val baseItem = current?.let {
                SyncJournalItem(
                    id = serverId,
                    baseVersion = version,
                    clientId = it.clientId ?: queued.item.clientId,
                    entryDate = it.entryDate,
                    mood = it.mood,
                    tags = JournalRules.parseTagsJson(it.tagsJson),
                    content = it.content,
                    status = 0,
                )
            } ?: queued.item.copy(id = serverId, baseVersion = version, status = 0)
            pendingDao.insert(
                PendingRecordEntity(
                    type = "journal_upsert",
                    planId = null,
                    clientId = "journal-delete-${UUID.randomUUID()}",
                    payload = Json.encodeToString(JournalPendingUpsert(serverId, version, baseItem)),
                )
            )
        }
    }

    suspend fun exportJournalsMarkdown(mood: String? = null, query: String? = null): String = runner.scopedTransaction {
        val items = journals(mood, query).map {
            JournalExportItem(
                id = it.id,
                entryDate = it.entryDate,
                mood = it.mood,
                tags = JournalRules.parseTagsJson(it.tagsJson),
                content = it.content,
            )
        }
        val scopeLabel = if (runner.dataScope() == "local\nlocal") "本地游客模式" else "个人空间"
        JournalRules.exportMarkdown(items, scopeLabel = scopeLabel)
    }
}
