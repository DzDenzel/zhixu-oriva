package com.oriva.app.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LegacyStorageMigrationTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun migratesLegacyDatabaseDataStoreAndPrefsWithoutOverwritingExisting() {
        val root = tempFolder.newFolder("app_data")
        val dbDir = File(root, "databases").apply { mkdirs() }
        val filesDir = File(root, "files").apply { mkdirs() }
        val dsDir = File(filesDir, "datastore").apply { mkdirs() }
        val prefsDir = File(root, "shared_prefs").apply { mkdirs() }

        File(dbDir, "planlock.db").writeText("legacy-db")
        File(dbDir, "planlock.db-wal").writeText("legacy-wal")
        File(dsDir, "planlock.preferences_pb").writeText("legacy-ds")
        File(prefsDir, "planlock_plugins.xml").writeText("<map><string name='p'>v</string></map>")
        File(prefsDir, "oriva_plugin_sources.xml").writeText("existing-new-sources")
        File(prefsDir, "planlock_plugin_sources.xml").writeText("legacy-sources")

        LegacyStorageMigration.migrateDirectoryTree(dbDir, filesDir, prefsDir)

        assertTrue(File(dbDir, "oriva.db").isFile)
        assertEquals("legacy-db", File(dbDir, "oriva.db").readText())
        assertEquals("legacy-wal", File(dbDir, "oriva.db-wal").readText())
        assertEquals("legacy-ds", File(dsDir, "oriva.preferences_pb").readText())
        assertEquals("<map><string name='p'>v</string></map>", File(prefsDir, "oriva_plugins.xml").readText())
        assertEquals("existing-new-sources", File(prefsDir, "oriva_plugin_sources.xml").readText())
    }
}
