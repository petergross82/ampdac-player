/*
 *     Copyright (C) 2025 nift4
 *
 *     Gramophone is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     Gramophone is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package uk.akane.libphonograph.reader

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ext.SdkExtensions
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.common.util.Log
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted.Companion.Eagerly
import kotlinx.coroutines.flow.SharingStarted.Companion.WhileSubscribed
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.akanework.gramophone.logic.emitOrDie
import org.akanework.gramophone.logic.getFile
import org.akanework.gramophone.logic.hasAudioPermission
import org.akanework.gramophone.logic.utils.flows.Invalidation
import org.akanework.gramophone.logic.utils.flows.PauseManagingSharedFlow.Companion.sharePauseableIn
import org.akanework.gramophone.logic.utils.flows.conflateAndBlockWhenPaused
import org.akanework.gramophone.logic.utils.flows.provideReplayCacheInvalidationManager
import org.akanework.gramophone.logic.utils.flows.repeatUntilDoneWhenUnpaused
import org.akanework.gramophone.logic.utils.flows.requireReplayCacheInvalidationManager
import org.nift4.mediastorecompat.MediaStoreCompat
import org.nift4.mediastorecompat.StorageManagerCompat
import uk.akane.libphonograph.ContentObserverCompat
import uk.akane.libphonograph.contentObserverVersioningFlow
import uk.akane.libphonograph.dynamicitem.RecentlyAdded
import uk.akane.libphonograph.items.Album
import uk.akane.libphonograph.items.Artist
import uk.akane.libphonograph.items.Date
import uk.akane.libphonograph.items.FileNode
import uk.akane.libphonograph.items.Genre
import uk.akane.libphonograph.versioningCallbackFlow
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.milliseconds

/**
 * SimpleReader reimplementation using flows with focus on efficiency.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FlowReader(
    private val context: Context,
    minSongLengthSecondsFlow: SharedFlow<Long>,
    blackListSetFlow: SharedFlow<Set<String>>,
    whiteListSetFlow: SharedFlow<Set<String>>,
    shouldUseEnhancedCoverReadingFlow: SharedFlow<Boolean?>, // null means load if permission is granted
    recentlyAddedFilterSecondFlow: SharedFlow<Long?>, // null means don't generate recently added
) {
    // IMPORTANT: Do not use distinctUntilChanged() or StateFlow here because equals() on thousands
    // of MediaItems is very, very expensive!
    private companion object {
        const val TAG = "FlowReader"
        val AUDIO_EXT = setOf(
            "flac", "mp3", "m4a", "aac", "ogg", "oga", "opus", "wav", "wma",
            "ape", "aiff", "aif", "alac", "mp2", "wv", "tta",
        )
    }

    private var awaitingRefresh = false
    var hadFirstRefresh = false
        private set
    private val scope = CoroutineScope(Dispatchers.IO + CoroutineName("FlowReader"))
    private val refreshRequest = AtomicInteger(0)
    private val refreshCompleted = MutableStateFlow(0)
    private val fullRebuild = AtomicBoolean(false)
    private val manualRefreshTrigger = MutableSharedFlow<Unit>(replay = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST)

    init {
        manualRefreshTrigger.emitOrDie(Unit)
    }

    // Start observing as soon as class gets instantiated. ContentObservers are cheap, and more
    // importantly, this allows us to skip the expensive Reader call if nothing changed while we
    // were inactive - that's the most common case!
    private val rawPlaylistVersionFlow = (if (Build.VERSION.SDK_INT != Build.VERSION_CODES.R ||
        SdkExtensions.getExtensionVersion(Build.VERSION_CODES.R) >= 2)
        contentObserverVersioningFlow(
        context, scope,
        @Suppress("deprecation") MediaStore.Audio.Playlists.EXTERNAL_CONTENT_URI, true
    ) else versioningCallbackFlow { nextVersion ->
        // Android 11 has a bug where Google forgot to add change notifications for playlists, so we
        // must use Files table URIs and manually track stuff.
        val lock = Mutex()
        val listener = object : ContentObserverCompat(null) {
            var playlistIdsCache: MutableSet<Long>? = null
            override fun onChange(selfChange: Boolean, uris: Collection<Uri>, flags: Int) {
                scope.launch {
                    val playlistIds = maybeLoadPlaylists() ?: return@launch
                    if ((flags and ContentResolver.NOTIFY_INSERT) != 0) {
                        val playlistIdsAdded = uris.mapNotNull {
                            try {
                                val id = ContentUris.parseId(it) // Ensure id exists
                                val isPlaylist = context.contentResolver.query(
                                    it,
                                    arrayOf(MediaStore.Files.FileColumns.MEDIA_TYPE),
                                    null, null, null
                                ).use { cursor ->
                                    if (cursor != null && cursor.moveToFirst()) {
                                        cursor.getInt(
                                            cursor.getColumnIndexOrThrow(
                                                MediaStore.Files.FileColumns.MEDIA_TYPE
                                            )
                                        ) ==
                                                MediaStoreCompat.MEDIA_TYPE_PLAYLIST
                                    } else false
                                }
                                if (isPlaylist) id else null
                            } catch (_: NumberFormatException) {
                                // ignore
                                null
                            } catch (e: Exception) {
                                Log.w("FlowReader", "failed to query new", e)
                                null
                            }
                        }
                        if (playlistIdsAdded.isNotEmpty()) {
                            lock.withLock {
                                playlistIds.addAll(playlistIdsAdded)
                            }
                            send(nextVersion())
                        }
                    } else {
                        val idsChanged = uris.mapNotNull {
                            try {
                                ContentUris.parseId(it)
                            } catch (_: NumberFormatException) {
                                null
                            }
                        }
                        if (lock.withLock {
                            playlistIds.find { i -> idsChanged.contains(i) } != null
                        }) {
                            send(nextVersion())
                        }
                    }
                }
            }

            override fun deliverSelfNotifications(): Boolean {
                return true
            }

            suspend fun maybeLoadPlaylists(): MutableSet<Long>? {
                if (playlistIdsCache != null)
                    return playlistIdsCache
                return try {
                    context.contentResolver.query(MediaStoreCompat.FILES_EXTERNAL_CONTENT_URI,
                        arrayOf(MediaStore.Files.FileColumns._ID),
                        "${MediaStore.Files.FileColumns.MEDIA_TYPE} = " +
                                "${MediaStoreCompat.MEDIA_TYPE_PLAYLIST}",
                        null, null).use { cursor ->
                        if (cursor == null)
                            return null
                        val tmp = mutableSetOf<Long>()
                        if (cursor.moveToFirst()) {
                            do {
                                tmp.add(cursor.getLong(cursor.getColumnIndexOrThrow(
                                    MediaStore.Files.FileColumns._ID)))
                            } while (cursor.moveToNext())
                        }
                        lock.withLock {
                            if (playlistIdsCache != null) // we raced with another thread, no issue tho
                                return@withLock playlistIdsCache
                            playlistIdsCache = tmp
                            return@withLock playlistIdsCache
                        }
                    }
                } catch (e: IllegalArgumentException) {
                    // MediaStore.getExternalVolumeNames().contains("external_primary") can return
                    // true but this exception might still be thrown. There's no API returning the
                    // exact state that MediaProvider uses, so any checking is prone to races. This
                    // case is one where try-catch works the best.
                    if (e.message == "Volume external_primary not found")
                        null
                    else
                        throw e
                }
            }
        }
        // Notifications may get delayed while we are frozen, but they do not get lost. Though, if
        // too many of them pile up, we will get killed for eating too much space with our async
        // binder transactions and we will have to restart in a new process later.
        context.contentResolver.registerContentObserver(MediaStoreCompat.FILES_EXTERNAL_CONTENT_URI,
            true, listener)
        if (listener.maybeLoadPlaylists() != null) {
            send(nextVersion())
        }
        awaitClose {
            context.contentResolver.unregisterContentObserver(listener)
        }
    }).shareIn(scope, Eagerly, replay = 1)
    private val mediaVersionFlow = contentObserverVersioningFlow(
        context, scope, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true
    ).shareIn(scope, Eagerly, replay = 1)

    private suspend fun maybeDoRead(
        context: Context,
        minSongLengthSeconds: Long,
        blackListSet: Set<String>,
        whiteListSet: Set<String>,
        shouldUseEnhancedCoverReading: Boolean?,
        pathFilter: Set<String>? = null,
        resetCueCache: Boolean = false,
    ) =
        // TODO repeatUntilDoneWhenUnpaused makes no sense with non-cancelable
        //  function, make it cancelable
        try {
            if (context.hasAudioPermission())
                Reader.readFromMediaStore(
                    context,
                    minSongLengthSeconds,
                    blackListSet,
                    whiteListSet,
                    shouldUseEnhancedCoverReading,
                    pathFilter = pathFilter,
                    resetCueCache = resetCueCache,
                )
            else ReaderResult.emptyReaderResult()
        } catch (e: IllegalArgumentException) {
            // MediaStore.getExternalVolumeNames().contains("external_primary") can return
            // true but this exception might still be thrown. There's no API returning the
            // exact state that MediaProvider uses, so any checking is prone to races. This
            // case is one where try-catch works the best.
            if (e.message == "Volume external_primary not found")
                ReaderResult.emptyReaderResult()
            else
                throw e
        }

    private suspend fun assembleSnapshot(
        snapshot: LibraryStore.Snapshot,
        blackListSet: Set<String>,
        whiteListSet: Set<String>,
        shouldUseEnhancedCoverReading: Boolean?,
    ): ReaderResult {
        return Reader.assembleLibrary(
            context,
            CueSheet.expandSnapshot(context, snapshot.songs),
            CueSheet.expandSnapshot(context, snapshot.hidden),
            blackListSet,
            whiteListSet,
            shouldUseEnhancedCoverReading,
        )
    }

    /** Changes when cue sheets become readable, so an unsplit snapshot is not reused. */
    private fun cueAccess(): String {
        val allFiles = Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            Environment.isExternalStorageManager()
        return if (allFiles) "2a" else "2m"
    }

    private fun hiddenOf(result: ReaderResult): List<MediaItem> {
        val listed = result.songList.mapTo(HashSet()) { it.mediaId }
        return result.idMap?.values?.filter { it.mediaId !in listed }.orEmpty()
    }

    private fun queryStamps(): Map<String, LibraryStore.FileStamp>? {
        if (!context.hasAudioPermission()) return null
        return try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.DATA,
                    MediaStore.Audio.Media.DATE_MODIFIED,
                    MediaStore.Audio.Media.SIZE,
                ),
                null, null, null,
            ).use { cursor ->
                if (cursor == null) return null
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val pathColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)
                val modifiedColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
                val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val stamps = HashMap<String, LibraryStore.FileStamp>()
                while (cursor.moveToNext()) {
                    val path = cursor.getString(pathColumn) ?: continue
                    stamps[path] = LibraryStore.FileStamp(
                        if (cursor.isNull(modifiedColumn)) 0L else cursor.getLong(modifiedColumn),
                        if (cursor.isNull(sizeColumn)) 0L else cursor.getLong(sizeColumn),
                        cursor.getLong(idColumn),
                    )
                }
                stamps
            }
        } catch (e: IllegalArgumentException) {
            if (e.message == "Volume external_primary not found") null else throw e
        }
    }

    /**
     * MediaStore does not know about a folder that was copied onto the disk after the last scan.
     * Index only audio files that are missing from the current index, then the additive merge can
     * see them. Existing files are left alone.
     */
    private suspend fun indexAddedAudio(known: Set<String>) {
        val missing = ArrayList<String>()
        for (volume in StorageManagerCompat.getStorageVolumes(context)) {
            if (!volume.state.startsWith(Environment.MEDIA_MOUNTED)) continue
            val root = volume.directory ?: continue
            try {
                root.walkTopDown()
                    .onEnter { dir ->
                        dir.name != "Android" && !dir.name.startsWith('.')
                    }
                    .forEach { file ->
                        if (!file.isFile) return@forEach
                        if (file.extension.lowercase() !in AUDIO_EXT) return@forEach
                        if (file.absolutePath in known) return@forEach
                        if (Reader.isUnfinishedDownload(file.absolutePath)) return@forEach
                        missing.add(file.absolutePath)
                    }
            } catch (error: Throwable) {
                Log.w(TAG, "failed to look for new audio in ${root.path}", error)
            }
        }
        if (missing.isEmpty()) return
        Log.i(TAG, "library quick: indexing ${missing.size} new audio files")
        withTimeoutOrNull(missing.size * 2_000L + 5_000L) {
            suspendCancellableCoroutine { continuation ->
                val left = AtomicInteger(missing.size)
                MediaScannerConnection.scanFile(context, missing.toTypedArray(), null) { _, _ ->
                    if (left.decrementAndGet() == 0 && continuation.isActive) {
                        continuation.resume(Unit)
                    }
                }
            }
        } ?: Log.w(TAG, "library quick: indexing new audio timed out")
    }

    private fun storageMissing(songs: List<MediaItem>): Boolean {
        val roots = HashSet<String>()
        for (song in songs) {
            val path = song.getFile()?.path ?: continue
            if (!path.startsWith("/storage/")) continue
            val parts = path.split('/')
            if (parts.size < 3) continue
            val root = if (parts[2] == "emulated" && parts.size >= 4)
                "/storage/emulated/${parts[3]}"
            else
                "/storage/${parts[2]}"
            roots.add(root)
        }
        return roots.any { !File(it).isDirectory }
    }

    /**
     * Quick pass: add new or changed files and keep songs whose files are absent from this scan.
     * Full pass: read everything and replace the snapshot, which is how deletions disappear.
     */
    private suspend fun scanLibrary(
        minSongLengthSeconds: Long,
        blackListSet: Set<String>,
        whiteListSet: Set<String>,
        shouldUseEnhancedCoverReading: Boolean?,
        full: Boolean,
    ): ReaderResult {
        LibraryStore.attach(context)
        val fingerprint = LibraryStore.fingerprint(
            minSongLengthSeconds, blackListSet, whiteListSet, shouldUseEnhancedCoverReading,
            cueAccess(),
        )
        val snapshot = LibraryStore.load(fingerprint)
        if (!full && snapshot != null) {
            indexAddedAudio(snapshot.files.keys)
            val current = queryStamps()
            if (current == null) {
                Log.w(TAG, "library quick: MediaStore unavailable, keeping ${snapshot.songs.size} tracks")
                return assembleSnapshot(
                    snapshot, blackListSet, whiteListSet, shouldUseEnhancedCoverReading
                )
            }
            val listed = HashSet<String>()
            for (song in snapshot.songs) song.getFile()?.path?.let(listed::add)
            for (song in snapshot.hidden) song.getFile()?.path?.let(listed::add)
            val unfinished = HashSet<String>()
            for (path in current.keys + listed) {
                if (Reader.isUnfinishedDownload(path)) unfinished.add(path)
            }
            val changed = current.filter { (path, stamp) ->
                if (path in unfinished) return@filter false
                val old = snapshot.files[path]
                // A finished download keeps the size qBittorrent declared from the start, so a
                // file that was previously skipped has to be read again even when that size matches.
                old == null || path !in listed || old.modified != stamp.modified || old.size != stamp.size
            }.keys
            fun keep(song: MediaItem) = song.getFile()?.path.let { it == null || (it !in changed && it !in unfinished) }
            if (changed.isEmpty() && snapshot.songs.all(::keep) && snapshot.hidden.all(::keep)) {
                Log.i(TAG, "library quick: no changes, ${snapshot.songs.size} tracks")
                return assembleSnapshot(
                    snapshot, blackListSet, whiteListSet, shouldUseEnhancedCoverReading
                )
            }
            if (unfinished.isNotEmpty()) {
                Log.i(TAG, "library quick: skipping ${unfinished.size} unfinished downloads")
            }
            Log.i(TAG, "library quick: ${changed.size} new or changed paths")
            val fresh = if (changed.isEmpty()) {
                null
            } else {
                maybeDoRead(
                    context, minSongLengthSeconds, blackListSet, whiteListSet,
                    shouldUseEnhancedCoverReading, pathFilter = changed, resetCueCache = false,
                )
            }
            if (fresh != null && !fresh.indexed) {
                return assembleSnapshot(
                    snapshot, blackListSet, whiteListSet, shouldUseEnhancedCoverReading
                )
            }
            val mergedSongs = snapshot.songs.filter(::keep) + (fresh?.songList ?: emptyList())
            val mergedHidden = snapshot.hidden.filter(::keep) +
                (fresh?.let { hiddenOf(it) } ?: emptyList())
            val stamps = snapshot.files.toMutableMap()
            unfinished.forEach { stamps.remove(it) }
            if (fresh != null) stamps.putAll(LibraryStore.stamps())
            val assembled = Reader.assembleLibrary(
                context, mergedSongs, mergedHidden, blackListSet, whiteListSet,
                shouldUseEnhancedCoverReading,
            )
            LibraryStore.save(fingerprint, mergedSongs, mergedHidden, stamps)
            Log.i(TAG, "library quick: ${assembled.songList.size} tracks")
            return assembled
        }

        if (full && snapshot != null && storageMissing(snapshot.songs)) {
            Log.w(TAG, "library full: storage missing, keeping ${snapshot.songs.size} tracks")
            return assembleSnapshot(
                snapshot, blackListSet, whiteListSet, shouldUseEnhancedCoverReading
            )
        }

        val fresh = maybeDoRead(
            context, minSongLengthSeconds, blackListSet, whiteListSet,
            shouldUseEnhancedCoverReading, resetCueCache = full,
        )
        if (!fresh.indexed) {
            if (snapshot != null) {
                Log.w(TAG, "library scan failed, keeping ${snapshot.songs.size} tracks")
                return assembleSnapshot(
                    snapshot, blackListSet, whiteListSet, shouldUseEnhancedCoverReading
                )
            }
            return fresh
        }
        if (snapshot != null && storageMissing(snapshot.songs) && fresh.songList.size < snapshot.songs.size) {
            Log.w(TAG, "library scan lost a volume, keeping ${snapshot.songs.size} tracks")
            return assembleSnapshot(
                snapshot, blackListSet, whiteListSet, shouldUseEnhancedCoverReading
            )
        }
        val hidden = hiddenOf(fresh)
        LibraryStore.save(
            fingerprint, fresh.songList, hidden, LibraryStore.stamps()
        )
        Log.i(TAG, "library saved: ${fresh.songList.size} tracks")
        return fresh
    }

    // These expensive Reader calls are only done if we have someone (UI) observing the result AND
    // something changed. The PauseableFlows mechanism allows us to skip any unnecessary work.
    private val rawPlaylistFlow = rawPlaylistVersionFlow
        .onEach { requireReplayCacheInvalidationManager().invalidate() }
        .conflateAndBlockWhenPaused()
        .flatMapLatest {
            manualRefreshTrigger.mapLatest { _ ->
                try {
                    if (context.hasAudioPermission())
                        Reader.fetchPlaylists(context).first
                    else emptyList()
                } catch (e: IllegalArgumentException) {
                    // MediaStore.getExternalVolumeNames().contains("external_primary") can return
                    // true but this exception might still be thrown. There's no API returning the
                    // exact state that MediaProvider uses, so any checking is prone to races. This
                    // case is one where try-catch works the best.
                    if (e.message == "Volume external_primary not found")
                        emptyList()
                    else
                        throw e
                }
            }
        }
        .provideReplayCacheInvalidationManager(copyDownstream = Invalidation.Optional)
        .sharePauseableIn(scope, WhileSubscribed(20000), WhileSubscribed(2000), replay = 1)
    private val readerFlow: Flow<ReaderResult> =
        shouldUseEnhancedCoverReadingFlow.distinctUntilChanged()
            .flatMapLatest { shouldUseEnhancedCoverReading ->
                minSongLengthSecondsFlow.distinctUntilChanged()
                    .flatMapLatest { minSongLengthSeconds ->
                        blackListSetFlow.distinctUntilChanged()
                            .flatMapLatest { blackListSet ->
                                whiteListSetFlow.distinctUntilChanged()
                                    .flatMapLatest { whiteListSet ->
                                        // A scan indexes files and MediaStore then reports those
                                        // writes. Restarting the scan on that report cancels it
                                        // before the new tracks are saved, so the next pass finds
                                        // the same files and the refresh never finishes.
                                        manualRefreshTrigger.flatMapLatest { _ ->
                                            flow {
                                                var seenVersion = mediaVersionFlow.replayCache.lastOrNull()
                                                while (true) {
                                                    val startedFor = refreshRequest.get()
                                                    val full = fullRebuild.get()
                                                    LibraryStore.attach(context)
                                                    val fingerprint = LibraryStore.fingerprint(
                                                        minSongLengthSeconds,
                                                        blackListSet,
                                                        whiteListSet,
                                                        shouldUseEnhancedCoverReading,
                                                        cueAccess(),
                                                    )
                                                    if (!full) {
                                                        val started = System.currentTimeMillis()
                                                        val snapshot = LibraryStore.load(fingerprint)
                                                        if (snapshot != null) {
                                                            val cached = assembleSnapshot(
                                                                snapshot,
                                                                blackListSet,
                                                                whiteListSet,
                                                                shouldUseEnhancedCoverReading,
                                                            )
                                                            Log.i(
                                                                TAG,
                                                                "library cache: ${cached.songList.size} tracks in ${System.currentTimeMillis() - started} ms"
                                                            )
                                                            emit(cached.copy(fromCache = true))
                                                        }
                                                    }
                                                    emit(
                                                        repeatUntilDoneWhenUnpaused {
                                                            scanLibrary(
                                                                minSongLengthSeconds,
                                                                blackListSet,
                                                                whiteListSet,
                                                                shouldUseEnhancedCoverReading,
                                                                full,
                                                            )
                                                        }
                                                    )
                                                    if (full) fullRebuild.compareAndSet(true, false)
                                                    refreshCompleted.value =
                                                        maxOf(refreshCompleted.value, startedFor)
                                                    requireReplayCacheInvalidationManager().invalidate()
                                                    val previous = seenVersion
                                                    seenVersion = if (previous == null) {
                                                        mediaVersionFlow.replayCache.lastOrNull()
                                                    } else {
                                                        repeatUntilDoneWhenUnpaused {
                                                            mediaVersionFlow.first { version ->
                                                                version != previous
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                            }
                    }
            }
            .onEach { result ->
                if (!result.fromCache) {
                    awaitingRefresh = true
                }
            }
            .provideReplayCacheInvalidationManager(copyDownstream = Invalidation.Optional)
            .sharePauseableIn(scope, WhileSubscribed(20000), WhileSubscribed(2000), replay = 1)
    val idMapFlow: Flow<Map<Long, MediaItem>> = readerFlow.map { it.idMap!! }
    val pathMapFlow = readerFlow.map { it.pathMap!! }
    val songListFlow: Flow<List<MediaItem>> = readerFlow.map { it.songList }
    private val recentlyAddedFlow = recentlyAddedFilterSecondFlow.distinctUntilChanged()
        .onEach { requireReplayCacheInvalidationManager().invalidate() }
        .combine(songListFlow) { recentlyAddedFilterSecond, songList ->
            if (recentlyAddedFilterSecond != null)
                RecentlyAdded(
                    (System.currentTimeMillis() / 1000L) - recentlyAddedFilterSecond,
                    songList
                )
            else
                null
        }
        .provideReplayCacheInvalidationManager(copyDownstream = Invalidation.Optional)
        .sharePauseableIn(scope, WhileSubscribed(20000), WhileSubscribed(2000), replay = 1)
    private val mappedPlaylistsFlow =
        pathMapFlow.combine(rawPlaylistFlow) { pathMap, rawPlaylists ->
            rawPlaylists.mapNotNull { it.toPlaylist(pathMap) }
        }
    val albumListFlow: Flow<List<Album>> = readerFlow.map { it.albumList!! }
    val albumArtistListFlow: Flow<List<Artist>> = readerFlow.map { it.albumArtistList!! }
    val artistListFlow: Flow<List<Artist>> = readerFlow.map { it.artistList!! }
    val genreListFlow: Flow<List<Genre>> = readerFlow.map { it.genreList!! }
    val dateListFlow: Flow<List<Date>> = readerFlow.map { it.dateList!! }
    val playlistListFlow = combine(mappedPlaylistsFlow, recentlyAddedFlow)
    { mappedPlaylists, recentlyAdded ->
        if (recentlyAdded != null) mappedPlaylists + recentlyAdded else mappedPlaylists
    }
    val folderStructureFlow: Flow<FileNode> = readerFlow.map { it.folderStructure!! }
    val shallowFolderFlow: Flow<FileNode> = readerFlow.map { it.shallowFolder!! }
    val foldersFlow: Flow<Set<String>> = readerFlow.map { it.folders!! }
    val foldersForWhitelistFlow: Flow<Set<String>> = readerFlow.map { it.foldersForWhitelist!! }

    /**
     * If the library hasn't been loaded yet, forces a load of the library. Otherwise forces a
     * manual refresh of the library. Suspends until new data is available.
     */
    suspend fun refresh(full: Boolean = false) {
        hadFirstRefresh = true
        if (full) fullRebuild.set(true)
        // The first scan may still be running, and a cached snapshot is not
        // that scan. Wait until the scan started by this request finishes.
        val id = refreshRequest.incrementAndGet()
        manualRefreshTrigger.emit(Unit)
        refreshCompleted.first { it >= id }
    }
}
