package com.oriva.app.api

import android.content.Context
import java.io.File

/**
 * Migrate legacy in-container storage files (`planlock.db`, DataStore, plugin prefs) to `oriva` names before first open.
 */
object LegacyStorageMigration {
    @Volatile
    private var migrated = false

    fun migrateIfNeeded(context: Context) {
        if (migrated) return
        synchronized(this) {
            if (migrated) return
            val app = context.applicationContext
            val dataDir = File(app.applicationInfo.dataDir)
            migrateDirectoryTree(
                dbDir = File(dataDir, "databases"),
                filesDir = app.filesDir,
                sharedPrefsDir = File(dataDir, "shared_prefs"),
            )
            migrated = true
        }
    }

    internal fun migrateDirectoryTree(dbDir: File, filesDir: File, sharedPrefsDir: File) {
        copyIfTargetMissing(File(dbDir, "planlock.db"), File(dbDir, "oriva.db"))
        copyIfTargetMissing(File(dbDir, "planlock.db-wal"), File(dbDir, "oriva.db-wal"))
        copyIfTargetMissing(File(dbDir, "planlock.db-shm"), File(dbDir, "oriva.db-shm"))
        copyIfTargetMissing(File(dbDir, "planlock.db-journal"), File(dbDir, "oriva.db-journal"))

        val dsDir = File(filesDir, "datastore")
        copyIfTargetMissing(File(dsDir, "planlock.preferences_pb"), File(dsDir, "oriva.preferences_pb"))

        copyIfTargetMissing(File(sharedPrefsDir, "planlock_plugins.xml"), File(sharedPrefsDir, "oriva_plugins.xml"))
        copyIfTargetMissing(File(sharedPrefsDir, "planlock_plugin_sources.xml"), File(sharedPrefsDir, "oriva_plugin_sources.xml"))
    }

    private fun copyIfTargetMissing(source: File, target: File) {
        if (!source.isFile || target.exists()) return
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, ".${target.name}.migrate.tmp")
            source.inputStream().use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            if (!target.exists()) {
                tmp.renameTo(target)
            } else {
                tmp.delete()
            }
        }
    }
}
