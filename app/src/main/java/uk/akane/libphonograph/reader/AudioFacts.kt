package uk.akane.libphonograph.reader

import java.util.Locale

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
