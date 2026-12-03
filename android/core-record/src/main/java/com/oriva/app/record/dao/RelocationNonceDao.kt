package com.oriva.app.record.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.oriva.app.record.entity.ConsumedRelocationNonceEntity

@Dao
interface RelocationNonceDao {
    @Query("SELECT EXISTS(SELECT 1 FROM consumed_relocation_nonces WHERE nonce = :nonce)")
    suspend fun isConsumed(nonce: String): Boolean

    @Query("SELECT nonce FROM consumed_relocation_nonces")
    suspend fun allNonces(): List<String>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: ConsumedRelocationNonceEntity)
}
