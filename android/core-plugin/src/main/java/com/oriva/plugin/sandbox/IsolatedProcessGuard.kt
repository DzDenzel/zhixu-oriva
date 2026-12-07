package com.oriva.plugin.sandbox

import android.os.Build
import android.os.Process

/**
 * Guards main-process initialization from running inside `android:isolatedProcess="true"`
 * plugin sandbox processes, which lack normal storage/keystore/network access.
 */
object IsolatedProcessGuard {
    fun isIsolatedProcess(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return Process.isIsolated()
        }
        return isIsolatedUid(Process.myUid())
    }

    internal fun isIsolatedUid(uid: Int): Boolean {
        val appId = uid % 100_000
        return appId in 99_000..99_999
    }
}
