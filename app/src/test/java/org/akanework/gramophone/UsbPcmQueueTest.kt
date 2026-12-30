package org.akanework.gramophone

import org.akanework.gramophone.logic.utils.exoplayer.UsbPcmQueue
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32

class UsbPcmQueueTest {
    @Test fun resumeReplaysOnlyOutstandingPcmAcrossWrapAndShortWrites() {
        for (frame in listOf(4, 6, 8)) {
            val pcm = UsbPcmQueue(frame, 96000, 4 * frame + 1)
            val data = ByteArray(7 * frame) { it.toByte() }
            val source = ByteBuffer.allocateDirect(data.size)
            source.put(data).flip()
            pcm.record(source, 4 * frame)
            assertEquals(0, pcm.writableBytes)
            pcm.update(1)
            assertEquals(31L, pcm.positionUs)
            pcm.record(source, 3 * frame)
            assertEquals(data.size, source.position())
            pcm.disconnect()
            val before = pcm.diagnostics()
            val output = ByteArrayOutputStream()
            var backpressure = false
            assertEquals(0, pcm.replay { buf, offset, _ ->
                if (backpressure) return@replay 0
                repeat(frame) { output.write(buf.get(offset + it).toInt()) }
                backpressure = true
                frame
            })
            pcm.update(1)
            assertEquals(31L, pcm.positionUs)
            assertEquals(1, pcm.replay { buf, offset, _ ->
                repeat(frame) { output.write(buf.get(offset + it).toInt()) }
                frame
            })
            assertEquals(before, pcm.diagnostics())
            assertArrayEquals(data.copyOfRange(frame * 3, data.size), output.toByteArray())
            pcm.update(0)
            assertEquals(72L, pcm.positionUs)
            assertEquals(pcm.endUs, pcm.positionUs)
        }
    }

    @Test fun firstSecondIgnoresBufferPrefixAndRetriesAndResetsOnFlush() {
        val pcm = UsbPcmQueue(6, 4, 48)
        val data = ByteArray(40) { it.toByte() }
        val source = ByteBuffer.wrap(data)
        source.position(2)
        source.limit(38)
        pcm.record(source, 12)
        pcm.record(source, 24)
        assertEquals(38, source.position())
        assertEquals(38, source.limit())
        assertTrue(pcm.diagnostics().contains("firstSecLsbNonzero=8/8"))
        val crc = CRC32().apply { update(data, 2, 24) }
        assertTrue(pcm.diagnostics().contains("crc32=${crc.value.toString(16)}"))
        pcm.clear()
        assertEquals(0L, pcm.positionUs)
        assertEquals(48, pcm.writableBytes)
        pcm.record(ByteBuffer.wrap(ByteArray(12)), 12)
        assertTrue(pcm.diagnostics().contains("firstSecLsbNonzero=0/4"))
    }
}
