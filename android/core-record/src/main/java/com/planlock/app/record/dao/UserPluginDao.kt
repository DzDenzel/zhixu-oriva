package com.planlock.app.record.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import com.planlock.app.record.entity.UserPluginEntity

@Dao
interface UserPluginDao {
    @Upsert
    suspend fun upsertAll(items: List<UserPluginEntity>)

    @Query("SELECT * FROM user_plugins WHERE scope = :scope AND deleted = 0 ORDER BY pluginId ASC")
    suspend fun active(scope: String): List<UserPluginEntity>

    @Query("SELECT * FROM user_plugins WHERE scope = :scope ORDER BY pluginId ASC")
    suspend fun all(scope: String): List<UserPluginEntity>

    @Query("SELECT * FROM user_plugins WHERE scope = :scope AND pluginId = :pluginId")
    suspend fun byPluginId(scope: String, pluginId: String): UserPluginEntity?

    @Query("DELETE FROM user_plugins WHERE scope = :scope AND pluginId = :pluginId")
    suspend fun delete(scope: String, pluginId: String)

    @Query("DELETE FROM user_plugins WHERE scope = :scope")
    suspend fun deleteScope(scope: String)
}
