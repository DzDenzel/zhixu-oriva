package com.oriva.app

import android.app.Application
import com.oriva.app.api.TokenStore
import com.oriva.app.api.orivaPreferences
import com.oriva.app.sync.AppSync
import com.oriva.design.BackdropStore
import com.oriva.design.ThemeStyleStore
import com.oriva.plugin.PluginConfigurationStore
import com.oriva.plugin.PluginHostConfiguration
import com.oriva.plugin.PluginHostQueries
import com.oriva.plugin.PluginHostStorage
import com.oriva.plugin.PluginPlatform
import com.oriva.plugin.PluginContribution
import com.oriva.plugin.parseInstallConfigDefaults
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged

/** Wire app-owned settings to the sync transaction boundary without module dependency inversion. */
class OrivaApplication : Application() {
    private val executionWatch = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val appGraph: AppGraph by lazy { AppGraph.get(this) }
    override fun onCreate() {
        super.onCreate()
        if (com.oriva.plugin.sandbox.IsolatedProcessGuard.isIsolatedProcess()) {
            return
        }
        com.oriva.app.api.LegacyStorageMigration.migrateIfNeeded(this)
        com.oriva.app.api.HostApplication.packageName = packageName
        com.oriva.app.security.PlanReminderChannel.ensure(this)
        NotificationSilenceController.initialize(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) {
                val prev = AppVisibility.startedActivities
                AppVisibility.startedActivities = prev + 1
                if (prev == 0) {
                    appGraph.sync.setAppForeground(true)
                }
            }
            override fun onActivityStopped(activity: android.app.Activity) {
                val next = (AppVisibility.startedActivities - 1).coerceAtLeast(0)
                AppVisibility.startedActivities = next
                if (next == 0) {
                    appGraph.sync.setAppForeground(false)
                }
            }
            override fun onActivityCreated(activity: android.app.Activity, state: android.os.Bundle?) {}
            override fun onActivityResumed(activity: android.app.Activity) { NotificationSilenceController.refreshConnection() }
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, state: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })
        // Restore visual preferences synchronously before any entry point can compose its first frame.
        BackdropStore.load(this)
        ThemeStyleStore.load(this)
        val configurations = PluginConfigurationStore(this)
        val sync = appGraph.sync
        val store = appGraph.recordStore
        val platform by lazy { PluginPlatform.get(this) }
        TokenStore.setBeforeDataScopeChange { scope -> platform.setActiveScope(scope) }
        platform.onCircuitBreakerPersistedDisable = { expectedScope, identity, _ ->
            executionWatch.launch {
                runCatching {
                    sync.withLocalMutation {
                        if (sync.currentDataScope() == expectedScope) {
                            store.forScope(expectedScope).saveUserPlugin(
                                pluginId = identity.pluginId,
                                pluginVersion = identity.version,
                                sourceId = identity.sourceId,
                                enabled = false,
                                preserveConfigWhenNull = true,
                                signerSha256 = identity.signerSha256,
                            )
                            sync.localChangesCommitted()
                        }
                    }
                }
            }
        }
        PluginHostQueries.provider = CachedPluginQueries(this)
        PluginHostConfiguration.readInstallConfig = { artifact ->
            platform.readInstallConfig(sync.currentDataScope(), artifact)
        }
        PluginHostQueries.forScope = { scope, isCurrent ->
            CachedPluginQueries(this, boundScope = scope, isCurrent = isCurrent)
        }
        PluginHostStorage.forArtifact = { scope, artifact, isCurrent -> RoomPluginStorageProvider(this, scope, artifact, isCurrent) }
        PluginHostConfiguration.readForScope = { scope, artifact, manifest, planId ->
            if (scope != sync.currentDataScope() || !platform.hasMatchingArtifact(scope, artifact)) emptyMap() else configurations.values(
                scope,
                planId,
                artifact,
                manifest.contributions.filterIsInstance<PluginContribution.FormSection>().flatMap { it.fields },
                defaults = parseInstallConfigDefaults(platform.readInstallConfig(scope, artifact)),
            )
        }
        sync.onUserPluginsPulled = { expectedScope, rows ->
            val identity = sync.captureUserPluginWriteIdentity()
            if (identity.scope == expectedScope) {
                PluginSyncBridge.reconcilePulledUserPlugins(this, rows,
                    commitIfCurrent = { row, write -> sync.withUserPluginReconciliation(row, identity, write) },
                )
            }
        }
        sync.onPluginRecordsPulled = { PluginSyncBridge.onPluginRecordsSynced() }
        executionWatch.launch {
            TokenStore.committedDataScope.filterNotNull().collectLatest { committed ->
                val scope = committed.scope
                try {
                    val epoch = platform.accountProjectionEpoch(scope) ?: return@collectLatest
                    val owner = TokenStore.legacyOwnerScope(orivaPreferences.data.first())
                    configurations.registerLegacyOwner(owner)
                    sync.withUserPluginAccountProjection(scope) { snapshot ->
                        platform.projectAccount(scope, epoch, snapshot.plugins.associate { row ->
                            row.pluginId to row.toPluginAccountState()
                        })
                    }
                    val identity = sync.captureUserPluginWriteIdentity()
                    val snapshot = sync.effectiveUserPluginsSnapshot()
                    if (identity.scope == scope && snapshot.scope == scope) {
                        PluginSyncBridge.reconcilePulledUserPlugins(this@OrivaApplication,
                            snapshot.plugins.filterNot { it.pluginId in snapshot.pendingIds },
                            commitIfCurrent = { row, write -> sync.withUserPluginReconciliation(row, identity, write) },
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    android.util.Log.w("OrivaPlugin", "Account plugin projection failed", error)
                }
            }
        }
        AppSync.get(this).beforePlanMapping = { old, new ->
            withContext(Dispatchers.IO) {
                configurations.registerLegacyOwner(TokenStore.legacyOwnerScope(orivaPreferences.data.first()))
                check(TokenStore.canSync && TokenStore.localDataUserId != null)
                configurations.movePlanDurably(TokenStore.state.value.dataScope, old, new, adoptUnownedDraft = true)
            }
        }
        AppSync.get(this).afterGuestMerge = { sources, destination ->
            withContext(Dispatchers.IO) {
                configurations.registerLegacyOwner(TokenStore.legacyOwnerScope(orivaPreferences.data.first()))
                sources.forEach { configurations.moveScope(it, destination) }
            }
        }
        // Saving/disabling a currently occurring plan must work while the idle service is absent.
        executionWatch.launch {
            combine(TokenStore.state.map { it.dataScope }.distinctUntilChanged(), store.localRevision) { _, _ -> Unit }
                .collect {
                    try { sync.withLocalMutation { ExecutionService.reconcile(this@OrivaApplication) } }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) { android.util.Log.w("OrivaExecution", "Execution state refresh failed", error) }
                }
        }
    }
}
