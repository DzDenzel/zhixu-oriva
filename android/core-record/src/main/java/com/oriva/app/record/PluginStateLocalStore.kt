package com.oriva.app.record

import com.oriva.app.api.BuiltInPluginSigners
import com.oriva.app.api.dto.SyncPluginRecordItem
import com.oriva.app.api.dto.SyncPluginRecordView
import com.oriva.app.api.dto.SyncUserPluginItem
import com.oriva.app.api.dto.SyncUserPluginView
import com.oriva.app.record.entity.PendingRecordEntity
import com.oriva.app.record.entity.PluginRecordEntity
import com.oriva.app.record.entity.UserPluginEntity
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * Local-first store for `user_plugins`, `plugin_records`, JSON validation, and tombstone protection.
 */
internal class PluginStateLocalStore(private val runner: RecordScopeRunner) {
    private val userPluginDao get() = runner.userPluginDao
    private val pluginRecordDao get() = runner.pluginRecordDao
    private val pendingDao get() = runner.pendingDao

    suspend fun userPlugins(): List<UserPluginEntity> = runner.scopedTransaction { userPluginDao.active() }

    suspend fun allUserPlugins(): List<UserPluginEntity> = runner.scopedTransaction { userPluginDao.all() }

    suspend fun userPlugin(pluginId: String): UserPluginEntity? = runner.scopedTransaction { userPluginDao.byPluginId(pluginId) }

    suspend fun effectiveUserPlugins(): List<UserPluginEntity> = runner.scopedTransaction { userPluginDao.all() }

    suspend fun pendingUserPluginIds(): Set<String> = runner.scopedTransaction {
        pendingUserPluginIdsUnsafe()
    }

    suspend fun effectiveUserPluginsSnapshot(): EffectiveUserPluginsSnapshot =
        withEffectiveUserPluginsSnapshot { it }

    suspend fun <T> withEffectiveUserPluginsSnapshot(project: (EffectiveUserPluginsSnapshot) -> T): T = runner.scopedTransaction {
        project(EffectiveUserPluginsSnapshot(runner.dataScope(), userPluginDao.all(), pendingUserPluginIdsUnsafe()))
    }

    private suspend fun pendingUserPluginIdsUnsafe(): Set<String> =
        pendingDao.all()
            .filter { it.type == "user_plugin_upsert" }
            .mapNotNull { row ->
                runCatching { Json.decodeFromString<UserPluginPendingUpsert>(row.payload.orEmpty()).item.pluginId }.getOrNull()
            }
            .toSet()

    suspend fun saveUserPlugin(
        pluginId: String,
        pluginVersion: String,
        sourceId: String,
        enabled: Boolean,
        configJson: String? = null,
        deleted: Boolean = false,
        preserveConfigWhenNull: Boolean = true,
        signerSha256: String? = null,
    ) {
        runner.scopedTransaction {
            saveUserPluginInTransaction(
                pluginId = pluginId,
                pluginVersion = pluginVersion,
                sourceId = sourceId,
                enabled = enabled,
                configJson = configJson,
                deleted = deleted,
                preserveConfigWhenNull = preserveConfigWhenNull,
                signerSha256 = signerSha256,
                expectedCloudApproval = null,
            )
        }
    }

    suspend fun saveApprovedUserPluginChange(
        pluginId: String,
        pluginVersion: String,
        sourceId: String,
        enabled: Boolean,
        configJson: String? = null,
        deleted: Boolean = false,
        preserveConfigWhenNull: Boolean = false,
        signerSha256: String? = null,
        expectedCloudApproval: RecordStore.CloudPluginApprovalExpectation,
    ): Boolean = runner.scopedTransaction {
        saveUserPluginInTransaction(
            pluginId = pluginId,
            pluginVersion = pluginVersion,
            sourceId = sourceId,
            enabled = enabled,
            configJson = configJson,
            deleted = deleted,
            preserveConfigWhenNull = preserveConfigWhenNull,
            signerSha256 = signerSha256,
            expectedCloudApproval = expectedCloudApproval,
        )
    }

