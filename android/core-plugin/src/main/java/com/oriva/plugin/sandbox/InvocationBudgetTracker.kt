package com.oriva.plugin.sandbox

/**
 * Per-invocation mirrored bidirectional Binder byte tracker enforced BEFORE putting frames on the wire
 * on both the isolated worker process and the host process (§5.2.3).
 */
class InvocationBudgetTracker(
    private val maxTotalBytes: Int = MAX_TOTAL_BYTES,
) {
    companion object {
        const val MAX_EVENT_BYTES: Int = 32 * 1024
        const val MAX_REQUEST_BYTES: Int = 48 * 1024
        const val MAX_RESPONSE_BYTES: Int = 96 * 1024
        const val MAX_RESULT_BYTES: Int = 128 * 1024
        const val MAX_TOTAL_BYTES: Int = 384 * 1024

        private val COMPACT_PAYLOAD_TOO_LARGE: ByteArray =
            """{"ok":false,"code":"PAYLOAD_TOO_LARGE","error":"Binder invocation budget exceeded"}"""
                .toByteArray(Charsets.UTF_8)

        fun compactPayloadTooLargeJson(): ByteArray = COMPACT_PAYLOAD_TOO_LARGE.copyOf()
    }

    private val lock = Any()
    private var usedBytes: Int = 0

    fun tryConsumeEvent(bytes: Int): Boolean =
        bytes in 0..MAX_EVENT_BYTES && tryConsume(bytes)

    fun tryConsumeRequest(bytes: Int): Boolean =
        bytes in 0..MAX_REQUEST_BYTES && tryConsume(bytes)

    fun tryConsumeResponse(bytes: Int): Boolean =
        bytes in 0..MAX_RESPONSE_BYTES && tryConsume(bytes)

    fun tryConsumeResult(bytes: Int): Boolean =
        bytes in 0..MAX_RESULT_BYTES && tryConsume(bytes)

    fun tryConsume(bytes: Int): Boolean = synchronized(lock) {
        if (bytes < 0 || usedBytes + bytes > maxTotalBytes) {
            false
        } else {
            usedBytes += bytes
            true
        }
    }

    fun usedBytes(): Int = synchronized(lock) { usedBytes }
}
