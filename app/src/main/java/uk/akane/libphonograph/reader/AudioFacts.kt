package uk.akane.libphonograph.reader

import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import kotlin.math.min

/**
 * What the file itself is, read from its header. Lossy files have no PCM
 * depth: that field stays empty and the line shows the bitrate instead.
 */
data class AudioFacts(
    val label: String,
    val sampleRateHz: Int?,
    val bitDepth: Int?,
    val bitrateBps: Int?,
) {
    fun line(): String {
        val parts = ArrayList<String>(4)
        if (label.isNotEmpty()) parts.add(label)
        if (bitDepth != null && bitDepth > 0) parts.add("$bitDepth bit")
        if (sampleRateHz != null && sampleRateHz > 0) parts.add(rateText(sampleRateHz))
        if ((bitDepth == null || bitDepth <= 0) && bitrateBps != null && bitrateBps >= 1000) {
            parts.add("${bitrateBps / 1000} kbps")
        }
        return parts.joinToString(" · ")
    }

    companion object {
        fun probe(file: File, mime: String?, bitrateBps: Int?): AudioFacts {
            val fallback = fromMime(mime, file.name, bitrateBps)
            if (!file.isFile) return fallback
            return try {
                RandomAccessFile(file, "r").use { raf ->
                    read(raf, fallback)
                }
            } catch (_: Exception) {
                fallback
            }
        }

        fun fromMime(mime: String?, name: String?, bitrateBps: Int?): AudioFacts {
            return AudioFacts(codecLabel(mime, name).orEmpty(), null, null, bitrateBps)
        }
    }
}

/** Short name for a decoder mime. Ambiguous containers (m4a) stay empty. */
fun codecLabel(mime: String?, name: String? = null): String? {
    val m = mime?.lowercase(Locale.US).orEmpty()
    val ext = name?.substringAfterLast('.', "")?.lowercase(Locale.US).orEmpty()
    return when {
        "flac" in m || ext == "flac" -> "FLAC"
        "alac" in m -> "ALAC"
        m == "audio/mpeg" || "mp3" in m || ext == "mp3" -> "MP3"
        "wav" in m || ext == "wav" -> "WAV"
        "aiff" in m || "aif" in m || ext == "aiff" || ext == "aif" -> "AIFF"
        "opus" in m || ext == "opus" -> "Opus"
        "vorbis" in m || ext == "ogg" || m == "audio/ogg" -> "Vorbis"
        "aac" in m || ext == "aac" -> "AAC"
        "wma" in m || ext == "wma" -> "WMA"
        "dsd" in m || "dff" in m || "dsf" in m || ext == "dsf" || ext == "dff" -> "DSD"
        else -> null
    }
}

private fun rateText(hz: Int): String {
    val text = if (hz % 1000 == 0) {
        (hz / 1000).toString()
    } else {
        String.format(Locale.US, "%.1f", hz / 1000.0)
    }
    return "$text kHz"
}

private fun read(raf: RandomAccessFile, fallback: AudioFacts): AudioFacts {
    val head = raf.readFullyAt(0, 12) ?: return fallback
    return when {
        head.startsWith("fLaC") -> flac(raf, fallback)
        head.startsWith("RIFF") && head.copyOfRange(8, 12).contentEquals("WAVE".ascii()) ->
            wav(raf, fallback.copy(label = "WAV"))
        head.startsWith("FORM") && (
            head.copyOfRange(8, 12).contentEquals("AIFF".ascii()) ||
                head.copyOfRange(8, 12).contentEquals("AIFC".ascii())
            ) -> aiff(raf, fallback.copy(label = "AIFF"))
        head.startsWith("OggS") -> ogg(raf, fallback)
        head.startsWith("ID3") || (head[0].toInt() and 0xFF) == 0xFF ->
            mp3(raf, fallback.copy(label = fallback.label.ifEmpty { "MP3" }))
        else -> mp4(raf, fallback) ?: fallback
    }
}

private fun flac(raf: RandomAccessFile, fallback: AudioFacts): AudioFacts {
    val block = raf.readFullyAt(4, 4) ?: return fallback.copy(label = "FLAC")
    val type = block[0].toInt() and 0x7F
    val size = u24be(block, 1)
    if (type != 0 || size < 18 || size > 64) return fallback.copy(label = "FLAC")
    val info = raf.readFullyAt(8, size) ?: return fallback.copy(label = "FLAC")
    val rate = (u8(info, 10) shl 12) or (u8(info, 11) shl 4) or (u8(info, 12) shr 4)
    val depth = (((u8(info, 12) and 1) shl 4) or (u8(info, 13) shr 4)) + 1
    return fallback.copy(
        label = "FLAC",
        sampleRateHz = rate.takeIf { it > 0 },
        bitDepth = depth.takeIf { it in 8..32 },
    )
}

