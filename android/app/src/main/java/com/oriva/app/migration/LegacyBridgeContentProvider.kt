package com.oriva.app.migration

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import com.oriva.app.BuildConfig
import com.oriva.app.api.ConnectionStore
import com.oriva.app.api.LegacyStorageMigration
import com.oriva.app.api.TokenStore
import com.oriva.app.api.orivaPreferences
import com.oriva.app.record.RecordStore
import kotlinx.coroutines.runBlocking

/**
 * Signature-protected ContentProvider active only in the legacy `com.planlock.app` bridge build
 * so the new `com.oriva.app` release build can safely import connection & session state.
 */
class LegacyBridgeContentProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        if (!BuildConfig.IS_LEGACY_BRIDGE) return null
        val ctx = context ?: return null
        if (uri.path != "/${LegacyBridgeContract.BRIDGE_PATH}") return null
        verifyCallerSignature(ctx)

        val snapshot = runBlocking {
            LegacyStorageMigration.migrateIfNeeded(ctx)
            TokenStore.restore(ctx.orivaPreferences)
            val conn = ConnectionStore.state.value.config
            val auth = TokenStore.state.value
            val store = RecordStore(ctx)
            val pkgInfo = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val versionCode = if (Build.VERSION.SDK_INT >= 28) pkgInfo.longVersionCode else @Suppress("DEPRECATION") pkgInfo.versionCode.toLong()
            LegacyBridgeSnapshot(
                sourcePackage = ctx.packageName,
                versionName = pkgInfo.versionName.orEmpty(),
                versionCode = versionCode,
                exportedAtMs = System.currentTimeMillis(),
                instanceLabel = conn?.instanceLabel,
                apiBaseUrl = conn?.apiBaseUrl,
                pluginsCatalogUrl = conn?.pluginsCatalogUrl,
                lanAllowed = conn?.lanAllowed ?: false,
                // Never export reusable bearer tokens or account identifiers across IPC.
                token = null,
                userId = null,
                deviceId = null,
                guestUserId = null,
                signedIn = auth.session.signedIn,
                pendingRecordCount = store.pending().size,
                planCount = store.plans().size,
                journalCount = store.journals().size,
                pluginCount = store.effectiveUserPlugins().count { !it.deleted },
            )
        }
        return MatrixCursor(arrayOf(LegacyBridgeContract.COLUMN_PAYLOAD_JSON), 1).apply {
            addRow(arrayOf(snapshot.encode()))
        }
    }

    private fun verifyCallerSignature(ctx: android.content.Context) {
        val callingUid = Binder.getCallingUid()
        val pm = ctx.packageManager
        val callerPackages = pm.getPackagesForUid(callingUid)
        verifyBridgeCaller(
            callingUid = callingUid,
            myUid = android.os.Process.myUid(),
            callingPackage = callingPackage,
            callerPackages = callerPackages,
            signatureMatches = { pkg ->
                LegacyBridgeContract.signingLineageMatches(pm, ctx.packageName, pkg)
            },
        )
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.item/vnd.com.planlock.app.migration.bridge"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

/**
 * Enforces non-null exact package identity (`com.oriva.app`), exclusive single-package UID ownership
 * (rejecting shared-UID ambiguity and unattributed same-UID callers), and signing lineage match.
 */
internal fun verifyBridgeCaller(
    callingUid: Int,
    myUid: Int,
    callingPackage: String?,
    callerPackages: Array<out String>?,
    signatureMatches: (String) -> Boolean,
) {
    if (callingPackage != LegacyBridgeContract.NEW_PACKAGE) {
        throw SecurityException("Caller package $callingPackage is not authorized (uid=$callingUid, myUid=$myUid)")
    }
    val packages = callerPackages.orEmpty()
    if (packages.size != 1 || packages[0] != LegacyBridgeContract.NEW_PACKAGE) {
        throw SecurityException("Caller UID $callingUid does not exclusively own ${LegacyBridgeContract.NEW_PACKAGE}")
    }
    if (!signatureMatches(LegacyBridgeContract.NEW_PACKAGE)) {
        throw SecurityException("Caller ${LegacyBridgeContract.NEW_PACKAGE} signature does not match bridge provider")
    }
}
