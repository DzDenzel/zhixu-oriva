package com.oriva.app.record.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index

/**
 * 计划快照缓存（含 version 与 recycle-bin deletedAt，用于冲突检测与断网执行）。
 */
@Entity(
    tableName = "plan_snapshot",
    primaryKeys = ["scope", "id"],
    indices = [Index(value = ["scope", "deletedAt"])],
)
@kotlinx.serialization.Serializable
data class PlanSnapshotEntity(
    val id: Long,
    val userId: Long,
    val name: String,
    val type: String,
    val startTime: String?,
    val endTime: String?,
    val repeatRule: String?,
    val color: String?,
    val icon: String?,
    val remindAdvanceMin: Int?,
    val remindMethods: String?,
    val status: Int?,
    val version: Long?,
    val endedOccurrenceDate: String? = null,
    val statusLog: String? = null,
    @ColumnInfo(defaultValue = "''") val scope: String = "local\nlocal",
    val deletedAt: String? = null,
)