    private suspend fun saveUserPluginInTransaction(
        pluginId: String,
        pluginVersion: String,
        sourceId: String,
        enabled: Boolean,
        configJson: String?,
        deleted: Boolean,
        preserveConfigWhenNull: Boolean,
        signerSha256: String?,
        expectedCloudApproval: RecordStore.CloudPluginApprovalExpectation?,
    ): Boolean {
        require(pluginId.isNotBlank() && pluginId.length <= 128) { "插件标识无效" }
        require(pluginVersion.isNotBlank() && pluginVersion.length <= 64) { "插件版本无效" }
        require(sourceId.isNotBlank() && sourceId.length <= 64) { "插件来源无效" }
        val existing = userPluginDao.byPluginId(pluginId)
        if (expectedCloudApproval != null) {
            if (existing == null || existing.deleted || !existing.cloudUpdateNeedsApproval) return false
            if (existing.sourceId != expectedCloudApproval.sourceId ||
                existing.pluginVersion != expectedCloudApproval.pluginVersion ||
                existing.signerSha256 != expectedCloudApproval.signerSha256 ||
                existing.syncVersion != expectedCloudApproval.syncVersion
            ) {
                return false
            }
        }
        val signer = signerSha256 ?: existing?.takeIf { it.sourceId == sourceId }?.signerSha256
            ?: BuiltInPluginSigners.bySource[sourceId]
        require(signer == null || signer.matches(Regex("(?:[0-9A-F]{2}:){31}[0-9A-F]{2}")))
        if (!deleted && existing != null && !existing.deleted && existing.sourceId == sourceId &&
            existing.signerSha256 != null) {
            check(signer == existing.signerSha256) { "Existing plugin signer authorization cannot be replaced" }
        }
        val effectiveConfigJson = when {
            deleted -> null
            configJson != null -> configJson
            preserveConfigWhenNull -> existing?.takeIf {
                !it.deleted && it.sourceId == sourceId && it.pluginVersion == pluginVersion &&
                    it.signerSha256 != null && it.signerSha256 == signer
            }?.configJson
            else -> null
        }
        effectiveConfigJson?.let { validatePluginJson(it, "插件配置") }
        val pendingRows = pendingDao.all().filter {
            it.type == "user_plugin_upsert" && Json.decodeFromString<UserPluginPendingUpsert>(it.payload.orEmpty()).item.pluginId == pluginId
        }
        // An unsynced create may already be on the wire. Preserve its successor tombstone.
        if (deleted && existing == null && pendingRows.isEmpty()) return false
        val synced = existing?.synced == true
        val baseVersion = if (synced) existing?.syncVersion else null
        userPluginDao.upsertAll(
            listOf(
                UserPluginEntity(
                    pluginId = pluginId,
                    pluginVersion = pluginVersion,
                    sourceId = sourceId,
                    enabled = enabled,
                    configJson = effectiveConfigJson,
                    syncVersion = existing?.syncVersion ?: 0L,
                    deleted = deleted,
                    createdAt = existing?.createdAt,
                    updatedAt = existing?.updatedAt,
                    synced = synced,
                    scope = runner.dataScope(),
                    signerSha256 = signer.takeUnless { deleted },
                )
            )
        )
        val syncItem = SyncUserPluginItem(
            pluginId = pluginId,
            pluginVersion = pluginVersion,
            sourceId = sourceId,
            enabled = enabled,
            configJson = effectiveConfigJson.takeUnless { deleted },
            baseVersion = baseVersion,
            deleted = deleted,
        )
        val latest = pendingRows.lastOrNull()
        if (latest != null) {
            if (pendingRows.size > 1) pendingDao.delete(pendingRows.dropLast(1).map { it.id })
            val prevQueued = Json.decodeFromString<UserPluginPendingUpsert>(latest.payload.orEmpty())
            val mergedItem = syncItem.copy(baseVersion = prevQueued.item.baseVersion ?: baseVersion)
            val nextSeq = prevQueued.mutationSeq + 1L
            pendingDao.update(latest.copy(payload = Json.encodeToString(UserPluginPendingUpsert(mergedItem, mutationSeq = nextSeq))))
        } else {
            pendingDao.insert(
                PendingRecordEntity(
                    type = "user_plugin_upsert",
                    planId = null,
                    clientId = "user-plugin-${UUID.randomUUID()}",
                    payload = Json.encodeToString(UserPluginPendingUpsert(syncItem, mutationSeq = 1L)),
                )
            )
        }
        return true
    }

