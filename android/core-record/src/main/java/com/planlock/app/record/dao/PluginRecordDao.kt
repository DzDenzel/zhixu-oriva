package com.planlock.app.record.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import com.planlock.app.record.entity.PluginRecordEntity

@Dao
interface PluginRecordDao {
    @Upsert
    suspend fun upsertAll(items: List<PluginRecordEntity>)

    @Query("SELECT * FROM plugin_records WHERE scope = :scope ORDER BY pluginId ASC, recordKey ASC")
    suspend fun all(scope: String): List<PluginRecordEntity>

    @Query("SELECT * FROM plugin_records WHERE scope = :scope AND pluginId = :pluginId ORDER BY recordKey ASC")
    suspend fun allForPlugin(scope: String, pluginId: String): List<PluginRecordEntity>

    @Query("SELECT * FROM plugin_records WHERE scope = :scope AND pluginId = :pluginId AND deleted = 0 ORDER BY recordKey ASC")
    suspend fun activeForPlugin(scope: String, pluginId: String): List<PluginRecordEntity>

    @Query("SELECT * FROM plugin_records WHERE scope = :scope AND pluginId = :pluginId AND recordKey = :recordKey")
    suspend fun byKey(scope: String, pluginId: String, recordKey: String): PluginRecordEntity?

    @Query("SELECT COUNT(*) FROM plugin_records WHERE scope = :scope AND pluginId = :pluginId AND deleted = 0")
    suspend fun countActiveForPlugin(scope: String, pluginId: String): Int

    @Query("DELETE FROM plugin_records WHERE scope = :scope AND pluginId = :pluginId AND recordKey = :recordKey")
    suspend fun delete(scope: String, pluginId: String, recordKey: String)

    @Query("DELETE FROM plugin_records WHERE scope = :scope")
    suspend fun deleteScope(scope: String)
}
