package com.oriva.plugin

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PluginEntryFactoryTest {
    @get:Rule val temp = TemporaryFolder()

    class Legacy : OrivaPlugin { override fun onDecision(decision: PluginDecision, capabilities: PluginCapabilities) = Unit }
    class Stored(val directory: File) : OrivaPlugin { override fun onDecision(decision: PluginDecision, capabilities: PluginCapabilities) = Unit }
    @Test fun legacyNoArgAndScopedFileConstructorAreBothSupported() {
        val root = File("root")
        assertTrue(instantiatePluginEntry(Legacy::class.java, root) is Legacy)
        assertEquals(root, (instantiatePluginEntry(Stored::class.java, root) as Stored).directory)
    }

    @Test fun scopedPluginStateDirectoryIsolatesAccountsAndNonMatchingSignersWhileSharingUpgrades() {
        val root = temp.newFolder("files")
        val officialV1 = PluginArtifactIdentity(
            "dex-plugin",
            "official",
            "1.0.0",
            "C5:9E:81:65:8F:31:08:29:B4:23:BE:24:2D:C3:28:B3:76:CB:CE:1B:C6:1C:1F:F2:31:31:61:12:41:2B:8C:44",
        )
        val officialV2 = officialV1.copy(version = "2.0.0")
        val customSameId = officialV1.copy(
            sourceId = "custom-s",
            signerSha256 = "9E:F2:5D:86:1C:6F:56:A7:3D:49:49:10:66:28:7C:72:CA:8C:01:52:36:20:AC:33:CE:81:C4:5B:24:E4:1D:4B",
        )

        val accountADir = scopedPluginStateDirectory(root, "inst\n100", officialV1)
        val accountAUpgradeDir = scopedPluginStateDirectory(root, "inst\n100", officialV2)
        val accountBDir = scopedPluginStateDirectory(root, "inst\n200", officialV1)
        val accountACustomDir = scopedPluginStateDirectory(root, "inst\n100", customSameId)

        assertTrue(accountADir.isDirectory)
        assertTrue(accountBDir.isDirectory)
        assertEquals(accountADir.canonicalFile, accountAUpgradeDir.canonicalFile)
        assertNotEquals(accountADir.canonicalFile, accountBDir.canonicalFile)
        assertNotEquals(accountADir.canonicalFile, accountACustomDir.canonicalFile)
        assertTrue(accountADir.path.contains("plugin-state"))
        assertTrue(accountADir.path.contains("account-v1-"))
        assertTrue(accountADir.path.contains("artifact-v1-"))
    }
}
