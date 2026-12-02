package com.oriva.app.migration

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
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
                token = auth.session.token,
                userId = auth.session.userId,
                deviceId = auth.session.deviceId,
                guestUserId = auth.session.guestUserId,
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
        if (callingUid == android.os.Process.myUid()) return
        val pm = ctx.packageManager
        val callerPackages = pm.getPackagesForUid(callingUid).orEmpty()
        val matched = callerPackages.any { pkg ->
            @Suppress("DEPRECATION")
            pm.checkSignatures(ctx.packageName, pkg) == PackageManager.SIGNATURE_MATCH
        }
        if (!matched) {
            throw SecurityException("Caller UID $callingUid signature does not match ${ctx.packageName}")
        }
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.item/vnd.com.planlock.app.migration.bridge"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
