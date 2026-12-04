package kz.shield.app

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns

/** 2.4.6: чтение фото/видео/голосовых для отправки на сервер (без перекодирования — метаданные важны). */
object MediaFile {
    const val MAX_IMAGE = 15 * 1024 * 1024
    const val MAX_VIDEO = 40 * 1024 * 1024
    const val MAX_VOICE = 20 * 1024 * 1024

    val VOICE_EXT = setOf("opus", "ogg", "oga", "m4a", "mp3", "wav", "aac", "amr", "3gp", "mp4", "webm", "flac")

    fun displayName(cr: ContentResolver, uri: Uri): String? = try {
        cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Throwable) { null }

    fun mime(cr: ContentResolver, uri: Uri): String = try { cr.getType(uri) } catch (_: Throwable) { null } ?: ""

    /** Тип по сигнатуре файла: image / video / audio / unknown. */
    fun sniff(head: ByteArray?, mime: String = "", name: String = ""): String {
        val h = head ?: ByteArray(0)
        fun at(i: Int, s: String) = h.size >= i + s.length && String(h, i, s.length, Charsets.ISO_8859_1) == s
        if (h.size >= 3 && h[0] == 0xFF.toByte() && h[1] == 0xD8.toByte() && h[2] == 0xFF.toByte()) return "image"
        if (at(1, "PNG") || at(0, "GIF8") || (at(0, "RIFF") && at(8, "WEBP"))) return "image"
        if (at(4, "ftypheic") || at(4, "ftypheix") || at(4, "ftypmif1") || at(4, "ftypavif")) return "image"
        if (at(0, "OggS") || at(0, "ID3") || at(0, "#!AMR") || (at(0, "RIFF") && at(8, "WAVE")) || at(0, "fLaC")) return "audio"
        if (h.size >= 2 && h[0] == 0xFF.toByte() && (h[1].toInt() and 0xE0) == 0xE0) return "audio"   // MP3/AAC кадр
        if (at(4, "ftypM4A") || at(4, "ftypM4B")) return "audio"
        if (at(4, "ftyp") || (h.size >= 4 && h[0] == 0x1A.toByte() && h[1] == 0x45.toByte() && h[2] == 0xDF.toByte() && h[3] == 0xA3.toByte())) {
            return if (mime.startsWith("audio/")) "audio" else "video"
        }
        val m = mime.lowercase()
        if (m.startsWith("image/")) return "image"
        if (m.startsWith("video/")) return "video"
        if (m.startsWith("audio/") || m == "application/ogg") return "audio"
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg", "png", "webp", "heic", "gif" -> "image"
            "mp4", "mov", "m4v", "webm", "mkv", "3gp" -> "video"
            in VOICE_EXT -> "audio"
            else -> "unknown"
        }
    }

    fun read(cr: ContentResolver, uri: Uri, limit: Int): ByteArray? = ReceiptFile.readBytes(cr, uri, limit)

    /** Имя для сервера: оставляем расширение (ffmpeg и подсказки), убираем лишнее. */
    fun safeName(name: String?, fallback: String): String {
        val n = (name ?: "").replace(Regex("[\\r\\n\"/\\\\]"), "_").trim()
        return if (n.isEmpty()) fallback else n.takeLast(80)
    }
}
