package kz.shield.app

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** 2.5.6: QR убран с главного экрана; сервер недоступен — честная ошибка (не «нет QR» и не локальный вердикт); onBitmap идёт на сервер. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShieldApp::class)
class ReceiptRoutingTest {
    private lateinit var c: Context

    @Before fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        S.lang = "ru"; Prefs.setLang(c, "ru")
        ReceiptStore.clear(c)
        Prefs.setAutoServer(c, false); Servers.spaceUrl = ""
    }

    private fun texts(v: android.view.View) = v.allViews().filterIsInstance<TextView>().map { it.text.toString() }
    private fun idleUntil(ms: Long = 15000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idle(); if (cond()) return true; Thread.sleep(25) }
        shadowOf(Looper.getMainLooper()).idle(); return cond()
    }
    private val bad = listOf("В изображении нет QR-кода", "Суретте QR-код жоқ", "QR-код не найден", "QR табылмады", "отсканируйте QR")

    @Test fun mainScreenHasNoQrItem_butReceiptScreenKeepsOptionalScanner() {
        val m = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertFalse(texts(m.window.decorView).contains(S.t("m_qr")))
        assertTrue(texts(m.window.decorView).contains(S.t("m_receipt")))
        val r = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
        assertTrue(texts(r.window.decorView).any { it.contains(S.t("rc2_qr")) })
        val l = Robolectric.buildActivity(LinkCheckActivity::class.java).setup().get()
        assertTrue(texts(l.window.decorView).contains(S.t("m_qr")))
    }

    @Test fun shareTargetIsLabelledAsReceiptCheck() {
        assertEquals("Проверить чек Kaspi", c.getString(R.string.share_receipt_label))
        val send = Intent(Intent.ACTION_SEND).setType("image/jpeg")
        val ri = c.packageManager.queryIntentActivities(send, 0).filter { it.activityInfo.name.endsWith("ReceiptCheckActivity") }
        assertTrue("ReceiptCheckActivity принимает SEND", ri.isNotEmpty())
        assertEquals("Проверить чек Kaspi", ri.first().loadLabel(c.packageManager).toString())
        val pdf = Intent(Intent.ACTION_SEND).setType("application/pdf")
        assertTrue(c.packageManager.queryIntentActivities(pdf, 0).any { it.activityInfo.name.endsWith("ReceiptCheckActivity") })
    }

    @Test fun nonKaspiQrWithServerDown_showsHonestErrorAndRetry_noLocalVerdict() {
        for (lang in listOf("ru", "kk")) {
            S.lang = lang; Prefs.setLang(c, lang)
            Prefs.setServerUrl(c, "http://127.0.0.1:9")
            val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
            val shot = ReceiptsTest.screenshotWithQr("https://example.com/not-kaspi")
            val f = File(c.cacheDir, "nk.jpg"); f.outputStream().use { shot.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
            a.setChosen(android.net.Uri.fromFile(f), "photo")
            a.window.decorView.button(S.t("rc2_check"))!!.performClick()
            assertTrue(lang, idleUntil { texts(a.window.decorView).contains(S.t("rc2_srv_down")) })
            val t = texts(a.window.decorView)
            bad.forEach { m -> assertFalse(m, t.any { it.contains(m, true) }) }
            assertTrue(a.window.decorView.button(S.t("retry_check")) != null)
            assertTrue(ReceiptStore.all(c).isEmpty())
        }
        S.lang = "ru"
        assertEquals("Сервер недоступен: без сервера чек проверить нельзя, попробуйте ещё раз", S.t("rc2_srv_down"))
    }

    @Test fun onBitmapWithoutKaspiQr_goesToServer() {
        CaptureServer(String(ReceiptRoutingTest::class.java.classLoader!!.getResource("receipts/noqr_original_ru.json")!!.readBytes())).use { srv ->
            Prefs.setServerUrl(c, srv.url)
            val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
            a.onBitmap(ReceiptsTest.screenshotWithQr("https://example.com/not-kaspi"))
            assertTrue(idleUntil { texts(a.window.decorView).contains(S.t("rfile_noqr_ok")) })
            assertEquals("/check-receipt", srv.path.get())
            val t = texts(a.window.decorView)
            bad.forEach { m -> assertFalse(m, t.any { it.contains(m, true) }) }
        }
    }
}
