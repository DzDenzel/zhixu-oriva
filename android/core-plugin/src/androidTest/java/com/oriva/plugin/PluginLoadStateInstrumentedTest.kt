package com.oriva.plugin

import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class PluginLoadStateInstrumentedTest {
    private fun activePlatform(context: android.content.Context): PluginPlatform {
        val platform = PluginPlatform.get(context)
        val scope = "plugin-test"
        platform.setActiveScope(scope)
        platform.projectAccount(scope, checkNotNull(platform.accountProjectionEpoch(scope)), emptyMap())
        return platform
    }

    private val officialSigner = PluginTrustAnchors.fingerprintsBySource.getValue("official").single()

    @Test fun disablingWhileLoadIsPendingCannotPublishTheOldFailure() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "com.oriva.core.plugin.test")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val previousQueries = PluginHostQueries.provider
        PluginHostQueries.provider = object : PluginQueryProvider {
            override fun queryPlan(id: Long): String { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)); return "{}" }
            override fun queryToday(date: String) = "{}"
            override fun queryReport(period: String) = "{}"
        }
        val file = java.io.File(context.filesDir, "late-load-fixture.pljs")
        instrumentation.context.assets.open("late-load-fixture.pljs").use { input -> file.outputStream().use { input.copyTo(it) } }
        val platform = activePlatform(context)
        val store = platform.stateStore
        val initial = store.snapshot()
        val id = "late-load-fixture"
        val manifest = PluginManifest(id, "Late load", "1", 2, "main", "official", PluginSourceType.OFFICIAL,
            requiredCapabilities = setOf(PluginCapability.QUERY_PLAN), type = PluginType.JS)
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        try {
            store.save(InstalledPluginRecord(manifest, file.path, hash, officialSigner, enabled = true))
            platform.setGlobalEnabled(true)
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val before = platform.completedLoads.value
            platform.setPluginEnabled(checkNotNull(platform.installedPlugin(id)).identity, false)
            release.countDown()
            withTimeout(5000) { platform.completedLoads.first { it > before } }
            val record = platform.snapshot().installed.first { it.manifest.id == id }
            assertFalse(record.enabled)
            assertNull("A superseded load must not overwrite the disabled record", record.lastError)
        } finally {
            release.countDown(); platform.uninstall(id); platform.setGlobalEnabled(initial.globalEnabled)
            PluginHostQueries.provider = previousQueries
        }
    }
    @Test fun failedBackgroundLoadPublishesItsPersistentFactWithoutPageResume() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.oriva.core.plugin.test")
        val platform = activePlatform(context)
        val store = platform.stateStore
        val initial = store.snapshot()
        val id = "missing-load-fixture"
        val manifest = PluginManifest(id, "Missing", "1", 2, "main", "official", PluginSourceType.OFFICIAL, type = PluginType.JS)
        try {
            store.save(InstalledPluginRecord(manifest, java.io.File(context.filesDir, "does-not-exist.pljs").path, "", officialSigner, enabled = true))
            platform.setGlobalEnabled(true)
            val failed = withTimeout(5000) { platform.snapshots.first { it.installed.any { row -> row.manifest.id == id && row.lastError != null } } }
            assertTrue(failed.installed.first { it.manifest.id == id }.lastError!!.contains("missing", ignoreCase = true))
        } finally {
            store.uninstall(id)
            platform.setGlobalEnabled(initial.globalEnabled)
        }
    }

    @Test fun independentDecisionAndActionDoNotTimeoutWhileWaitingForAnUnneededMonitor() = runBlocking<Unit> {
        val started = CountDownLatch(1)
        val queries = object : PluginQueryProvider {
            override fun queryPlan(id: Long): String { started.countDown(); return "{}" }
            override fun queryToday(date: String) = "{}"
            override fun queryReport(period: String) = "{}"
        }
        val manifest = PluginManifest("concurrent", "Concurrent", "1", 2, "main", "official", PluginSourceType.OFFICIAL,
            requiredCapabilities = setOf(PluginCapability.QUERY_PLAN), type = PluginType.JS)
        val source = """function main(e,h){if(e.kind==='decision'){h.postMessage(JSON.stringify({op:'query.plan',args:{id:1}}));let end=Date.now()+1500;while(Date.now()<end){};return null;}let end=Date.now()+1000;while(Date.now()<end){};return {message:'done'};}"""
        val runtime = JsPluginRuntime(manifest, source, queries)
        val decision = java.util.concurrent.Executors.newSingleThreadExecutor()
        val actions = PluginActionExecutor()
        try {
            val future = decision.submit { runtime.onDecision(PluginDecision(1, "example.app", null, true), EmptyPluginCapabilities) }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val result = actions.execute {
                try { PluginActionResult(PluginActionStatus.EXECUTED, runtime.onAction(PluginActionEvent(1, "run"))) }
                catch (error: Throwable) { failure.set(error); throw error }
            }
            assertEquals("$result; native failure=${failure.get()}", PluginActionStatus.EXECUTED, result.status)
            assertEquals("done", result.message)
            assertFalse(actions.isQuarantined)
            future.get(3, TimeUnit.SECONDS)
        } finally { actions.close(); runtime.close(); decision.shutdownNow() }
    }

    @Test fun remoteEnableInstallAndRepairKeepTheLocalGlobalSwitchOff() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "com.oriva.core.plugin.test")
        val platform = activePlatform(context)
        val store = platform.stateStore
        val initial = platform.snapshot()
        val previousTransport = PluginPublicTransport.get
        val previousQueries = PluginHostQueries.provider
        val queries = java.util.concurrent.atomic.AtomicInteger()
        PluginHostQueries.provider = object : PluginQueryProvider {
            override fun queryPlan(id: Long): String { queries.incrementAndGet(); return "{}" }
            override fun queryToday(date: String) = "{}"
            override fun queryReport(period: String) = "{}"
        }
        val bytes = instrumentation.context.assets.open("late-load-fixture.pljs").use { it.readBytes() }
        val id = "late-load-fixture"
        val manifest = PluginManifest(id, "Late load", "1", 2, "main", "official", PluginSourceType.OFFICIAL,
            requiredCapabilities = setOf(PluginCapability.QUERY_PLAN), type = PluginType.JS)
        val entry = PluginCatalogEntry(manifest, "https://example.com/late.pljs", "")
        PluginPublicTransport.get = { bytes }
        try {
            platform.setGlobalEnabled(false)
            suspend fun assertRemainsOff(before: Long) {
                withTimeout(5000) { platform.completedLoads.first { it > before } }
                assertFalse(platform.snapshot().globalEnabled)
                assertTrue(platform.snapshot().installed.first { it.manifest.id == id }.enabled)
                assertEquals(0, queries.get())
            }
            val beforeInstall = platform.completedLoads.value
            assertTrue(platform.install(entry, enableAfterInstall = true,
                expectedIntentEpoch = platform.intentEpoch(id)) is PluginInstallResult.Installed)
            assertRemainsOff(beforeInstall)
            platform.setPluginEnabled(checkNotNull(platform.installedPlugin(id)).identity, false)
            val beforeEnable = platform.completedLoads.value
            assertTrue(platform.setPluginEnabled(checkNotNull(platform.installedPlugin(id)).identity, true, expectedIntentEpoch = platform.intentEpoch(id)))
            assertRemainsOff(beforeEnable)

            val installed = platform.snapshot().installed.first { it.manifest.id == id }
            store.save(installed.copy(manifest = installed.manifest.copy(version = "0")))
            val beforeRepair = platform.completedLoads.value
            assertTrue(platform.install(entry, enableAfterInstall = true,
                expectedIntentEpoch = platform.intentEpoch(id)) is PluginInstallResult.Installed)
            assertRemainsOff(beforeRepair)
            assertEquals("1", platform.snapshot().installed.first { it.manifest.id == id }.manifest.version)
            platform.markInstallFailed(id, "network unavailable", expectedIntentEpoch = platform.intentEpoch(id))
            assertTrue(platform.snapshot().installed.first { it.manifest.id == id }.enabled)
        } finally {
            platform.uninstall(id)
            platform.setGlobalEnabled(initial.globalEnabled)
            PluginPublicTransport.get = previousTransport
            PluginHostQueries.provider = previousQueries
        }
    }

    @Test fun aStaleDownloadCannotReplaceTheCommittedReinstallArtifact() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "com.oriva.core.plugin.test")
        val platform = activePlatform(context)
        val initial = platform.snapshot()
        val previousTransport = PluginPublicTransport.get
        val bytes = instrumentation.context.assets.open("late-load-fixture.pljs").use { it.readBytes() }
        val id = "late-load-fixture"
        val manifest = PluginManifest(id, "Late load", "1", 2, "main", "official", PluginSourceType.OFFICIAL,
            requiredCapabilities = setOf(PluginCapability.QUERY_PLAN), type = PluginType.JS)
        val entry = PluginCatalogEntry(manifest, "https://example.com/late.pljs", "")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val counter = java.util.concurrent.atomic.AtomicInteger()
        PluginPublicTransport.get = {
            if (counter.getAndIncrement() == 0) {
                started.countDown()
                check(release.await(8, TimeUnit.SECONDS))
            }
            bytes
        }
        try {
            platform.setGlobalEnabled(false)
            val epoch = platform.intentEpoch(id)
            val stale = async(Dispatchers.IO) { platform.install(entry, expectedIntentEpoch = epoch) }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                val latest = platform.install(entry, enableAfterInstall = true, configJson = """{"latest":true}""")
                assertTrue(latest is PluginInstallResult.Installed)
                val path = (latest as PluginInstallResult.Installed).file.absolutePath
                val inode = android.system.Os.stat(path).st_ino
                release.countDown()
                assertTrue(stale.await() is PluginInstallResult.Failed)
                assertEquals(inode, android.system.Os.stat(path).st_ino)
                val state = platform.snapshot().installed.first { it.manifest.id == id }
                assertTrue(state.enabled)
                assertEquals("""{"latest":true}""", state.configJson)
            } finally {
                release.countDown()
            }
        } finally {
            platform.uninstall(id)
            platform.setGlobalEnabled(initial.globalEnabled)
            PluginPublicTransport.get = previousTransport
        }
    }

    class ScopedDexEntry(private val stateDirectory: java.io.File) : OrivaPlugin {
        override fun onDecision(decision: PluginDecision, capabilities: PluginCapabilities) = Unit
        fun writeMarker(value: String) {
            java.io.File(stateDirectory, "state.txt").writeText(value)
        }
        fun readMarker(): String? = java.io.File(stateDirectory, "state.txt").takeIf { it.isFile }?.readText()
    }

    @Test fun compatibleDexStateDirectoryIsolatesFilesAcrossAccountScopes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val identity = PluginArtifactIdentity("dex-fixture", "official", "1", officialSigner)
        val dirA = scopedPluginStateDirectory(context.filesDir, "inst\n1001", identity)
        val dirB = scopedPluginStateDirectory(context.filesDir, "inst\n1002", identity)
        try {
            assertNotEquals(dirA.canonicalFile, dirB.canonicalFile)
            val entryA = instantiatePluginEntry(ScopedDexEntry::class.java, dirA) as ScopedDexEntry
            val entryB = instantiatePluginEntry(ScopedDexEntry::class.java, dirB) as ScopedDexEntry
            entryA.writeMarker("account-A-secret")
            assertEquals("account-A-secret", entryA.readMarker())
            assertNull(entryB.readMarker())
            entryB.writeMarker("account-B-secret")
            assertEquals("account-A-secret", entryA.readMarker())
            assertEquals("account-B-secret", entryB.readMarker())
        } finally {
            dirA.deleteRecursively()
            dirB.deleteRecursively()
        }
    }

    @Test fun confirmAndDismissApprovalRejectStaleIdentityAndMissingPendingFlag() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val platform = PluginPlatform.get(context)
        val store = platform.stateStore
        val id = "approval-guard-fixture"
        val scope = "approval-guard-scope"
        val customSource = CustomPluginSource(
            id = "custom-s",
            name = "Custom",
            catalogUrl = "https://example.com/custom.json",
            trustedFingerprints = setOf(officialSigner),
        )
        val manifest = PluginManifest(id, "Approval", "1", 3, "main", "custom-s", PluginSourceType.THIRD_PARTY, type = PluginType.JS)
        val artifact = PluginArtifactIdentity(id, "custom-s", "1", officialSigner)
        try {
            platform.addCustomSource(customSource)
            platform.setActiveScope(scope)
            platform.projectAccount(
                scope,
                checkNotNull(platform.accountProjectionEpoch(scope)),
                mapOf(
                    id to PluginAccountState(
                        sourceId = "custom-s",
                        version = "2",
                        enabled = false,
                        deleted = false,
                        signerSha256 = null,
                        cloudUpdateNeedsApproval = true,
                    ),
                ),
            )
            assertFalse(platform.dismissPendingCloudApproval(id, expectedSourceId = "other-s", expectedVersion = "2", expectedScope = scope))
            assertFalse(platform.dismissPendingCloudApproval(id, expectedSourceId = "custom-s", expectedVersion = "1", expectedScope = scope))
            assertTrue(platform.dismissPendingCloudApproval(id, expectedSourceId = "custom-s", expectedVersion = "2", expectedScope = scope))
            assertFalse(platform.dismissPendingCloudApproval(id, expectedSourceId = "custom-s", expectedVersion = "2", expectedScope = scope))

            store.save(
                InstalledPluginRecord(
                    manifest = manifest,
                    path = java.io.File(context.filesDir, "approval-unused.pljs").path,
                    sha256 = "abc",
                    signerFingerprint = officialSigner,
                    enabled = true,
                    configJson = """{"k":"v"}""",
                    cloudUpdateNeedsApproval = true,
                ),
            )
            assertFalse(platform.confirmCloudUpdateApproval(artifact.copy(sourceId = "other-s"), expectedScope = scope))
            assertFalse(platform.confirmCloudUpdateApproval(artifact.copy(version = "9"), expectedScope = scope))
            assertTrue(platform.confirmCloudUpdateApproval(artifact, expectedScope = scope))
            assertFalse(platform.confirmCloudUpdateApproval(artifact, expectedScope = scope))
        } finally {
            platform.uninstall(id)
            platform.removeCustomSource(customSource.id)
        }
    }
}
