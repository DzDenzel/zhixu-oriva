package com.planlock.app.record.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import kotlinx.serialization.Serializable

/**
 * 插件通用键值存储快照（Room v13，遵循 dataScope 与 pluginId 双重隔离）。
 */
@Entity(tableName = "plugin_records", primaryKeys = ["scope", "pluginId", "recordKey"])
@Serializable
data class PluginRecordEntity(
    val pluginId: String,
    val recordKey: String,
    val payloadJson: String,
    val version: Long = 0L,
    val deleted: Boolean = false,
    val clientId: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    @ColumnInfo(defaultValue = "0") val synced: Boolean = false,
    @ColumnInfo(defaultValue = "''") val scope: String = "local\nlocal",
)
