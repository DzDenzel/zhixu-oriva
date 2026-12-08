package com.oriva.plugin.sandbox

/**
 * Process-wide worst-case Binder transaction budget reserved per active or retiring sandbox slot (§5.2.3).
 * Ensures cumulative in-flight Binder payload across all slots never exceeds 384 KiB (`2 * 192 KiB`),
 * leaving > 640 KiB headroom inside Android's 1 MiB Binder mmap buffer.
 */
class ProcessBinderBudget(
    private val maxTotalWireBytes: Int = MAX_TOTAL_WIRE_BYTES,
) {
    companion object {
        const val SLOT_WORST_CASE_WIRE_BYTES: Int = 192 * 1024
        const val MAX_TOTAL_WIRE_BYTES: Int = 2 * SLOT_WORST_CASE_WIRE_BYTES // 384 KiB

        val shared: ProcessBinderBudget = ProcessBinderBudget()
    }

    private val lock = Any()
    private var reservedBytes: Int = 0

    fun tryReserveSlot(bytes: Int = SLOT_WORST_CASE_WIRE_BYTES): Boolean = synchronized(lock) {
        if (bytes <= 0 || reservedBytes + bytes > maxTotalWireBytes) {
            false
        } else {
            reservedBytes += bytes
            true
        }
    }

    fun releaseSlot(bytes: Int = SLOT_WORST_CASE_WIRE_BYTES) = synchronized(lock) {
        if (bytes <= 0) return
        reservedBytes = (reservedBytes - bytes).coerceAtLeast(0)
    }

    fun currentReservedBytes(): Int = synchronized(lock) { reservedBytes }

    fun availableBytes(): Int = synchronized(lock) { (maxTotalWireBytes - reservedBytes).coerceAtLeast(0) }
}
