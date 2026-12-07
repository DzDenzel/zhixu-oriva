package com.oriva.plugin

import com.oriva.app.api.BuiltInPluginSigners
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginInstallerTest {
    @Test
    fun installAlwaysDownloadsVerifiesThenPersists() {
        val order = mutableListOf<String>()
        val manifest = sampleManifest()
        val officialSigner = BuiltInPluginSigners.bySource.getValue("official")
        val installer = PluginInstaller(
            downloader = PluginDownloader { _, target -> order += "download"; target.writeText("bytes"); 5 },
            verifier = PluginPackageVerifier { _, sourceId -> order += "verify:$sourceId"; VerifiedPluginPackage(manifest, officialSigner, "sha") },
            artifactStore = PluginArtifactStore { _, _ -> order += "store"; File("installed.plp") },
            tempFileFactory = { File.createTempFile("plugin", ".plp") },
        )

        val result = installer.install(PluginCatalogEntry(manifest, "https://repo/plugin.plp", "sha"))

        assertTrue(result is PluginInstallResult.Installed)
        assertEquals(listOf("download", "verify:official", "store"), order)
    }

    @Test
    fun matchingManifestWithAnUnapprovedSignerCannotPersist() {
        val manifest = sampleManifest()
        var persisted = false
        val installer = PluginInstaller(
            downloader = PluginDownloader { _, target -> target.writeText("bytes"); 5 },
            verifier = PluginPackageVerifier { _, _ -> VerifiedPluginPackage(manifest, "other-signer", "sha") },
            artifactStore = PluginArtifactStore { _, _ -> persisted = true; File("installed.plp") },
            tempFileFactory = { File.createTempFile("plugin", ".plp") },
        )

        val result = installer.install(
            PluginCatalogEntry(manifest, "https://repo/plugin.plp", "sha"),
            expectedSignerSha256 = "approved-signer",
        )

        assertTrue(result is PluginInstallResult.Failed)
        assertFalse(persisted)
    }

    @Test
    fun verificationFailureIsVisibleAndNeverPersists() {
        var persisted = false
        val manifest = sampleManifest()
        val installer = PluginInstaller(
            downloader = PluginDownloader { _, target -> target.writeText("broken"); 6 },
            verifier = PluginPackageVerifier { _, _ -> error("signature mismatch") },
            artifactStore = PluginArtifactStore { _, _ -> persisted = true; File("unexpected") },
            tempFileFactory = { File.createTempFile("plugin", ".plp") },
        )

        val result = installer.install(PluginCatalogEntry(manifest, "https://repo/plugin.plp", "sha"))

        assertFalse(persisted)
        assertTrue(result is PluginInstallResult.Failed)
        assertTrue((result as PluginInstallResult.Failed).message.contains("signature"))
    }

    @Test
    fun signedManifestExceedingCatalogApprovedCapabilitiesCannotPersist() {
        var persisted = false
        val catalogManifest = sampleManifest(setOf(PluginCapability.QUERY_TODAY))
        val signedManifest = sampleManifest(setOf(PluginCapability.QUERY_TODAY, PluginCapability.STORAGE))
        val installer = PluginInstaller(
            downloader = PluginDownloader { _, target -> target.writeText("bytes"); 5 },
            verifier = PluginPackageVerifier { _, _ -> VerifiedPluginPackage(signedManifest, "fingerprint", "sha") },
            artifactStore = PluginArtifactStore { _, _ -> persisted = true; File("unexpected") },
            tempFileFactory = { File.createTempFile("plugin", ".plp") },
        )

        val result = installer.install(PluginCatalogEntry(catalogManifest, "https://repo/plugin.plp", "sha"))

        assertFalse(persisted)
        assertTrue(result is PluginInstallResult.Failed)
        assertTrue((result as PluginInstallResult.Failed).message.contains("capabilities"))
    }

    private fun sampleManifest(capabilities: Set<PluginCapability> = emptySet()) = PluginManifest(
        "sample", "Sample", "1", 1, "sample.Entry", "official", PluginSourceType.OFFICIAL, capabilities
    )
}