    suspend fun acknowledgeUserPlugin(sent: PendingRecordEntity, version: Long?) = runner.scopedTransaction {
        check(sent.scope == runner.dataScope()) { "上传身份已变化" }
        require(version == null || version >= 0)
        val sentQueued = Json.decodeFromString<UserPluginPendingUpsert>(sent.payload.orEmpty())
        val pluginId = sentQueued.item.pluginId
        val updates = pendingDao.all().filter { it.type == "user_plugin_upsert" }
        var sentIsCurrent = false
        for (row in updates) {
            val live = Json.decodeFromString<UserPluginPendingUpsert>(row.payload.orEmpty())
            if (live.item.pluginId != pluginId) continue
            if (row.id == sent.id && live.mutationSeq == sentQueued.mutationSeq) {
                pendingDao.delete(listOf(row.id))
                sentIsCurrent = true
            } else {
                pendingDao.update(row.copy(payload = Json.encodeToString(live.copy(item = live.item.copy(baseVersion = version)))))
            }
        }
        val current = userPluginDao.byPluginId(pluginId)
        if (current != null) {
            if (sentIsCurrent && version == null && current.deleted) {
                userPluginDao.delete(pluginId)
            } else {
                userPluginDao.upsertAll(listOf(current.copy(syncVersion = version ?: 0L, synced = version != null)))
            }
        }
    }

    suspend fun rebaseUserPluginPending(sent: PendingRecordEntity, remote: SyncUserPluginView?) = runner.scopedTransaction {
        check(sent.scope == runner.dataScope()) { "上传身份已变化" }
        val queued = Json.decodeFromString<UserPluginPendingUpsert>(sent.payload.orEmpty())
        val pluginId = queued.item.pluginId
        val nextBase = remote?.syncVersion
        require(nextBase == null || nextBase >= 0)
        userPluginDao.byPluginId(pluginId)?.let { current ->
            userPluginDao.upsertAll(listOf(current.copy(syncVersion = nextBase ?: 0L, synced = remote != null)))
        }
        var newest: PendingRecordEntity? = null
        for (row in pendingDao.all().filter { it.type == "user_plugin_upsert" }) {
            val live = Json.decodeFromString<UserPluginPendingUpsert>(row.payload.orEmpty())
            if (live.item.pluginId != pluginId) continue
            val rebased = row.copy(payload = Json.encodeToString(live.copy(item = live.item.copy(baseVersion = nextBase))))
            pendingDao.update(rebased)
            newest = rebased
        }
        newest
    }

    suspend fun mergeUserPlugins(remote: List<SyncUserPluginView>) {
        val pendingIds = pendingDao.all()
            .filter { it.type == "user_plugin_upsert" }
            .map { Json.decodeFromString<UserPluginPendingUpsert>(it.payload.orEmpty()).item.pluginId }
            .toSet()
        val existing = userPluginDao.all().associateBy { it.pluginId }
        for (row in remote) {
            if (row.pluginId in pendingIds) continue
            val old = existing[row.pluginId]
            if (old?.synced == true && row.syncVersion < old.syncVersion) continue
            val builtInSigner = BuiltInPluginSigners.bySource[row.sourceId]
            val customPinned = old?.takeIf {
                !row.deleted && builtInSigner == null && !it.deleted &&
                    BuiltInPluginSigners.bySource[it.sourceId] == null && it.signerSha256 != null
            }
            val merged = if (customPinned != null) {
                // The wire format has no signer proof. Advance only the cursor used by local writes.
                customPinned.copy(
                    syncVersion = maxOf(customPinned.syncVersion, row.syncVersion),
                    synced = true,
                    cloudUpdateNeedsApproval = customPinned.sourceId != row.sourceId ||
                        customPinned.pluginVersion != row.pluginVersion ||
                        customPinned.enabled != row.enabled ||
                        customPinned.configJson != row.configJson,
                )
            } else {
                val trustedSigner = builtInSigner.takeUnless { row.deleted }
                UserPluginEntity(
                    pluginId = row.pluginId,
                    pluginVersion = row.pluginVersion,
                    sourceId = row.sourceId,
                    enabled = trustedSigner != null && row.enabled,
                    configJson = row.configJson.takeIf { trustedSigner != null },
                    syncVersion = row.syncVersion,
                    deleted = row.deleted,
                    createdAt = row.createdAt,
                    updatedAt = row.updatedAt,
                    synced = true,
                    scope = runner.dataScope(),
                    signerSha256 = trustedSigner,
                    cloudUpdateNeedsApproval = !row.deleted && trustedSigner == null,
                )
            }
            userPluginDao.upsertAll(listOf(merged))
        }
    }

