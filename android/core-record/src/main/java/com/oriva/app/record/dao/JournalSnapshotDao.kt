package com.oriva.app.record.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import com.oriva.app.record.entity.JournalSnapshotEntity

@Dao
interface JournalSnapshotDao {
    @Upsert
    suspend fun upsertAll(items: List<JournalSnapshotEntity>)

    @Query("SELECT * FROM journal_snapshot WHERE scope = :scope AND status = 1 AND deletedAt IS NULL ORDER BY entryDate DESC, id DESC")
    suspend fun active(scope: String): List<JournalSnapshotEntity>

    @Query("SELECT * FROM journal_snapshot WHERE scope = :scope AND status = 0 AND deletedAt IS NOT NULL ORDER BY deletedAt DESC, id DESC")
    suspend fun deleted(scope: String): List<JournalSnapshotEntity> = emptyList()

    @Query("SELECT * FROM journal_snapshot WHERE scope = :scope ORDER BY entryDate DESC, id DESC")
    suspend fun all(scope: String): List<JournalSnapshotEntity>

    @Query("SELECT * FROM journal_snapshot WHERE scope = :scope AND id = :id")
    suspend fun byId(scope: String, id: Long): JournalSnapshotEntity?

    @Query("SELECT * FROM journal_snapshot WHERE scope = :scope AND id = :id AND status = 1 AND deletedAt IS NULL")
    suspend fun activeById(scope: String, id: Long): JournalSnapshotEntity? =
        byId(scope, id)?.takeIf { it.status == 1 && it.deletedAt == null }

    @Query("DELETE FROM journal_snapshot WHERE scope = :scope AND id = :id")
    suspend fun delete(scope: String, id: Long)

    @Query("UPDATE journal_snapshot SET id = :serverId WHERE scope = :scope AND id = :localId")
    suspend fun replaceId(scope: String, localId: Long, serverId: Long)
}
