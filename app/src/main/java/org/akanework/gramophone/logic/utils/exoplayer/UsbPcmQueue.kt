package org.akanework.gramophone.logic.utils.exoplayer

import java.nio.ByteBuffer
import java.util.zip.CRC32

/**
 * Keep only the uncompleted source PCM so releasing USB on pause doesn't
 * skip the rest of ExoPlayer's already accepted buffers. All offsets are
 * in source frames, never in USB subslots. Access under the output gate.
 */
internal class UsbPcmQueue(
    private val frameBytes: Int,
    private val rate: Int,
    capacityBytes: Int
) {
    private val capacity = capacityBytes / frameBytes
    private val history = ByteBuffer.allocateDirect(capacity * frameBytes)
    private var accepted = 0L
    private var submitted = 0L
    private var completed = 0L
    private val crc = CRC32()
    private val scratch = ByteArray(4096)
    private var nonzero = 0

    val positionUs get() = completed * 1_000_000L / rate
    val endUs get() = accepted * 1_000_000L / rate
    val writableBytes get() = (capacity - (accepted - completed).toInt()) * frameBytes
    val replayPending get() = submitted < accepted

    fun update(pendingFrames: Long) {
        completed = maxOf(completed, submitted - pendingFrames)
    }

    fun disconnect() {
        submitted = completed
    }

    fun clear() {
        accepted = 0
        submitted = 0
        completed = 0
        nonzero = 0
        crc.reset()
    }

    /** Consume exactly the bytes accepted by native write, including partial writes. */
    fun record(source: ByteBuffer, bytes: Int) {
        check(!replayPending && bytes <= writableBytes && bytes % frameBytes == 0)
        val limit = source.limit()
        val end = source.position() + bytes
        if (accepted < rate) {
            val start = source.position()
            source.limit(minOf(end, start + (rate - accepted.toInt()) * frameBytes))
            for (i in start until source.limit() step (frameBytes / 2)) {
                if (source.get(i).toInt() != 0) nonzero++
            }
            // CRC32.update(ByteBuffer) requires API 24.
            while (source.hasRemaining()) {
                val count = minOf(scratch.size, source.remaining())
                source.get(scratch, 0, count)
                crc.update(scratch, 0, count)
            }
            source.position(start)
        }
        history.position((accepted % capacity).toInt() * frameBytes)
        while (source.position() < end) {
            source.limit(minOf(end, source.position() + history.remaining()))
            history.put(source)
            history.clear()
        }
        source.limit(limit)
        accepted += bytes / frameBytes
        submitted = accepted
    }

    /** Refill a new USB session before accepting more PCM. Zero means backpressure. */
    fun replay(write: (ByteBuffer, Int, Int) -> Int): Int {
        while (replayPending) {
            val start = (submitted % capacity).toInt() * frameBytes
            val bytes = minOf((accepted - submitted).toInt() * frameBytes, history.capacity() - start)
            val count = write(history, start, bytes)
            if (count <= 0) return count
            submitted += count / frameBytes
        }
        return 1
    }

    fun diagnostics(): String {
        val samples = minOf(accepted, rate.toLong()) * 2
        return "sourceBits=${frameBytes * 4} firstSecLsbNonzero=$nonzero/$samples " +
            "crc32=${crc.value.toString(16)} completed=$completed/$accepted"
    }
}
