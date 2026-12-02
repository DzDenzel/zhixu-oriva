package com.oriva.app.sync

import com.oriva.app.record.EffectiveUserPluginsSnapshot
import com.oriva.app.record.entity.UserPluginEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch

/**
 * Each write has an internal completion barrier and a separate caller handle. Cancelling the
 * caller handle skips a waiting write without releasing the barrier ahead of its predecessor.
 */
internal class UserPluginWriteQueue(
    private val scope: CoroutineScope,
    private val onError: (Throwable) -> Unit = {},
) {
    private val lock = Any()
    private var tail: Job? = null

    fun enqueue(block: suspend () -> Unit): Deferred<Unit> = enqueueResult(block)

    fun <T> enqueueResult(block: suspend () -> T): Deferred<T> {
        val result = CompletableDeferred<T>()
        val job = synchronized(lock) {
            val predecessor = tail
            val next = scope.launch(start = CoroutineStart.LAZY) {
                predecessor?.join()
                if (!result.isCancelled) {
                    try {
                        result.complete(block())
                    } catch (cancelled: CancellationException) {
                        result.cancel(cancelled)
                        throw cancelled
                    } catch (error: Exception) {
                        onError(error)
                        result.completeExceptionally(error)
                    }
                }
            }
            tail = next
            next.invokeOnCompletion { cause ->
                if (cause != null) result.completeExceptionally(cause)
                synchronized(lock) { if (tail === next) tail = null }
            }
            next
        }
        job.start()
        return result
    }

    suspend fun awaitIdle() {
        while (true) {
            val barrier = synchronized(lock) { tail } ?: return
            barrier.join()
        }
    }
}

internal data class SafePulledUserPlugins(
    val scope: String,
    val plugins: List<UserPluginEntity>,
)

/**
 * Reads Room's effective user-plugin rows and pending IDs in a single atomic transaction after
 * awaiting in-flight DB writes, rejecting projection whenever push failed or the scope changed.
 */
internal suspend fun selectSafePulledUserPlugins(
    pushSucceeded: Boolean,
    hasPulledUserPlugins: Boolean,
    expectedScope: String? = null,
    awaitPendingWrites: suspend () -> Unit,
    readEffectiveSnapshot: suspend () -> EffectiveUserPluginsSnapshot,
): SafePulledUserPlugins? {
    if (!hasPulledUserPlugins || !pushSucceeded) return null
    awaitPendingWrites()
    val snap = readEffectiveSnapshot()
    if (expectedScope != null && snap.scope != expectedScope) return null
    val safe = snap.plugins.filterNot { it.pluginId in snap.pendingIds }
    return safe.takeIf { it.isNotEmpty() }?.let { SafePulledUserPlugins(snap.scope, it) }
}
