package com.oriva.app.record.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Tracks consumed instance relocation nonces inside Room so replay protection survives across
 * process restarts and commits atomically with scope migration.
 */
@Entity(tableName = "consumed_relocation_nonces")
data class ConsumedRelocationNonceEntity(
    @PrimaryKey val nonce: String,
    val instanceId: String,
    val consumedAtMs: Long,
)