    suspend fun getPluginRecord(pluginId: String, recordKey: String): String? = runner.scopedTransaction {
        validatePluginStorageKey(pluginId, recordKey)
        pluginRecordDao.byKey(pluginId, recordKey)?.takeIf { !it.deleted }?.payloadJson
    }

    suspend fun listPluginRecords(pluginId: String, prefix: String? = null): List<Pair<String, String>> = runner.scopedTransaction {
        require(pluginId.isNotBlank() && pluginId.length <= 128 && pluginId.none { it.isISOControl() }) { "插件标识无效" }
        val p = prefix?.takeIf { it.isNotEmpty() }
        pluginRecordDao.activeForPlugin(pluginId)
            .filter { p == null || it.recordKey.startsWith(p) }
            .map { it.recordKey to it.payloadJson }
    }

    suspend fun setPluginRecord(pluginId: String, recordKey: String, payloadJson: String) = runner.scopedTransaction {
        setPluginRecordSync(pluginId, recordKey, payloadJson)
    }

    fun setPluginRecordWithCommitGate(
        pluginId: String,
        recordKey: String,
        payloadJson: String,
        withCommitLock: (() -> Unit) -> Unit,
        commitGate: () -> Unit,
    ) = runner.scopedTransactionWithCommitGate(withCommitLock, commitGate) {
        setPluginRecordSync(pluginId, recordKey, payloadJson)
    }

    private fun setPluginRecordSync(pluginId: String, recordKey: String, payloadJson: String) {
        validatePluginStorageKey(pluginId, recordKey)
        validatePluginJson(payloadJson, "单条插件数据")
        val scope = runner.dataScope()
        val prDao = runner.database.pluginRecordDao()
        val pDao = runner.database.pendingRecordDao()
        val existing = prDao.byKeySync(scope, pluginId, recordKey)
        if (existing == null || existing.deleted) {
            val activeCount = prDao.countActiveForPluginSync(scope, pluginId)
            require(activeCount < RecordStore.MAX_PLUGIN_RECORDS_PER_PLUGIN) {
                "单插件存储键数量已达上限（200 条）"
            }
        }
        val synced = existing?.synced == true
        val baseVersion = if (synced) existing?.version else null
        val mutationClientId = "prec-${UUID.randomUUID()}"
        val pendingRows = pDao.allSync(scope).filter { row ->
            row.type == "plugin_record_upsert" &&
                Json.decodeFromString<PluginRecordPendingUpsert>(row.payload.orEmpty()).item.let {
                    it.pluginId == pluginId && it.recordKey == recordKey
                }
        }
        prDao.upsertAllSync(
            listOf(
                PluginRecordEntity(
                    pluginId = pluginId,
                    recordKey = recordKey,
                    payloadJson = payloadJson,
                    version = existing?.version ?: 0L,
                    deleted = false,
                    clientId = mutationClientId,
                    createdAt = existing?.createdAt,
                    updatedAt = existing?.updatedAt,
                    synced = synced,
                    scope = scope,
                )
            )
        )
        val syncItem = SyncPluginRecordItem(
            pluginId = pluginId,
            recordKey = recordKey,
            payloadJson = payloadJson,
            baseVersion = baseVersion,
            deleted = false,
            clientId = mutationClientId,
        )
        val latest = pendingRows.lastOrNull()
        if (latest != null) {
            if (pendingRows.size > 1) pDao.deleteSync(scope, pendingRows.dropLast(1).map { it.id })
            val prevQueued = Json.decodeFromString<PluginRecordPendingUpsert>(latest.payload.orEmpty())
            val mergedItem = syncItem.copy(baseVersion = prevQueued.item.baseVersion ?: baseVersion)
            pDao.updateSync(latest.copy(clientId = mutationClientId, payload = Json.encodeToString(PluginRecordPendingUpsert(mergedItem))))
        } else {
            pDao.insertSync(
                PendingRecordEntity(
                    scope = scope,
                    type = "plugin_record_upsert",
                    planId = null,
                    clientId = mutationClientId,
                    payload = Json.encodeToString(PluginRecordPendingUpsert(syncItem)),
                )
            )
        }
    }

