package com.oriva.app.record

import androidx.room.migration.AutoMigrationSpec
import androidx.sqlite.db.SupportSQLiteDatabase
import com.oriva.app.api.BuiltInPluginSigners

/** Only immutable built-in trust anchors establish historical authorization. */
class PluginSignerMigration : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        for ((sourceId, signer) in BuiltInPluginSigners.bySource) {
            db.execSQL("UPDATE user_plugins SET signerSha256 = ? WHERE sourceId = ?", arrayOf(signer, sourceId))
        }
    }
}
