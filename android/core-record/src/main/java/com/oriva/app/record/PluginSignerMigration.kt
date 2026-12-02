package com.oriva.app.record

import androidx.room.migration.AutoMigrationSpec
import androidx.sqlite.db.SupportSQLiteDatabase

/** Only immutable built-in trust anchors establish historical authorization. */
class PluginSignerMigration : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        for ((sourceId, signer) in legacyBuiltInPluginSigners) {
            db.execSQL("UPDATE user_plugins SET signerSha256 = ? WHERE sourceId = ?", arrayOf(signer, sourceId))
        }
    }
}

internal val legacyBuiltInPluginSigners = mapOf(
    "official" to "C5:9E:81:65:8F:31:08:29:B4:23:BE:24:2D:C3:28:B3:76:CB:CE:1B:C6:1C:1F:F2:31:31:61:12:41:2B:8C:44",
    "third-party" to "71:DC:CF:31:C4:2D:EE:68:04:AA:18:20:0C:5B:E1:E3:7B:07:7C:59:9E:54:92:5F:DE:C9:21:F1:6E:4B:EF:67",
    "oriva-community-examples" to "92:70:60:2B:17:33:20:CE:46:AD:93:06:EE:F9:63:CB:C0:47:32:6C:77:9D:8D:95:93:36:FE:BB:A6:D3:2E:C1",
)