private fun wav(raf: RandomAccessFile, fallback: AudioFacts): AudioFacts {
    var pos = 12L
    val end = raf.length()
    repeat(64) {
        if (pos + 8 > end) return fallback
        val hdr = raf.readFullyAt(pos, 8) ?: return fallback
        val id = hdr.copyOfRange(0, 4)
        val size = u32le(hdr, 4).toLong()
        val data = pos + 8
        if (id.contentEquals("fmt ".ascii()) && size >= 16) {
            val fmt = raf.readFullyAt(data, 16) ?: return fallback
            val format = u16le(fmt, 0)
            val rate = u32le(fmt, 4)
            val bits = u16le(fmt, 14)
            val depth = when (format) {
                1, 0xFFFE -> bits
                3 -> bits.takeIf { it > 0 } ?: 32
                else -> bits
            }
            return fallback.copy(
                sampleRateHz = rate.takeIf { it > 0 },
                bitDepth = depth.takeIf { it in 8..32 },
            )
        }
        pos = data + size + (size and 1)
    }
    return fallback
}

private fun aiff(raf: RandomAccessFile, fallback: AudioFacts): AudioFacts {
    var pos = 12L
    val end = raf.length()
    repeat(64) {
        if (pos + 8 > end) return fallback
        val hdr = raf.readFullyAt(pos, 8) ?: return fallback
        val id = hdr.copyOfRange(0, 4)
        val size = u32be(hdr, 4).toLong() and 0xFFFFFFFFL
        val data = pos + 8
        if (id.contentEquals("COMM".ascii()) && size >= 18) {
            val comm = raf.readFullyAt(data, 18) ?: return fallback
            val bits = u16be(comm, 6)
            val rate = extended80(comm, 8)
            return fallback.copy(
                sampleRateHz = rate.takeIf { it > 0 },
                bitDepth = bits.takeIf { it in 8..32 },
            )
        }
        pos = data + size + (size and 1)
    }
    return fallback
}

private fun ogg(raf: RandomAccessFile, fallback: AudioFacts): AudioFacts {
    val window = raf.readFullyAt(0, min(4096L, raf.length()).toInt()) ?: return fallback
    val opus = indexOf(window, "OpusHead".ascii())
    if (opus >= 0 && opus + 16 <= window.size) {
        return fallback.copy(
            label = "Opus",
            sampleRateHz = u32le(window, opus + 12).takeIf { it > 0 },
        )
    }
    val vorbis = indexOf(window, "vorbis".ascii())
    return fallback.copy(label = if (vorbis >= 0) "Vorbis" else fallback.label.ifEmpty { "Ogg" })
}

private fun mp3(raf: RandomAccessFile, fallback: AudioFacts): AudioFacts {
    var pos = 0L
    val id = raf.readFullyAt(0, 10)
    if (id != null && id.startsWith("ID3") && id.size == 10) {
        pos = 10L + synchsafe(id, 6)
    }
    val window = raf.readFullyAt(pos, 4096) ?: return fallback
    for (i in 0 until window.size - 4) {
        if ((window[i].toInt() and 0xFF) != 0xFF) continue
        val b2 = window[i + 1].toInt() and 0xFF
        if (b2 and 0xE0 != 0xE0) continue
        val version = (b2 shr 3) and 0x3
        val layer = (b2 shr 1) and 0x3
        if (version == 1 || layer == 0) continue
        val b3 = window[i + 2].toInt() and 0xFF
        val rate = mpegRate(version, (b3 shr 2) and 0x3) ?: continue
        val bitrate = mpegBitrate(version, layer, (b3 shr 4) and 0xF)
        return fallback.copy(
            label = "MP3",
            sampleRateHz = rate,
            bitDepth = null,
            bitrateBps = fallback.bitrateBps ?: bitrate?.times(1000),
        )
    }
    return fallback
}

private fun mp4(raf: RandomAccessFile, fallback: AudioFacts): AudioFacts? {
    val found = findSampleEntry(raf) ?: return null
    return found.copy(bitrateBps = fallback.bitrateBps)
}

private fun findSampleEntry(raf: RandomAccessFile): AudioFacts? {
    val end = raf.length()
    val stack = ArrayDeque<Pair<Long, Long>>()
    stack.add(0L to end)
    var steps = 0
    while (stack.isNotEmpty() && steps++ < 4096) {
        val (start, limit) = stack.removeLast()
        var pos = start
        while (pos + 8 <= limit) {
            val hdr8 = raf.readFullyAt(pos, 8) ?: return null
            val size32 = u32be(hdr8, 0)
            val type = hdr8.copyOfRange(4, 8)
            val header = if (size32 == 1) 16 else 8
            val size = when (size32) {
                0 -> limit - pos
                1 -> {
                    val ext = raf.readFullyAt(pos + 8, 8) ?: return null
                    u64be(ext, 0)
                }
                else -> size32.toLong() and 0xFFFFFFFFL
            }
            if (size < header || pos + size > end) return null
            val payload = pos + header
            val payloadEnd = pos + size
            when {
                type.contentEquals("stsd".ascii()) && payload + 8 <= payloadEnd -> {
                    val count = u32be(raf.readFullyAt(payload, 8) ?: return null, 4)
                    if (count > 0) {
                        return readSampleEntry(raf, payload + 8, payloadEnd)
                    }
                }
                type.isContainer() -> stack.add(payload to payloadEnd)
            }
            pos = payloadEnd
        }
    }
    return null
}

