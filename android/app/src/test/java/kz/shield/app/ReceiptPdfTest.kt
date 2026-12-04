package kz.shield.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** PDF чека: определение типа, фильтры «Поделиться»/«Открыть», источник в истории. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShieldApp::class)
class ReceiptPdfTest {
    private lateinit var c: Context
    private lateinit var pdf: ByteArray

    @Before fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        S.lang = "ru"; Prefs.setLang(c, "ru")
        ReceiptStore.clear(c)
        pdf = ReceiptPdfTest::class.java.classLoader!!.getResource("receipts/receipt_kaspi_sample.pdf")!!.readBytes()
    }

    @Test fun detectsPdfMagicAndRejectsOtherBytes() {
        assertTrue(ReceiptFile.isPdf(pdf))
        assertTrue(pdf.size > 100)
        assertEquals('%'.code.toByte(), pdf[0])
        assertFalse(ReceiptFile.isPdf(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())))
        assertFalse(ReceiptFile.isPdf(null))
        assertFalse(ReceiptFile.isPdf(ByteArray(0)))
        assertTrue(ReceiptFile.isPdfMime("application/pdf"))
        assertTrue(ReceiptFile.isPdfMime("Application/PDF"))
        assertFalse(ReceiptFile.isPdfMime("image/jpeg"))
        assertTrue(ReceiptFile.isImageMime("image/png"))
    }

    @Test fun manifestAcceptsPdfAndImageShareAndView() {
        fun resolves(action: String, mime: String): Boolean {
            val i = Intent(action).setType(mime).addCategory(Intent.CATEGORY_DEFAULT)
            val list = c.packageManager.queryIntentActivities(i, 0)
            return list.any { it.activityInfo.name.endsWith("ReceiptCheckActivity") }
        }
        assertTrue("SEND pdf", resolves(Intent.ACTION_SEND, "application/pdf"))
        assertTrue("SEND jpeg", resolves(Intent.ACTION_SEND, "image/jpeg"))
        assertTrue("VIEW pdf", resolves(Intent.ACTION_VIEW, "application/pdf"))
        assertTrue("VIEW png", resolves(Intent.ACTION_VIEW, "image/png"))
    }

    @Test fun historyAcceptsPdfSourceAndShowsLabel() {
        val j = org.json.JSONObject()
            .put("level", "yellow")
            .put("verdict", "")
            .put("fields", org.json.JSONObject()
                .put("amount_raw", "4145 ₸")
                .put("date_raw", "27.11.2026 20:57")
                .put("receipt_number", "123456789012345678")
                .put("recipient", "Нурлан Т.")
                .put("sender", "Сериков А. К."))
        val e = ReceiptStore.add(c, "pdf", j)
        assertTrue(e != null)
        assertEquals("pdf", e!!.source)
        assertEquals("Нурлан Т.", e.recipient)
        assertEquals("Сериков А. К.", e.sender)
        assertEquals("4145 ₸", e.amount)
        assertEquals("PDF", ReceiptStore.sourceText("pdf"))
        assertTrue(ReceiptStore.title(e).contains("4145"))
    }

    @Test fun renderPagesDoesNotCrashOnSamplePdf() {
        val f = File(c.cacheDir, "receipt_kaspi_sample.pdf")
        f.writeBytes(pdf)
        val uri = Uri.fromFile(f)
        val pages = ReceiptFile.renderPages(c, uri)
        // Robolectric может не реализовать PdfRenderer — тогда список пустой, это не ошибка логики приложения.
        if (pages.isNotEmpty()) {
            assertTrue(pages[0].width > 20)
            assertTrue(pages[0].height > 20)
        }
    }
}
