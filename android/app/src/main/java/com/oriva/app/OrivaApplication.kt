package com.oriva.app

import android.app.Application
import com.oriva.app.api.TokenStore
import com.oriva.app.api.orivaPreferences
import com.oriva.app.sync.AppSync
import com.oriva.design.BackdropStore
import com.oriva.design.ThemeStyleStore
import com.oriva.plugin.PluginConfigurationStore
import com.oriva.plugin.PluginAccountState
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
    override fun onCreate() {
        super.onCreate()
        com.oriva.app.api.LegacyStorageMigration.migrateIfNeeded(this)
        com.oriva.app.api.HostApplication.packageName = packageName
        com.oriva.app.security.PlanReminderChannel.ensure(this)
        NotificationSilenceController.initialize(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) { AppVisibility.startedActivities++ }
            override fun onActivityStopped(activity: android.app.Activity) { AppVisibility.startedActivities = (AppVisibility.startedActivities - 1).coerceAtLeast(0) }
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
        val sync = AppSync.get(this)
        val platform by lazy { PluginPlatform.get(this) }
        TokenStore.setBeforeDataScopeChange { scope -> platform.setActiveScope(scope) }
        PluginHostQueries.provider = CachedPluginQueries(this)
        PluginHostStorage.provider = RoomPluginStorageProvider(this)
        PluginHostConfiguration.readInstallConfig = { manifest ->
            platform.readInstallConfig(sync.currentDataScope(), manifest.id)
        }
        PluginHostQueries.forScope = { scope ->
            CachedPluginQueries(this, com.oriva.app.record.RecordStore(this).forScope(scope))
        }
        PluginHostStorage.forScope = { scope -> RoomPluginStorageProvider(this, scope) }
        PluginHostConfiguration.readForScope = { scope, manifest, planId ->
            if (scope != sync.currentDataScope()) emptyMap() else configurations.values(
                scope,
                planId,
                manifest.id,
                manifest.contributions.filterIsInstance<PluginContribution.FormSection>().flatMap { it.fields },
                defaults = parseInstallConfigDefaults(platform.readInstallConfig(scope, manifest.id)),
            )
        }
        PluginHostConfiguration.read = { manifest, planId ->
            PluginHostConfiguration.readForScope?.invoke(sync.currentDataScope(), manifest, planId).orEmpty()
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
                            row.pluginId to if (row.deleted) PluginAccountState() else PluginAccountState(row.enabled, row.configJson)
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
            val store = com.oriva.app.record.RecordStore(this@OrivaApplication)
            combine(TokenStore.state.map { it.dataScope }.distinctUntilChanged(), store.localRevision) { _, _ -> Unit }
                .collect {
                    try { AppSync.get(this@OrivaApplication).withLocalMutation { ExecutionService.reconcile(this@OrivaApplication) } }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) { android.util.Log.w("OrivaExecution", "Execution state refresh failed", error) }
                }
        }
    }
}
