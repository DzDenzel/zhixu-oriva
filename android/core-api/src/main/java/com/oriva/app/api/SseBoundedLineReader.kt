package com.oriva.app.api

import okio.Buffer
import java.io.Closeable
import java.io.IOException
import java.io.InputStream

/**
 * Non-blocking incremental SSE line reader enforcing a strict 64 KiB line limit (§1.3.3).
 *
 * Reads directly from `InputStream` using a reused 8 KiB chunk buffer so ~150 B SSE control frames
 * and heartbeats are delivered immediately without blocking on a 65 KiB fill, while any malformed
 * stream sending > `maxLineBytes` without `\n` triggers immediate stream abort.
 */
class SseBoundedLineReader(
    private val input: InputStream,
    private val maxLineBytes: Long = DEFAULT_MAX_LINE_BYTES,
    private val onOverflowAbort: () -> Unit = {},
) : Closeable {

    companion object {
        const val DEFAULT_MAX_LINE_BYTES: Long = 65_536L
        private const val CHUNK_SIZE = 8_192
        private const val LF_BYTE: Byte = '\n'.code.toByte()
    }

    private val lineBuf = Buffer()
    private val chunk = ByteArray(CHUNK_SIZE)
    private var eof = false

    fun readLine(): String? {
        while (true) {
            val nl = lineBuf.indexOf(LF_BYTE)
            if (nl >= 0L) {
                if (nl > maxLineBytes) {
                    abortAndThrow()
                }
                val raw = lineBuf.readUtf8(nl)
                lineBuf.skip(1L)
                return if (raw.endsWith('\r')) raw.substring(0, raw.length - 1) else raw
            }
            if (lineBuf.size > maxLineBytes) {
                abortAndThrow()
            }
            if (eof) {
                if (lineBuf.size == 0L) return null
                val remaining = lineBuf.readUtf8()
                return if (remaining.endsWith('\r')) remaining.substring(0, remaining.length - 1) else remaining
            }
            val n = input.read(chunk, 0, chunk.size)
            if (n < 0) {
                eof = true
            } else if (n > 0) {
                lineBuf.write(chunk, 0, n)
                if (lineBuf.indexOf(LF_BYTE) < 0L && lineBuf.size > maxLineBytes) {
                    abortAndThrow()
                }
            }
        }
    }

    private fun abortAndThrow(): Nothing {
        runCatching { onOverflowAbort() }
        runCatching { close() }
        throw IOException("SSE line exceeded $maxLineBytes bytes")
    }

    override fun close() {
        runCatching { input.close() }
        runCatching { lineBuf.clear() }
    }
}