    suspend fun removePluginRecord(pluginId: String, recordKey: String) = runner.scopedTransaction {
        removePluginRecordSync(pluginId, recordKey)
    }

    fun removePluginRecordWithCommitGate(
        pluginId: String,
        recordKey: String,
        withCommitLock: (() -> Unit) -> Unit,
        commitGate: () -> Unit,
    ) = runner.scopedTransactionWithCommitGate(withCommitLock, commitGate) {
        removePluginRecordSync(pluginId, recordKey)
    }

    private fun removePluginRecordSync(pluginId: String, recordKey: String) {
        validatePluginStorageKey(pluginId, recordKey)
        val scope = runner.dataScope()
        val prDao = runner.database.pluginRecordDao()
        val pDao = runner.database.pendingRecordDao()
        val existing = prDao.byKeySync(scope, pluginId, recordKey) ?: return
        val pendingRows = pDao.allSync(scope).filter { row ->
            row.type == "plugin_record_upsert" &&
                Json.decodeFromString<PluginRecordPendingUpsert>(row.payload.orEmpty()).item.let {
                    it.pluginId == pluginId && it.recordKey == recordKey
                }
        }
        if (!existing.synced) {
            if (pendingRows.isNotEmpty()) pDao.deleteSync(scope, pendingRows.map { it.id })
            prDao.deleteSync(scope, pluginId, recordKey)
            return
        }
        if (existing.deleted && pendingRows.any { Json.decodeFromString<PluginRecordPendingUpsert>(it.payload.orEmpty()).item.deleted }) {
            return
        }
        val mutationClientId = "prec-del-${UUID.randomUUID()}"
        prDao.upsertAllSync(
            listOf(
                existing.copy(
                    payloadJson = "{}",
                    deleted = true,
                    clientId = mutationClientId,
                )
            )
        )
        val syncItem = SyncPluginRecordItem(
            pluginId = pluginId,
            recordKey = recordKey,
            payloadJson = "{}",
            baseVersion = existing.version,
            deleted = true,
            clientId = mutationClientId,
        )
        val latest = pendingRows.lastOrNull()
        if (latest != null) {
            if (pendingRows.size > 1) pDao.deleteSync(scope, pendingRows.dropLast(1).map { it.id })
            val prevQueued = Json.decodeFromString<PluginRecordPendingUpsert>(latest.payload.orEmpty())
            val mergedItem = syncItem.copy(baseVersion = prevQueued.item.baseVersion ?: existing.version)
            pDao.updateSync(latest.copy(clientId = mutationClientId, payload = Json.encodeToString(PluginRecordPendingUpsert(mergedItem))))
        } else {
            pDao.insertSync(
                PendingRecordEntity(
                    scope = scope,
                    type = "plugin_record_upsert",
                    planId = null,
                    clientId = mutationClientId,
                    payload = Json.encodeToString(PluginRecordPendingUpsert(syncItem)),
                )
            )
        }
    }

    suspend fun acknowledgePluginRecord(sent: PendingRecordEntity, version: Long) = runner.scopedTransaction {
        check(sent.scope == runner.dataScope()) { "上传身份已变化" }
        require(version >= 0)
        val queued = Json.decodeFromString<PluginRecordPendingUpsert>(sent.payload.orEmpty())
        val current = pluginRecordDao.byKey(queued.item.pluginId, queued.item.recordKey)
        if (current != null) {
            pluginRecordDao.upsertAll(listOf(current.copy(version = version, synced = true)))
        }
        pendingDao.delete(listOf(sent.id))
        pendingDao.all().filter { it.type == "plugin_record_upsert" }.forEach { row ->
            val later = Json.decodeFromString<PluginRecordPendingUpsert>(row.payload.orEmpty())
            if (later.item.pluginId == queued.item.pluginId && later.item.recordKey == queued.item.recordKey) {
                pendingDao.update(row.copy(payload = Json.encodeToString(later.copy(item = later.item.copy(baseVersion = version)))))
            }
        }
    }

