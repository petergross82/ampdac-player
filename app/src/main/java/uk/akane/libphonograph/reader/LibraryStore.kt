/*
 *     Copyright (C) 2026 The Gramophone authors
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

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Parcel
import android.util.Log
import androidx.media3.common.MediaItem

/**
 * On-disk library snapshot and parsed CUE text. Android SQLite only.
 * A song row is the MediaItem bundle, including local URI, clipping and extras.
 */
internal object LibraryStore {
    private const val TAG = "LibraryStore"
    private const val DB_NAME = "library.db"
    private const val DB_VERSION = 1

    data class FileStamp(
        val modified: Long,
        val size: Long,
        val storeId: Long,
    )

    data class Snapshot(
        val songs: List<MediaItem>,
        val hidden: List<MediaItem>,
        val files: Map<String, FileStamp>,
    )

    private val lock = Any()
    private var helper: Helper? = null
    @Volatile
    private var lastStamps: Map<String, FileStamp> = emptyMap()

    fun rememberStamps(stamps: Map<String, FileStamp>) {
        lastStamps = stamps
    }

    fun stamps(): Map<String, FileStamp> = lastStamps

    fun attach(context: Context) {
        synchronized(lock) {
            if (helper == null) {
                helper = Helper(context.applicationContext)
            }
        }
    }

    fun fingerprint(
        minSongLengthSeconds: Long,
        blackList: Set<String>,
        whiteList: Set<String>,
        enhancedCovers: Boolean?,
        cueAccess: String,
    ): String {
        return buildString {
            append(minSongLengthSeconds)
            append("|c=")
            append(enhancedCovers)
            append("|b=")
            blackList.sorted().forEach {
                append(it)
                append('\u0001')
            }
            append("|w=")
            whiteList.sorted().forEach {
                append(it)
                append('\u0001')
            }
            append("|cue=")
            append(cueAccess)
        }
    }

    fun load(fingerprint: String): Snapshot? {
        val db = database() ?: return null
        synchronized(lock) {
            return try {
                db.rawQuery("SELECT fingerprint FROM meta WHERE id = 1", null).use { cursor ->
                    if (!cursor.moveToFirst() || cursor.getString(0) != fingerprint) return null
                }
                val songs = ArrayList<MediaItem>()
                val hidden = ArrayList<MediaItem>()
                db.rawQuery("SELECT listed, blob FROM songs ORDER BY pos", null).use { cursor ->
                    while (cursor.moveToNext()) {
                        val item = unmarshall(cursor.getBlob(1))
                        if (cursor.getInt(0) != 0) songs.add(item) else hidden.add(item)
                    }
                }
                if (songs.isEmpty() && hidden.isEmpty()) return null
                val files = HashMap<String, FileStamp>()
                db.rawQuery("SELECT path, modified, size, store_id FROM files", null).use { cursor ->
                    while (cursor.moveToNext()) {
                        files[cursor.getString(0)] = FileStamp(
                            cursor.getLong(1),
                            cursor.getLong(2),
                            cursor.getLong(3),
                        )
                    }
                }
                Snapshot(songs, hidden, files)
            } catch (error: Throwable) {
                Log.w(TAG, "failed to load library snapshot", error)
                null
            }
        }
    }

    fun save(
        fingerprint: String,
        songs: List<MediaItem>,
        hidden: List<MediaItem>,
        files: Map<String, FileStamp>,
    ) {
        val db = database() ?: return
        synchronized(lock) {
            db.beginTransaction()
            try {
                db.delete("songs", null, null)
                db.delete("files", null, null)
                db.delete("meta", null, null)
                var pos = 0
                for (song in songs) insertSong(db, pos++, listed = 1, song)
                for (song in hidden) insertSong(db, pos++, listed = 0, song)
                for ((path, stamp) in files) {
                    val values = ContentValues()
                    values.put("path", path)
                    values.put("modified", stamp.modified)
                    values.put("size", stamp.size)
                    values.put("store_id", stamp.storeId)
                    db.insert("files", null, values)
                }
                val meta = ContentValues()
                meta.put("id", 1)
                meta.put("fingerprint", fingerprint)
                meta.put("saved_at", System.currentTimeMillis())
                db.insert("meta", null, meta)
                db.setTransactionSuccessful()
                Log.i(TAG, "saved ${songs.size} tracks, ${files.size} files")
            } catch (error: Throwable) {
                Log.w(TAG, "failed to save library snapshot", error)
            } finally {
                db.endTransaction()
            }
        }
    }

