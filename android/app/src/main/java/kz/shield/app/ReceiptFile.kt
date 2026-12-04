package kz.shield.app

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Чтение фото или PDF чека: определение типа, превью страниц PDF (PdfRenderer),
 * байты для отправки на сервер. Текст из PDF надёжнее извлекает сервер (pypdf).
 */
object ReceiptFile {
    const val PDF = "application/pdf"
    const val JPEG = "image/jpeg"
    const val MAX_BYTES = 8 * 1024 * 1024
    const val MAX_PAGES = 5

    fun isPdf(data: ByteArray?): Boolean =
        data != null && data.size >= 4 &&
            data[0] == '%'.code.toByte() && data[1] == 'P'.code.toByte() &&
            data[2] == 'D'.code.toByte() && data[3] == 'F'.code.toByte()

    fun isPdfMime(mime: String?): Boolean = mime?.lowercase()?.contains("pdf") == true

    fun mimeOf(cr: ContentResolver, uri: Uri, bytes: ByteArray? = null): String {
        val declared = try { cr.getType(uri) } catch (_: Throwable) { null }
        if (isPdf(bytes) || isPdfMime(declared)) return PDF
        return declared?.takeIf { it.startsWith("image/") } ?: JPEG
    }

    fun isImageMime(mime: String?): Boolean = mime?.lowercase()?.startsWith("image/") == true

    fun readBytes(cr: ContentResolver, uri: Uri, limit: Int = MAX_BYTES): ByteArray? = try {
        cr.openInputStream(uri)?.use { inp ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                total += n
                if (total > limit) return null
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    } catch (_: Throwable) { null }

    fun filename(cr: ContentResolver, uri: Uri, mime: String): String {
        val name = try {
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Throwable) { null }
        if (!name.isNullOrBlank()) return name
        return if (mime == PDF) "receipt.pdf" else "receipt.jpg"
    }

    /** Страницы PDF в битмапах (длинная сторона не больше maxDim). */
    fun renderPages(context: Context, uri: Uri, maxDim: Int = 1600): List<Bitmap> {
        val dir = File(context.cacheDir, "receipts").apply { mkdirs() }
        val tmp = File(dir, "in_${System.currentTimeMillis()}.pdf")
        try {
            context.contentResolver.openInputStream(uri)?.use { inp ->
                FileOutputStream(tmp).use { inp.copyTo(it) }
            } ?: return emptyList()
            val pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = PdfRenderer(pfd)
            val out = ArrayList<Bitmap>(renderer.pageCount)
            try {
                val n = minOf(renderer.pageCount, MAX_PAGES)
                for (i in 0 until n) {
                    val page = renderer.openPage(i)
                    try {
                        val w = page.width.coerceAtLeast(1)
                        val h = page.height.coerceAtLeast(1)
                        val k = maxDim.toFloat() / maxOf(w, h)
                        val bw = (w * k).toInt().coerceAtLeast(1)
                        val bh = (h * k).toInt().coerceAtLeast(1)
                        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(android.graphics.Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        out.add(bmp)
                    } finally { page.close() }
                }
            } finally {
                try { renderer.close() } catch (_: Throwable) { }
                try { pfd.close() } catch (_: Throwable) { }
            }
            return out
        } catch (_: Throwable) {
            return emptyList()
        } finally {
            try { tmp.delete() } catch (_: Throwable) { }
        }
    }
}