    suspend fun rebasePluginRecordPending(sent: PendingRecordEntity, remote: SyncPluginRecordView?) = runner.scopedTransaction {
        check(sent.scope == runner.dataScope()) { "上传身份已变化" }
        val queued = Json.decodeFromString<PluginRecordPendingUpsert>(sent.payload.orEmpty())
        val pluginId = queued.item.pluginId
        val recordKey = queued.item.recordKey
        val nextBase = remote?.version
        pluginRecordDao.byKey(pluginId, recordKey)?.let { current ->
            pluginRecordDao.upsertAll(listOf(current.copy(version = nextBase ?: 0L, synced = remote != null)))
        }
        pendingDao.all().filter { it.type == "plugin_record_upsert" }.forEach { row ->
            val item = Json.decodeFromString<PluginRecordPendingUpsert>(row.payload.orEmpty()).item
            if (item.pluginId == pluginId && item.recordKey == recordKey) {
                pendingDao.update(row.copy(payload = Json.encodeToString(PluginRecordPendingUpsert(item.copy(baseVersion = nextBase)))))
            }
        }
    }

    suspend fun mergePluginRecords(remote: List<SyncPluginRecordView>) {
        val pendingKeys = pendingDao.all()
            .filter { it.type == "plugin_record_upsert" }
            .map {
                val item = Json.decodeFromString<PluginRecordPendingUpsert>(it.payload.orEmpty()).item
                item.pluginId to item.recordKey
            }
            .toSet()
        val existing = pluginRecordDao.all().associateBy { it.pluginId to it.recordKey }
        remote.forEach { row ->
            val key = row.pluginId to row.recordKey
            if (key !in pendingKeys) {
                val old = existing[key]
                if (old == null || !old.synced || row.version >= old.version) {
                    pluginRecordDao.upsertAll(
                        listOf(
                            PluginRecordEntity(
                                pluginId = row.pluginId,
                                recordKey = row.recordKey,
                                payloadJson = row.payloadJson,
                                version = row.version,
                                deleted = row.deleted,
                                clientId = row.clientId,
                                createdAt = row.createdAt,
                                updatedAt = row.updatedAt,
                                synced = true,
                                scope = runner.dataScope(),
                            )
                        )
                    )
                }
            }
        }
    }

    private fun validatePluginStorageKey(pluginId: String, recordKey: String) {
        require(pluginId.isNotBlank() && pluginId.length <= 128 && pluginId.none { it.isISOControl() }) { "插件标识无效" }
        require(recordKey.isNotBlank() && recordKey.length <= 128 && recordKey.none { it.isISOControl() }) { "存储键无效" }
    }

    fun validatePluginJson(raw: String, label: String = "单条插件数据") {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "${label}不能为空" }
        require(Charsets.UTF_8.newEncoder().canEncode(raw)) { "${label}包含无效字符（无法 UTF-8 编码）" }
        require(raw.toByteArray(Charsets.UTF_8).size <= RecordStore.MAX_PLUGIN_RECORD_JSON_BYTES) {
            "${label}不得超过 16 KiB"
        }
        val validRoot = trimmed == "true" ||
            trimmed == "false" ||
            trimmed == "null" ||
            STRICT_JSON_NUMBER.matches(trimmed) ||
            trimmed.startsWith("{") ||
            trimmed.startsWith("[") ||
            trimmed.startsWith("\"")
        require(validRoot && runCatching { strictPluginJson.parseToJsonElement(trimmed) }.isSuccess) {
            "${label}必须是合法的单根 JSON"
        }
    }

    private companion object {
        val STRICT_JSON_NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
        val strictPluginJson = Json {
            isLenient = false
            allowSpecialFloatingPointValues = false
        }
    }
}
