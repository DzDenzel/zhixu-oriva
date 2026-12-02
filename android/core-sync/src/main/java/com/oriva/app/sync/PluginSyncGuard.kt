package com.oriva.app.sync

import com.oriva.app.record.entity.UserPluginEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Serializes fire-and-forget plugin persistence writes in strict call order and lets
 * sync/upload paths await all in-flight DB mutations before reading pending records or pushing.
 */
internal class UserPluginWriteQueue(private val scope: CoroutineScope) {
    private val lock = Any()
    private var tailJob: Job? = null

    fun enqueue(block: suspend () -> Unit): Job {
        val job = synchronized(lock) {
            val predecessor = tailJob
            val created = scope.launch(start = CoroutineStart.LAZY) {
                predecessor?.join()
                block()
            }
            tailJob = created
            created.invokeOnCompletion {
                synchronized(lock) {
                    if (tailJob === created) tailJob = null
                }
            }
            created
        }
        job.start()
        return job
    }

    suspend fun awaitIdle() {
        while (true) {
            val currentTail = synchronized(lock) { tailJob } ?: break
            currentTail.join()
        }
    }
}

/**
 * Filters pulled user-plugin projection so that a failed push round or any plugin with an
 * unpushed local `user_plugin_upsert` pending record can never bounce local runtime state back.
 */
internal suspend fun selectSafePulledUserPlugins(
    pushSucceeded: Boolean,
    hasPulledUserPlugins: Boolean,
    awaitPendingWrites: suspend () -> Unit,
    pendingUserPluginIds: suspend () -> Set<String>,
    effectiveUserPlugins: suspend () -> List<UserPluginEntity>,
): List<UserPluginEntity>? {
    if (!hasPulledUserPlugins || !pushSucceeded) return null
    awaitPendingWrites()
    val pendingIds = pendingUserPluginIds()
    val safe = effectiveUserPlugins().filterNot { it.pluginId in pendingIds }
    return safe.takeIf { it.isNotEmpty() }
}
