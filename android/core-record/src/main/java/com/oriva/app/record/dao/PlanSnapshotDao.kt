package com.oriva.app.record.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import com.oriva.app.record.entity.PlanSnapshotEntity

@Dao
interface PlanSnapshotDao {

    @Upsert
    suspend fun upsertAll(plans: List<PlanSnapshotEntity>)

    @Query("SELECT * FROM plan_snapshot WHERE scope = :scope AND deletedAt IS NULL")
    suspend fun all(scope: String): List<PlanSnapshotEntity>

    @Query("SELECT * FROM plan_snapshot WHERE scope = :scope")
    suspend fun allIncludingDeleted(scope: String): List<PlanSnapshotEntity> = all(scope)

    @Query("SELECT * FROM plan_snapshot WHERE scope = :scope AND deletedAt IS NOT NULL ORDER BY deletedAt DESC, id DESC")
    suspend fun deleted(scope: String): List<PlanSnapshotEntity> = emptyList()

    @Query("DELETE FROM plan_snapshot WHERE scope = :scope")
    suspend fun clear(scope: String)

    @Query("UPDATE plan_snapshot SET id = :newId WHERE scope = :scope AND id = :oldId")
    suspend fun replaceId(scope: String, oldId: Long, newId: Long)

    @Query("UPDATE plan_snapshot SET version = :version WHERE scope = :scope AND id = :id AND COALESCE(version, 0) <= :version")
    suspend fun updateVersion(scope: String, id: Long, version: Long)

    @Query("SELECT * FROM plan_snapshot WHERE scope = :scope AND id = :id AND deletedAt IS NULL")
    suspend fun byId(scope: String, id: Long): PlanSnapshotEntity?

    @Query("SELECT * FROM plan_snapshot WHERE scope = :scope AND id = :id")
    suspend fun byIdIncludingDeleted(scope: String, id: Long): PlanSnapshotEntity? = byId(scope, id)

    @Query("DELETE FROM plan_snapshot WHERE scope = :scope AND id = :id")
    suspend fun delete(scope: String, id: Long)
}
