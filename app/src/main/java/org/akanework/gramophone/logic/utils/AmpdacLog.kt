package org.akanework.gramophone.logic.utils

import android.app.Activity
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.core.content.FileProvider
import org.nift4.gramophone.hificore.AmpdacNative
import java.io.File
import java.io.FileOutputStream

/**
 * Persistent USB DAC transport log, same idea as yamusic-rs dac.txt:
 * timestamps, no account or track names, shareable as gramophone-dac.txt.
 */
object AmpdacLog {
    private const val TAG = "AmpdacLog"
    private const val HEADER =
        "USB DAC transport: permission, Play, claim, recover, libampdac. No tracks or serials."
    private const val MAX_BYTES = 256 * 1024
    private const val KEEP_BYTES = 192 * 1024
    private const val SHARE_NAME = "gramophone-dac.txt"

    private val lock = Any()
    @Volatile
    private var dir: File? = null

    fun init(context: android.content.Context) {
        val app = context.applicationContext
        dir = app.filesDir
        AmpdacNative.setLogSink { line -> log(line) }
        log("app start sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL}")
    }

    fun log(msg: String) {
        val clean = redact(msg)
        if (clean.isEmpty()) return
        android.util.Log.i(TAG, clean)
        val root = dir ?: return
        synchronized(lock) {
            try {
                root.mkdirs()
                val path = File(root, "dac.txt")
                if (path.isFile && path.length() > MAX_BYTES) {
                    val data = path.readBytes()
                    path.writeBytes(retainTail(data))
                }
                val fresh = !path.exists()
                FileOutputStream(path, true).bufferedWriter().use { out ->
                    if (fresh) out.appendLine(HEADER)
                    val t = System.currentTimeMillis() / 1000L
                    out.appendLine("[$t] $clean")
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun log(msg: String, error: Throwable) {
        log("$msg: ${error.javaClass.simpleName} ${error.message ?: ""}")
        error.stackTrace.forEach { frame -> log("  at $frame") }
    }

    fun caller(reason: String) {
        log(reason)
        Throwable(reason).stackTrace.drop(1).forEach { frame -> log("  at $frame") }
    }

    fun report(): String {
        val root = dir ?: return "DAC log is not ready yet.\n"
        val body = synchronized(lock) {
            val path = File(root, "dac.txt")
            if (path.isFile) path.readText() else ""
        }
        val lines = body.lineSequence()
            .map { redact(it) }
            .filter { it.isNotEmpty() }
            .toList()
        if (lines.isEmpty()) {
            return "USB DAC log is empty. Open the player, then press Play.\n"
        }
        return lines.joinToString("\n", postfix = "\n")
    }

    fun share(activity: Activity) {
        val text = report()
        val bytes = text.toByteArray(Charsets.UTF_8)
        val saved = saveDownloads(activity, bytes)
        val cache = File(activity.cacheDir, "DacLog").also { it.mkdirs() }
        val file = File(cache, SHARE_NAME)
        file.writeBytes(bytes)
        val uri = FileProvider.getUriForFile(
            activity,
            "${activity.packageName}.fileProvider",
            file
        )
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, SHARE_NAME)
            clipData = ClipData.newRawUri(SHARE_NAME, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val note = if (saved) {
            activity.getString(org.akanework.gramophone.R.string.dac_log_saved)
        } else {
            activity.getString(org.akanework.gramophone.R.string.dac_log_save_failed)
        }
        activity.runOnUiThread {
            Toast.makeText(activity, note, Toast.LENGTH_LONG).show()
            activity.startActivity(
                Intent.createChooser(
                    send,
                    activity.getString(org.akanework.gramophone.R.string.dac_log_share)
                )
            )
        }
    }

    private fun saveDownloads(activity: Activity, bytes: ByteArray): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val resolver = activity.contentResolver
                val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                resolver.delete(
                    collection,
                    MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                    arrayOf(SHARE_NAME)
                )
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, SHARE_NAME)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val item = resolver.insert(collection, values) ?: return false
                resolver.openOutputStream(item)?.use { it.write(bytes) } ?: return false
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(item, values, null, null)
                true
            } else {
                val downloads = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS
                )
                if (downloads == null || (!downloads.isDirectory && !downloads.mkdirs())) {
                    return false
                }
                FileOutputStream(File(downloads, SHARE_NAME)).use { it.write(bytes) }
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun retainTail(data: ByteArray): ByteArray {
        if (data.size <= MAX_BYTES) return data
        val from = (data.size - KEEP_BYTES).coerceAtLeast(0)
        var start = from
        while (start < data.size && data[start] != '\n'.code.toByte()) start++
        if (start < data.size) start++
        val header = (HEADER + "\n").toByteArray(Charsets.UTF_8)
        return header + data.copyOfRange(start, data.size)
    }

    private fun redact(input: String): String {
        val flat = input.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')
        return flat.split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
            .joinToString(" ") { token ->
                val low = token.lowercase()
                val hide = (token.contains('@') && token.contains('.')) ||
                    low.contains("/data/") ||
                    low.contains("/storage/") ||
                    low.contains("/sdcard/") ||
                    low.contains("/home/") ||
                    low.contains("/mnt/") ||
                    low.contains("serial=") ||
                    low.contains("iserial")
                if (hide) "[hidden]" else token
            }
    }
}
