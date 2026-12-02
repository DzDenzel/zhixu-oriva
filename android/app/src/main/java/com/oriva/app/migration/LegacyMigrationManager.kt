package com.oriva.app.migration

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import com.oriva.app.api.AuthSession
import com.oriva.app.api.ConnectionConfig
import com.oriva.app.api.ConnectionStore
import com.oriva.app.api.TokenStore
import com.oriva.app.api.orivaPreferences
import com.oriva.app.record.RecordStore
import com.oriva.app.sync.AppSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

internal sealed interface LegacyPackageStatus {
    data object NotInstalled : LegacyPackageStatus
    data class BridgeReady(
        val versionName: String,
        val certMatched: Boolean,
        val snapshot: LegacyBridgeSnapshot,
    ) : LegacyPackageStatus

    data class LegacyWithoutBridge(
        val versionName: String,
        val certMatched: Boolean,
    ) : LegacyPackageStatus
}

internal data class BridgeLocalSummary(
    val instanceLabel: String?,
    val apiBaseUrl: String?,
    val signedIn: Boolean,
    val pendingRecordCount: Int,
    val planCount: Int,
    val journalCount: Int,
    val pluginCount: Int,
)

internal object LegacyMigrationManager {
    private val bridgeMigratedAtKey = longPreferencesKey("legacy_bridge_migrated_at")

    suspend fun wasBridgeImported(context: Context): Boolean = withContext(Dispatchers.IO) {
        (context.orivaPreferences.data.first()[bridgeMigratedAtKey] ?: 0L) > 0L
    }

    suspend fun inspectLegacyPackage(context: Context): LegacyPackageStatus = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val legacyPkg = findPackageInfo(pm, LegacyBridgeContract.LEGACY_PACKAGE) ?: return@withContext LegacyPackageStatus.NotInstalled
        val ownDigests = signingDigests(pm, context.packageName)
        val legacyDigests = extractDigests(legacyPkg)
        val certMatched = ownDigests.isNotEmpty() && ownDigests.any { it in legacyDigests }
        val versionName = legacyPkg.versionName.orEmpty().ifBlank { "2.x" }
        if (!certMatched) {
            return@withContext LegacyPackageStatus.LegacyWithoutBridge(versionName, certMatched = false)
        }
        val snapshot = queryBridgeSnapshot(context)
        if (snapshot != null) {
            LegacyPackageStatus.BridgeReady(versionName, certMatched = true, snapshot = snapshot)
        } else {
            LegacyPackageStatus.LegacyWithoutBridge(versionName, certMatched = true)
        }
    }

    suspend fun readCurrentSummary(context: Context): BridgeLocalSummary = withContext(Dispatchers.IO) {
        TokenStore.restore(context.orivaPreferences)
        val conn = ConnectionStore.state.value.config
        val auth = TokenStore.state.value
        val store = RecordStore(context)
        BridgeLocalSummary(
            instanceLabel = conn?.instanceLabel,
            apiBaseUrl = conn?.apiBaseUrl,
            signedIn = auth.session.signedIn,
            pendingRecordCount = store.pending().size,
            planCount = store.plans().size,
            journalCount = store.journals().size,
            pluginCount = store.effectiveUserPlugins().count { !it.deleted },
        )
    }

    suspend fun importFromBridge(context: Context, snapshot: LegacyBridgeSnapshot): Result<Unit> = runCatching {
        withContext(Dispatchers.IO) {
            val store = context.orivaPreferences
            val apiUrl = snapshot.apiBaseUrl?.takeIf { it.isNotBlank() }
            if (apiUrl != null) {
                val config = ConnectionConfig(
                    instanceLabel = snapshot.instanceLabel?.takeIf { it.isNotBlank() } ?: "我的知序",
                    apiBaseUrl = apiUrl,
                    pluginsCatalogUrl = snapshot.pluginsCatalogUrl?.takeIf { it.isNotBlank() } ?: "${apiUrl}plugins/catalog/",
                    lanAllowed = snapshot.lanAllowed,
                ).validated()
                TokenStore.changeConnection(store, config)
                val token = snapshot.token
                val userId = snapshot.userId
                val deviceId = snapshot.deviceId
                if (snapshot.signedIn && !token.isNullOrBlank() && userId != null && deviceId != null) {
                    TokenStore.save(
                        store,
                        AuthSession(
                            token = token,
                            userId = userId,
                            deviceId = deviceId,
                            guestUserId = snapshot.guestUserId,
                            signedIn = true,
                        ),
                    )
                }
            } else {
                TokenStore.changeConnection(store, null)
            }
            store.edit { it[bridgeMigratedAtKey] = System.currentTimeMillis() }
        }
        if (TokenStore.canSync) {
            AppSync.get(context).coordinator.refresh(userInitiated = true).join()
        }
    }

    fun isPackageInstalled(context: Context, packageName: String): Boolean =
        findPackageInfo(context.packageManager, packageName) != null

    fun launchPackage(context: Context, packageName: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return true
    }

    fun uninstallPackageIntent(packageName: String): Intent =
        Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    private fun queryBridgeSnapshot(context: Context): LegacyBridgeSnapshot? = runCatching {
        context.contentResolver.query(
            Uri.parse(LegacyBridgeContract.BRIDGE_URI),
            arrayOf(LegacyBridgeContract.COLUMN_PAYLOAD_JSON),
            null,
            null,
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val idx = cursor.getColumnIndex(LegacyBridgeContract.COLUMN_PAYLOAD_JSON)
            if (idx < 0) return@use null
            LegacyBridgeSnapshot.decodeOrNull(cursor.getString(idx))
        }
    }.getOrNull()

    private fun findPackageInfo(pm: PackageManager, packageName: String): PackageInfo? = runCatching {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, flags)
        }
    }.getOrNull()

    private fun signingDigests(pm: PackageManager, packageName: String): Set<String> =
        findPackageInfo(pm, packageName)?.let(::extractDigests) ?: emptySet()

    private fun extractDigests(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= 28) {
            val signing = info.signingInfo ?: return emptySet()
            if (signing.hasMultipleSigners()) signing.apkContentsSigners else signing.signingCertificateHistory
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        } ?: return emptySet()
        return signatures.map { LegacyBridgeContract.sha256Hex(it.toByteArray()) }.toSet()
    }
}