private fun readSampleEntry(raf: RandomAccessFile, pos: Long, limit: Long): AudioFacts? {
    if (pos + 8 > limit) return null
    val hdr = raf.readFullyAt(pos, 8) ?: return null
    val size = u32be(hdr, 0).toLong() and 0xFFFFFFFFL
    val type = hdr.copyOfRange(4, 8).toAscii()
    val entryEnd = min(pos + size, limit)
    val body = raf.readFullyAt(pos + 8, min(512L, entryEnd - pos - 8).toInt()) ?: return null
    if (body.size < 28) return null
    val rate = u32be(body, 24) ushr 16
    val sampleSize = u16be(body, 18)
    val label = when (type) {
        "alac" -> "ALAC"
        "mp4a" -> "AAC"
        "fLaC", "flac" -> "FLAC"
        "sowt", "twos", "lpcm", "in24", "in32", "raw " -> "PCM"
        else -> return null
    }
    val alacDepth = if (label == "ALAC") alacBitDepth(body) else null
    val depth = alacDepth ?: when (label) {
        "AAC" -> null
        "in24" -> 24
        "in32" -> 32
        else -> sampleSize.takeIf { it in 8..32 }
    }
    return AudioFacts(label, rate.takeIf { it in 1000..384000 }, depth, null)
}

private fun alacBitDepth(body: ByteArray): Int? {
    val at = indexOf(body, "alac".ascii())
    if (at < 0) return null
    val p = at + 4
    if (p + 10 > body.size) return null
    val withSize = u8(body, p + 9)
    val direct = u8(body, p + 5)
    return when {
        withSize in 8..32 -> withSize
        direct in 8..32 -> direct
        else -> null
    }
}

private fun ByteArray.isContainer(): Boolean {
    val t = toAscii()
    return t == "moov" || t == "trak" || t == "mdia" || t == "minf" || t == "stbl"
}

private fun mpegRate(version: Int, index: Int): Int? {
    val table = when (version) {
        3 -> intArrayOf(44100, 48000, 32000)
        2 -> intArrayOf(22050, 24000, 16000)
        0 -> intArrayOf(11025, 12000, 8000)
        else -> return null
    }
    return table.getOrNull(index)
}

private fun mpegBitrate(version: Int, layer: Int, index: Int): Int? {
    if (index == 0 || index == 15) return null
    val mpeg1l3 = intArrayOf(32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
    val mpeg2l3 = intArrayOf(8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
    val table = if (version == 3 && layer == 1) mpeg1l3 else mpeg2l3
    return table.getOrNull(index - 1)
}

private fun extended80(b: ByteArray, off: Int): Int {
    val exp = u16be(b, off)
    if (exp == 0) return 0
    var mant = 0L
    for (i in 0 until 8) mant = (mant shl 8) or u8(b, off + 2 + i).toLong()
    val shift = (exp - 16383) - 63
    val value = when {
        shift >= 0 -> mant shl shift
        else -> mant ushr -shift
    }
    return value.toInt()
}

private fun synchsafe(b: ByteArray, off: Int): Long {
    var v = 0L
    for (i in 0 until 4) v = (v shl 7) or (u8(b, off + i) and 0x7F).toLong()
    return v
}

private fun RandomAccessFile.readFullyAt(pos: Long, n: Int): ByteArray? {
    if (n <= 0 || pos < 0 || pos >= length()) return null
    val count = min(n.toLong(), length() - pos).toInt()
    if (count <= 0) return null
    val buf = ByteArray(count)
    seek(pos)
    var off = 0
    while (off < count) {
        val read = read(buf, off, count - off)
        if (read < 0) return null
        off += read
    }
    return buf
}

private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
    if (needle.isEmpty() || hay.size < needle.size) return -1
    outer@ for (i in 0..hay.size - needle.size) {
        for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
        return i
    }
    return -1
}

private fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xFF
private fun u16be(b: ByteArray, o: Int) = (u8(b, o) shl 8) or u8(b, o + 1)
private fun u16le(b: ByteArray, o: Int) = u8(b, o) or (u8(b, o + 1) shl 8)
private fun u24be(b: ByteArray, o: Int) = (u8(b, o) shl 16) or (u8(b, o + 1) shl 8) or u8(b, o + 2)
private fun u32be(b: ByteArray, o: Int) =
    (u8(b, o) shl 24) or (u8(b, o + 1) shl 16) or (u8(b, o + 2) shl 8) or u8(b, o + 3)
private fun u32le(b: ByteArray, o: Int) =
    u8(b, o) or (u8(b, o + 1) shl 8) or (u8(b, o + 2) shl 16) or (u8(b, o + 3) shl 24)
private fun u64be(b: ByteArray, o: Int): Long {
    var v = 0L
    for (i in 0 until 8) v = (v shl 8) or u8(b, o + i).toLong()
    return v
}

private fun String.ascii() = toByteArray(Charsets.US_ASCII)
private fun ByteArray.startsWith(text: String) = size >= text.length && copyOfRange(0, text.length).contentEquals(text.ascii())
private fun ByteArray.toAscii() = String(this, Charsets.US_ASCII)