    fun cueText(path: String, size: Long, mtime: Long): String? {
        val db = database() ?: return null
        synchronized(lock) {
            return try {
                db.rawQuery(
                    "SELECT body FROM cues WHERE path = ? AND size = ? AND mtime = ?",
                    arrayOf(path, size.toString(), mtime.toString()),
                ).use { cursor ->
                    if (!cursor.moveToFirst()) null
                    else String(cursor.getBlob(0), Charsets.UTF_8)
                }
            } catch (error: Throwable) {
                Log.w(TAG, "failed to read cue cache $path", error)
                null
            }
        }
    }

    fun putCue(path: String, size: Long, mtime: Long, text: String) {
        val db = database() ?: return
        synchronized(lock) {
            try {
                val values = ContentValues()
                values.put("path", path)
                values.put("size", size)
                values.put("mtime", mtime)
                values.put("body", text.toByteArray(Charsets.UTF_8))
                db.insertWithOnConflict("cues", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            } catch (error: Throwable) {
                Log.w(TAG, "failed to cache cue $path", error)
            }
        }
    }

    fun clearCues() {
        val db = database() ?: return
        synchronized(lock) {
            try {
                db.delete("cues", null, null)
            } catch (error: Throwable) {
                Log.w(TAG, "failed to clear cue cache", error)
            }
        }
    }

    private fun insertSong(db: SQLiteDatabase, pos: Int, listed: Int, song: MediaItem) {
        val values = ContentValues()
        values.put("pos", pos)
        values.put("listed", listed)
        values.put("blob", marshall(song))
        db.insert("songs", null, values)
    }

    private fun marshall(song: MediaItem): ByteArray {
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(song.toBundleIncludeLocalConfiguration())
            return parcel.marshall()
        } finally {
            parcel.recycle()
        }
    }

    private fun unmarshall(bytes: ByteArray): MediaItem {
        val parcel = Parcel.obtain()
        try {
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            val bundle = parcel.readBundle(MediaItem::class.java.classLoader)
                ?: throw IllegalStateException("empty media item bundle")
            bundle.classLoader = MediaItem::class.java.classLoader
            return MediaItem.fromBundle(bundle)
        } finally {
            parcel.recycle()
        }
    }

    private fun database(): SQLiteDatabase? {
        synchronized(lock) {
            return try {
                helper?.writableDatabase
            } catch (error: Throwable) {
                Log.w(TAG, "library database unavailable", error)
                null
            }
        }
    }

    private class Helper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE meta (id INTEGER PRIMARY KEY CHECK (id = 1), " +
                    "fingerprint TEXT NOT NULL, saved_at INTEGER NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE songs (pos INTEGER PRIMARY KEY, listed INTEGER NOT NULL, blob BLOB NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE files (path TEXT PRIMARY KEY, modified INTEGER NOT NULL, " +
                    "size INTEGER NOT NULL, store_id INTEGER NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE cues (path TEXT PRIMARY KEY, size INTEGER NOT NULL, " +
                    "mtime INTEGER NOT NULL, body BLOB NOT NULL)"
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS meta")
            db.execSQL("DROP TABLE IF EXISTS songs")
            db.execSQL("DROP TABLE IF EXISTS files")
            db.execSQL("DROP TABLE IF EXISTS cues")
            onCreate(db)
        }
    }
}
