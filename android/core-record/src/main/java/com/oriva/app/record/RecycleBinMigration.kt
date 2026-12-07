package com.oriva.app.record

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Room v16 -> v17: adds `deletedAt` recycle-bin columns and scope-filtered indices (§3.1.2).
 */
object RecycleBinMigration : Migration(16, 17) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE plan_snapshot ADD COLUMN deletedAt TEXT DEFAULT NULL")
        db.execSQL("ALTER TABLE schedule_snapshot ADD COLUMN deletedAt TEXT DEFAULT NULL")
        db.execSQL("ALTER TABLE journal_snapshot ADD COLUMN deletedAt TEXT DEFAULT NULL")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_plan_snapshot_scope_deletedAt ON plan_snapshot(scope, deletedAt)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_schedule_snapshot_scope_deletedAt ON schedule_snapshot(scope, deletedAt)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_journal_snapshot_scope_status_deletedAt ON journal_snapshot(scope, status, deletedAt)")
    }
}
