package com.oriva.app.record

import androidx.room.migration.AutoMigrationSpec
import androidx.sqlite.db.SupportSQLiteDatabase
import com.oriva.app.api.BuiltInPluginSigners

/** Quarantines v14 non-built-in plugin rows whose config/enabled state may have mixed signers. */
class PluginCloudApprovalMigration : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        val builtInSources = BuiltInPluginSigners.bySource.keys.toList()
        val placeholders = builtInSources.joinToString(", ") { "?" }
        db.execSQL(
            """
            UPDATE user_plugins
            SET enabled = 0,
                configJson = NULL,
                signerSha256 = NULL,
                cloudUpdateNeedsApproval = 1
            WHERE deleted = 0
              AND signerSha256 IS NOT NULL
              AND sourceId NOT IN ($placeholders)
            """.trimIndent(),
            builtInSources.toTypedArray(),
        )
    }
}
