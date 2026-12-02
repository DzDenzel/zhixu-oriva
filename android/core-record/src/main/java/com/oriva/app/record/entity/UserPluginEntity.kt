package com.oriva.app.record.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import kotlinx.serialization.Serializable

/**
 * 已安装/同步插件清单快照（Room v13，遵循 dataScope 作用域隔离）。
 */
@Entity(tableName = "user_plugins", primaryKeys = ["scope", "pluginId"])
@Serializable
data class UserPluginEntity(
    val pluginId: String,
    val pluginVersion: String,
    val sourceId: String,
    val enabled: Boolean = true,
    val configJson: String? = null,
    val syncVersion: Long = 0L,
    val deleted: Boolean = false,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    @ColumnInfo(defaultValue = "0") val synced: Boolean = false,
    @ColumnInfo(defaultValue = "''") val scope: String = "local\nlocal",
    val signerSha256: String? = null,
    @ColumnInfo(defaultValue = "0") val cloudUpdateNeedsApproval: Boolean = false,
)
