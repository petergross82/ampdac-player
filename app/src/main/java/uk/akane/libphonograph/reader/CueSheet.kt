package uk.akane.libphonograph.reader

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import org.akanework.gramophone.logic.getFile
import org.akanework.gramophone.logic.hasScopedStorageV1
import org.akanework.gramophone.logic.queryWithPending
import org.nift4.mediastorecompat.MediaStoreCompat
import java.io.File
import java.nio.charset.Charset

/**
 * External CUE sheets for a single album image. Each track is the same file,
 * clipped from its INDEX 01 to the next track's INDEX 01.
 */
internal object CueSheet {
    private const val TAG = "CueSheet"
    private const val MAX_BYTES = 1024 * 1024
    private val windows1251 = Charset.forName("windows-1251")

    class Track(
        val number: Int,
        val title: String?,
        val performer: String?,
        val startUs: Long,
        val disc: Int?,
    )

    class Image(
        val fileName: String,
        val tracks: List<Track>,
        val albumTitle: String?,
        val performer: String?,
        val genre: String?,
        val year: Int?,
    )

    class Index(
        val sheets: MutableMap<String, MutableList<Image>>,
        val directIo: Boolean,
    )

    /**
     * On Android 10+ the music folder cannot be listed, and a .cue is not an
     * audio file, so it is loaded through MediaStore the same way as .lrc.
     */
    fun load(context: Context): Index {
        val sheets = HashMap<String, MutableList<Image>>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            Environment.isExternalStorageManager()
        ) {
            Log.i(TAG, "reading cue sheets from folders")
            return Index(sheets, true)
        }
        if (!hasScopedStorageV1()) return Index(sheets, true)
        var images = 0
        try {
            context.contentResolver.queryWithPending(
                MediaStoreCompat.FILES_EXTERNAL_CONTENT_URI,
                arrayOf(
                    MediaStore.Files.FileColumns._ID,
                    MediaStore.Files.FileColumns.DATA,
                    MediaStore.Files.FileColumns.SIZE,
                    MediaStore.Files.FileColumns.DATE_MODIFIED,
                ),
                "${MediaStore.Files.FileColumns.DATA} LIKE ?",
                arrayOf("%.cue"),
                null,
            ).use { cursor ->
                if (cursor == null) return Index(sheets, true)
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
                val dataColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATA)
                val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)
                val modifiedColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_MODIFIED)
                while (cursor.moveToNext()) {
                    val path = cursor.getString(dataColumn) ?: continue
                    if (!path.endsWith(".cue", ignoreCase = true)) continue
                    val size = if (cursor.isNull(sizeColumn)) 0L else cursor.getLong(sizeColumn)
                    if (size > MAX_BYTES) continue
                    val mtime = if (cursor.isNull(modifiedColumn)) 0L else cursor.getLong(modifiedColumn)
                    val parent = File(path).parent ?: continue
                    val uri = ContentUris.withAppendedId(
                        MediaStoreCompat.FILES_EXTERNAL_CONTENT_URI,
                        cursor.getLong(idColumn),
                    )
                    try {
                        val cached = LibraryStore.cueText(path, size, mtime)
                        val parsed = if (cached != null) {
                            parse(cached)
                        } else {
                            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                                ?: continue
                            if (bytes.isEmpty() || bytes.size > MAX_BYTES) continue
                            val text = decode(bytes)
                            LibraryStore.putCue(path, size, mtime, text)
                            parse(text)
                        }
                        if (parsed.isEmpty()) continue
                        sheets.getOrPut(parent) { ArrayList() }.addAll(parsed)
                        images += parsed.size
                    } catch (error: Throwable) {
                        Log.w(TAG, "failed to read $path", error)
                    }
                }
            }
        } catch (error: Throwable) {
            Log.w(TAG, "MediaStore cue query failed", error)
            return Index(sheets, true)
        }
        Log.i(TAG, "indexed $images cue images in ${sheets.size} folders")
        return Index(sheets, false)
    }

    private fun sheetsFor(directory: File, index: Index): List<Image> {
        if (!index.directIo) return index.sheets[directory.absolutePath].orEmpty()
        return index.sheets.getOrPut(directory.absolutePath) {
            readDirectory(directory).toMutableList()
        }
    }

    private fun readDirectory(dir: File): List<Image> {
        val names = dir.listFiles() ?: return emptyList()
        val images = ArrayList<Image>()
        for (file in names) {
            if (!file.isFile || !file.name.endsWith(".cue", ignoreCase = true)) continue
            val size = file.length()
            if (size <= 0L || size > MAX_BYTES) continue
            val mtime = file.lastModified()
            try {
                val cached = LibraryStore.cueText(file.absolutePath, size, mtime)
                val text = if (cached != null) {
                    cached
                } else {
                    decode(file.readBytes()).also {
                        LibraryStore.putCue(file.absolutePath, size, mtime, it)
                    }
                }
                images += parse(text)
            } catch (error: Throwable) {
                Log.w(TAG, "failed to read ${file.path}", error)
            }
        }
        if (images.isNotEmpty()) Log.i(TAG, "${dir.name}: ${images.size} cue sheets")
        return images
    }

    fun match(context: Context, images: List<Image>, directory: File, audio: File): Image? {
        val exact = images.find { fileName(it.fileName).equals(audio.name, ignoreCase = true) }
        if (exact != null) return exact
        val stem = audio.name.substringBeforeLast('.')
        val stemHits = images.filter {
            fileName(it.fileName).substringBeforeLast('.').equals(stem, ignoreCase = true)
        }
        if (stemHits.size != 1) return null
        val referencedName = fileName(stemHits[0].fileName)
        if (referencedName.equals(audio.name, ignoreCase = true)) return stemHits[0]
        if (pathExists(context, File(directory, referencedName).absolutePath)) return null
        return stemHits[0]
    }

    private fun pathExists(context: Context, path: String): Boolean {
        if (!hasScopedStorageV1()) return File(path).exists()
        return try {
            context.contentResolver.queryWithPending(
                MediaStoreCompat.FILES_EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Files.FileColumns._ID),
                "${MediaStore.Files.FileColumns.DATA} = ?",
                arrayOf(path),
                null,
                limit = 1,
            ).use { it != null && it.moveToFirst() }
        } catch (error: Throwable) {
            Log.w(TAG, "failed to look up $path", error)
            false
        }
    }

    fun expand(
        context: Context,
        song: MediaItem,
        mediaStoreId: Long,
        directory: File,
        audio: File,
        fileDurationMs: Long?,
        index: Index,
    ): List<MediaItem>? {
        val images = sheetsFor(directory, index)
        val image = match(context, images, directory, audio) ?: return null
        if (image.tracks.size < 2) return null
        val fileEndUs = fileDurationMs?.takeIf { it > 0L }?.times(1000)
        val items = ArrayList<MediaItem>(image.tracks.size)
        for (index in image.tracks.indices) {
            val track = image.tracks[index]
            val nextStart = image.tracks.getOrNull(index + 1)?.startUs
            var endUs = nextStart ?: fileEndUs
            if (endUs != null && endUs <= track.startUs) endUs = fileEndUs
            if (endUs != null && endUs <= track.startUs) continue
            items += clip(song, mediaStoreId, index, image, track, endUs)
        }
        if (items.size < 2) return null
        Log.i(TAG, "${audio.name}: ${items.size} cue tracks")
        return items
    }

    /**
     * A snapshot saved before the cue sheets could be read still holds one
     * song per album image. Split those files again from the sheets on disk.
     */
    fun expandSnapshot(context: Context, songs: List<MediaItem>): List<MediaItem> {
        if (songs.none { !it.mediaId.contains(":cue:") && it.getFile() != null }) return songs
        val index = load(context)
        val out = ArrayList<MediaItem>(songs.size)
        var changed = false
        for (song in songs) {
            if (song.mediaId.contains(":cue:")) {
                out.add(song)
                continue
            }
            val file = song.getFile()
            val parent = file?.parentFile
            val id = song.mediaId.removePrefix("MediaStore:").substringBefore(':').toLongOrNull()
            if (file == null || parent == null || id == null || !song.mediaId.startsWith("MediaStore:")) {
                out.add(song)
                continue
            }
            val expanded = expand(
                context, song, id, parent, file, song.mediaMetadata.durationMs, index
            )
            if (expanded != null) {
                out.addAll(expanded)
                changed = true
            } else {
                out.add(song)
            }
        }
        return if (changed) out else songs
    }

    private fun clip(
        song: MediaItem,
        mediaStoreId: Long,
        index: Int,
        image: Image,
        track: Track,
        endUs: Long?,
    ): MediaItem {
        val durationMs = if (endUs != null) (endUs - track.startUs) / 1000 else null
        val metadata = song.mediaMetadata.buildUpon()
            .setTitle(track.title ?: song.mediaMetadata.title)
            .setArtist(track.performer ?: image.performer ?: song.mediaMetadata.artist)
            .setAlbumTitle(image.albumTitle ?: song.mediaMetadata.albumTitle)
            .setAlbumArtist(image.performer ?: song.mediaMetadata.albumArtist)
            .setTrackNumber(track.number)
            .setDurationMs(durationMs)
        if (track.disc != null) metadata.setDiscNumber(track.disc)
        if (image.genre != null) metadata.setGenre(image.genre)
        if (image.year != null) metadata.setReleaseYear(image.year)
        val clipping = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionUs(track.startUs)
        if (endUs != null) clipping.setEndPositionUs(endUs)
        else clipping.setEndPositionUs(C.TIME_END_OF_SOURCE)
        return song.buildUpon()
            .setMediaId("MediaStore:$mediaStoreId:cue:$index")
            .setMediaMetadata(metadata.build())
            .setClippingConfiguration(clipping.build())
            .build()
    }

    internal fun parse(text: String): List<Image> {
        var albumTitle: String? = null
        var albumPerformer: String? = null
        var genre: String? = null
        var year: Int? = null
        var disc: Int? = null
        var fileName: String? = null
        val files = ArrayList<Image>()
        val tracks = ArrayList<Track>()
        var current: TrackDraft? = null

        fun finishTrack() {
            val draft = current ?: return
            val start = draft.startUs()
            if (start != null && draft.audio) {
                tracks += Track(draft.number, draft.title, draft.performer, start, draft.disc)
            }
            current = null
        }

        fun finishFile() {
            finishTrack()
            val name = fileName
            if (name != null && tracks.isNotEmpty()) {
                files += Image(
                    name,
                    tracks.toList(),
                    albumTitle,
                    albumPerformer,
                    genre,
                    year,
                )
            }
            tracks.clear()
            fileName = null
        }

        for (raw in text.split('\n')) {
            val line = raw.trim().trimEnd('\r')
            if (line.isEmpty()) continue
            val word = line.substringBefore(' ').uppercase()
            when (word) {
                "REM" -> {
                    val rest = line.substring(3).trim()
                    val key = rest.substringBefore(' ').uppercase()
                    val value = unquote(rest.substringAfter(' ', missingDelimiterValue = ""))
                    when (key) {
                        "DATE" -> if (year == null) year = value.take(4).toIntOrNull()
                        "GENRE" -> if (genre == null && value.isNotEmpty()) genre = value
                        "DISCNUMBER", "DISC" -> value.toIntOrNull()?.let { disc = it }
                    }
                }
                "PERFORMER" -> {
                    val value = unquote(line.substring(word.length).trim())
                    if (current == null) albumPerformer = value else current?.performer = value
                }
                "TITLE" -> {
                    val value = unquote(line.substring(word.length).trim())
                    if (current == null) albumTitle = value else current?.title = value
                }
                "FILE" -> {
                    val name = readFileName(line.substring(word.length).trim())
                    val draft = current
                    if (draft != null && draft.index1 == null && draft.other == null) {
                        // The next song was opened at the tail of the previous
                        // file with only INDEX 00. That timestamp is the length
                        // of the previous file. INDEX 01 follows this FILE and
                        // belongs to the new one, which is already a whole song.
                        if (fileName != null && tracks.isNotEmpty()) {
                            files += Image(
                                fileName!!,
                                tracks.toList(),
                                albumTitle,
                                albumPerformer,
                                genre,
                                year,
                            )
                        }
                        tracks.clear()
                        draft.index0 = null
                        fileName = name
                    } else {
                        finishFile()
                        fileName = name
                    }
                }
                "TRACK" -> {
                    finishTrack()
                    val parts = line.split(Regex("\\s+"))
                    val number = parts.getOrNull(1)?.toIntOrNull() ?: continue
                    val type = parts.getOrNull(2)?.uppercase()
                    current = TrackDraft(number, type == "AUDIO", disc)
                }
                "INDEX" -> {
                    val draft = current ?: continue
                    val parts = line.split(Regex("\\s+"))
                    val which = parts.getOrNull(1)?.toIntOrNull() ?: continue
                    val at = parts.getOrNull(2)?.let(::parseIndexUs) ?: continue
                    when (which) {
                        0 -> draft.index0 = at
                        1 -> draft.index1 = at
                        else -> if (draft.other == null || at < draft.other!!) draft.other = at
                    }
                }
            }
        }
        finishFile()
        return files
    }

    private class TrackDraft(
        val number: Int,
        val audio: Boolean,
        val disc: Int?,
    ) {
        var title: String? = null
        var performer: String? = null
        var index0: Long? = null
        var index1: Long? = null
        var other: Long? = null

        fun startUs(): Long? = index1 ?: other ?: index0
    }

    private fun readFileName(rest: String): String? {
        if (rest.startsWith('"')) {
            val end = rest.indexOf('"', startIndex = 1)
            if (end > 1) return rest.substring(1, end)
        }
        return rest.substringBefore(' ').ifEmpty { null }
    }

    private fun parseIndexUs(text: String): Long? {
        val parts = text.split(':')
        if (parts.size < 2 || parts.size > 3) return null
        val minutes = parts[0].toLongOrNull() ?: return null
        val seconds = parts[1].toLongOrNull() ?: return null
        val frames = if (parts.size == 3) parts[2].toLongOrNull() ?: return null else 0L
        if (seconds !in 0..59 || frames !in 0..74) return null
        return (minutes * 60 + seconds) * 1_000_000L + frames * 1_000_000L / 75
    }

    private fun unquote(value: String): String {
        val trimmed = value.trim()
        if (trimmed.length >= 2 && trimmed.first() == '"' && trimmed.last() == '"') {
            return trimmed.substring(1, trimmed.length - 1)
        }
        return trimmed
    }

    private fun fileName(cueFile: String): String {
        return cueFile.replace('\\', '/').substringAfterLast('/')
    }

    private fun decode(bytes: ByteArray): String {
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, Charsets.UTF_16LE)
        }
        return if (isUtf8(bytes)) String(bytes, Charsets.UTF_8)
        else String(bytes, windows1251)
    }

    private fun isUtf8(bytes: ByteArray): Boolean {
        var index = 0
        while (index < bytes.size) {
            val lead = bytes[index].toInt() and 0xFF
            val width = when {
                lead <= 0x7F -> 1
                lead in 0xC2..0xDF -> 2
                lead in 0xE0..0xEF -> 3
                lead in 0xF0..0xF4 -> 4
                else -> return false
            }
            if (index + width > bytes.size) return false
            for (offset in 1 until width) {
                if ((bytes[index + offset].toInt() and 0xC0) != 0x80) return false
            }
            index += width
        }
        return true
    }
}
