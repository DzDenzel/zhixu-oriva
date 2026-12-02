package com.planlock.app.record

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Room v12 -> v13 迁移：新增 user_plugins 与 plugin_records 表，保留既有 11 张表零损失。
 */
object PluginSyncMigration : Migration(12, 13) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `user_plugins` (
                `pluginId` TEXT NOT NULL,
                `pluginVersion` TEXT NOT NULL,
                `sourceId` TEXT NOT NULL,
                `enabled` INTEGER NOT NULL,
                `configJson` TEXT,
                `syncVersion` INTEGER NOT NULL,
                `deleted` INTEGER NOT NULL,
                `createdAt` TEXT,
                `updatedAt` TEXT,
                `synced` INTEGER NOT NULL DEFAULT 0,
                `scope` TEXT NOT NULL DEFAULT '',
                PRIMARY KEY(`scope`, `pluginId`)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `plugin_records` (
                `pluginId` TEXT NOT NULL,
                `recordKey` TEXT NOT NULL,
                `payloadJson` TEXT NOT NULL,
                `version` INTEGER NOT NULL,
                `deleted` INTEGER NOT NULL,
                `clientId` TEXT,
                `createdAt` TEXT,
                `updatedAt` TEXT,
                `synced` INTEGER NOT NULL DEFAULT 0,
                `scope` TEXT NOT NULL DEFAULT '',
                PRIMARY KEY(`scope`, `pluginId`, `recordKey`)
            )
            """.trimIndent()
        )
    }
}
