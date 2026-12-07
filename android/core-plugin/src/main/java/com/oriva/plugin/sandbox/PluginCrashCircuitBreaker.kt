package com.oriva.plugin.sandbox

import android.os.SystemClock
import com.oriva.plugin.PluginArtifactIdentity

/**
 * Tracks sandbox timeouts/crashes per `(scope, identity)` over a 60-second monotonic window (§5.2.3).
 * 3 strikes within 60s trips persistent plugin disable + lastError via `PluginPlatform.tripCircuitBreakerDisable`.
 */
class PluginCrashCircuitBreaker(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val maxStrikes: Int = DEFAULT_MAX_STRIKES,
    private val monotonicMs: () -> Long = SystemClock::elapsedRealtime,
) {
    companion object {
        const val DEFAULT_WINDOW_MS: Long = 60_000L
        const val DEFAULT_MAX_STRIKES: Int = 3
        const val TRIPPED_MESSAGE = "扩展运行超时或异常退出，已自动停用隔离；宿主功能不受影响"
    }

    private data class Key(val scope: String, val identity: PluginArtifactIdentity)

    private val lock = Any()
    private val strikes = mutableMapOf<Key, ArrayDeque<Long>>()

    fun recordFailure(scope: String, identity: PluginArtifactIdentity): Boolean = synchronized(lock) {
        val now = monotonicMs()
        val key = Key(scope, identity)
        val queue = strikes.getOrPut(key) { ArrayDeque() }
        while (queue.isNotEmpty() && now - queue.first() > windowMs) {
            queue.removeFirst()
        }
        queue.addLast(now)
        if (queue.size >= maxStrikes) {
            queue.clear()
            strikes.remove(key)
            true
        } else {
            false
        }
    }

    fun reset(scope: String, identity: PluginArtifactIdentity) = synchronized(lock) {
        strikes.remove(Key(scope, identity))
        Unit
    }

    fun clearAll() = synchronized(lock) {
        strikes.clear()
    }
}
