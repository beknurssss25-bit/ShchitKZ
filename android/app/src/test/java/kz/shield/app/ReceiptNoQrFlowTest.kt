package kz.shield.app

import android.content.Context
import android.net.Uri
import android.os.Looper
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference

/** Мини-сервер, который ЗАПОМИНАЕТ запрос (путь, заголовки, тело) и отвечает заданным JSON. */
class CaptureServer(private val body: String) : AutoCloseable {
    private val ss = ServerSocket(0)
    val url get() = "http://127.0.0.1:${ss.localPort}"
    val path = AtomicReference<String>("")
    val contentType = AtomicReference<String>("")
    val requestBody = AtomicReference<ByteArray>(ByteArray(0))
    @Volatile var hits = 0
    @Volatile private var running = true

    init {
        Thread({
            while (running) {
                try {
                    val s = ss.accept()
                    Thread { handle(s) }.apply { isDaemon = true }.start()
                } catch (_: Exception) { if (!running) break }
            }
        }, "capture-server").apply { isDaemon = true }.start()
    }

    private fun readLine(i: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) { val x = i.read(); if (x < 0) return if (b.size() == 0) null else b.toString("ISO-8859-1"); if (x == '\n'.code) break; if (x != '\r'.code) b.write(x) }
        return b.toString("ISO-8859-1")
    }

    private fun handle(s: java.net.Socket) {
        try {
            s.use {
                val i = it.getInputStream()
                val first = readLine(i) ?: return
                var len = 0
                while (true) {
                    val l = readLine(i) ?: break
                    if (l.isEmpty()) break
                    if (l.startsWith("Content-Length:", true)) len = l.substringAfter(":").trim().toInt()
                    if (l.startsWith("Content-Type:", true)) contentType.set(l.substringAfter(":").trim())
                }
                val data = ByteArray(len); var off = 0
                while (off < len) { val n = i.read(data, off, len - off); if (n < 0) break; off += n }
                path.set(first.split(" ")[1]); requestBody.set(data); hits++
                if (path.get().startsWith("/health")) { reply(it, """{"ok":true}"""); return }
                reply(it, body)
            }
        } catch (_: Exception) { }
    }

    private fun reply(s: java.net.Socket, b: String) {
        val bytes = b.toByteArray()
        s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
        s.getOutputStream().write(bytes); s.getOutputStream().flush()
    }

    override fun close() { running = false; try { ss.close() } catch (_: Exception) { } }
}

/**
 * 2.5.3: чек Kaspi БЕЗ QR — главный сценарий. Выбрать PDF/фото → «Проверить чек» → запрос на /check-receipt →
 * жёлтый «Чек без QR…», а не ошибка про QR. Файлы — настоящие: receipt_original.pdf и его фото.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShieldApp::class)
class ReceiptNoQrFlowTest {
    private lateinit var c: Context

    @Before fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        S.lang = "ru"; Prefs.setLang(c, "ru")
        ReceiptStore.clear(c)
        Prefs.setAutoServer(c, false)
        Servers.spaceUrl = ""
    }

    private fun res(name: String): ByteArray = ReceiptNoQrFlowTest::class.java.classLoader!!.getResource("receipts/$name")!!.readBytes()
    private fun texts(v: android.view.View) = v.allViews().filterIsInstance<TextView>().map { it.text.toString() }
    private fun idleUntil(ms: Long = 15000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (cond()) return true
            Thread.sleep(25)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return cond()
    }
    private fun fileUri(name: String): Uri {
        val f = File(c.cacheDir, name); f.writeBytes(res(name)); return Uri.fromFile(f)
    }
    private val qrComplaints = listOf("В изображении нет QR-кода", "Суретте QR-код жоқ", "QR-код не найден", "QR табылмады", "отсканируйте QR")

    private fun pickAndCheck(name: String, url: String, lang: String = "ru"): Pair<ReceiptCheckActivity, List<String>> {
        S.lang = lang; Prefs.setLang(c, lang)
        Prefs.setServerUrl(c, url)
        val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
        a.setChosen(fileUri(name), "photo")
        a.window.decorView.button(S.t("rc2_check"))!!.performClick()
        assertTrue("результат не появился", idleUntil { texts(a.window.decorView).contains(S.t("rfile_noqr_ok")) })
        return a to texts(a.window.decorView)
    }

    @Test fun pdfWithoutQr_pickThenCheck_callsServer_andShowsYellowNoQr() {
        CaptureServer(String(res("noqr_original_ru.json"))).use { srv ->
            val (a, t) = pickAndCheck("receipt_original.pdf", srv.url)
            assertEquals("/check-receipt", srv.path.get())
            assertEquals(1, srv.hits)
            assertTrue(srv.contentType.get().startsWith("multipart/form-data"))
            val body = String(srv.requestBody.get(), Charsets.ISO_8859_1)
            assertTrue("PDF ушёл как есть", body.contains("%PDF"))
            assertTrue(body.contains("Content-Type: application/pdf"))
            assertTrue(body.contains(".pdf\""))
            assertTrue("id установки отправлен", body.contains("name=\"client_id\"") && body.contains(Prefs.deviceId(c)))
            // 2.5.4: заголовок именно чека, не «Подозрительная ссылка»
            assertFalse(t.any { it.contains("Подозрительная ссылка") || it.contains("Күдікті сілтеме") })
            assertTrue(t.contains(S.t("rfile_noqr_hint")))
            assertTrue(t.contains(S.t("rfile_noqr_ok")))
            assertTrue(t.any { it.contains("500") })           // сумма
            assertTrue(t.any { it.contains("Магжан") })        // магазин
            qrComplaints.forEach { m -> assertFalse(m, t.any { it.contains(m, ignoreCase = true) }) }
            assertEquals(1, ReceiptStore.all(c).size)
            assertEquals("pdf", ReceiptStore.all(c).first().source)
            assertEquals("yellow", ReceiptStore.all(c).first().result().optString("level"))
        }
    }

    @Test fun jpgPhotoWithoutQr_pickThenCheck_callsServer_andShowsYellowNoQr() {
        CaptureServer(String(res("noqr_original_ru.json"))).use { srv ->
            val (_, t) = pickAndCheck("receipt_original_photo1.jpg", srv.url)
            assertEquals("/check-receipt", srv.path.get())
            val body = srv.requestBody.get()
            assertTrue("JPEG ушёл на сервер", String(body, Charsets.ISO_8859_1).contains("Content-Type: image/jpeg"))
            assertTrue(body.size > 5000)
            assertTrue(t.contains(S.t("rfile_noqr_ok")))
            qrComplaints.forEach { m -> assertFalse(m, t.any { it.contains(m, ignoreCase = true) }) }
            assertEquals("photo", ReceiptStore.all(c).first().source)
        }
    }

    @Test fun kazakhUiToo() {
        CaptureServer(String(res("noqr_original_ru.json"))).use { srv ->
            val (_, t) = pickAndCheck("receipt_original.pdf", srv.url, "kk")
            qrComplaints.forEach { m -> assertFalse(m, t.any { it.contains(m, ignoreCase = true) }) }
        }
    }

    @Test fun checkWithoutFileAsksToPickOne_notForQr() {
        Prefs.setServerUrl(c, "http://127.0.0.1:9")
        val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
        a.window.decorView.button(S.t("rc2_check"))!!.performClick()
        val t = texts(a.window.decorView)
        assertTrue(t.contains(S.t("rc2_none")))
        assertFalse(t.any { it.contains("QR-код не", true) && it.contains("найден") })
    }

    @Test fun serverDownWithoutQr_neverBlamesMissingQr() {
        val a: ReceiptCheckActivity
        Prefs.setServerUrl(c, "http://127.0.0.1:9")
        a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
        a.setChosen(fileUri("receipt_original.pdf"), "photo")
        a.window.decorView.button(S.t("rc2_check"))!!.performClick()
        assertTrue(idleUntil { texts(a.window.decorView).contains(S.t("rc2_srv_down")) })
        val t = texts(a.window.decorView)
        qrComplaints.forEach { m -> assertFalse(m, t.any { it.contains(m, ignoreCase = true) }) }
        assertTrue(a.window.decorView.button(S.t("retry_check")) != null)
        assertTrue(ReceiptStore.all(c).isEmpty())
    }

    @Test fun screenTitleAndTextsDoNotRequireQr() {
        S.lang = "kk"
        assertEquals("Kaspi чекті тексеру (фото / PDF / скрин)", S.t("m_receipt"))
        S.lang = "ru"
        assertEquals("Проверка чека Kaspi (фото / PDF / скрин)", S.t("m_receipt"))
        val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
        val t = texts(a.window.decorView)
        assertTrue(t.contains(S.t("m_receipt")))
        assertTrue(t.contains(S.t("rc2_pick")) && t.contains(S.t("rc2_check")))
        assertTrue(S.t("rc2_intro").contains("QR-код не нужен"))
        assertTrue(S.t("rc2_qr").contains("необязательно"))
        S.lang = "kk"
        assertTrue(S.t("rc2_intro").contains("QR-код қажет емес"))
        assertTrue(S.t("rc2_qr").contains("міндетті емес"))
        // кнопка проверки файла — раньше сканера QR и ссылки
        val labels = a.window.decorView.allViews().filterIsInstance<com.google.android.material.button.MaterialButton>().map { it.text.toString() }
        S.lang = "ru"
        assertTrue(labels.indexOf(S.t("rc2_check")) in 0 until labels.indexOf(S.t("rc2_qr")))
    }

    /** Живая проверка: SHIELD_LIVE_URL=https://… (адрес из ntfy). Без переменной пропускается. */
    @Test fun liveServer_allOriginalSamples_noQrWording() {
        val live = System.getenv("SHIELD_LIVE_URL") ?: return
        val report = StringBuilder()
        for (name in listOf("receipt_original.pdf", "receipt_original_photo1.jpg", "receipt_original_photo2.jpg",
                            "receipt_original.png", "receipt_kaspi_sample.pdf")) {
            Prefs.setServerUrl(c, live)
            val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
            a.setChosen(fileUri(name), "photo")
            a.window.decorView.button(S.t("rc2_check"))!!.performClick()
            assertTrue(name, idleUntil(90000) { ReceiptStore.all(c).isNotEmpty() })
            idleUntil(500) { false }
            val t = texts(a.window.decorView)
            val e = ReceiptStore.all(c).first().result()
            val title = Ui.receiptFileTitle(e)
            assertTrue("$name headline $title", t.contains(title))
            assertFalse("$name: Подозрительная ссылка", t.any { it.contains("Подозрительная ссылка") })
            // слово «QR» допустимо только как часть номера чека («QR1890…»), не как текст про QR-код
            // (и статичные подсказки экрана: «QR не нужен» и кнопка необязательного сканера — это не результат проверки)
            val withoutNumbers = t.filter { it != S.t("rc2_intro") && !it.contains(S.t("rc2_qr")) }.map { it.replace(Regex("QR\\d+"), "") }
            assertFalse("$name mentions QR: " + withoutNumbers.filter { it.contains("QR", true) }, withoutNumbers.any { it.contains("QR", true) })
            qrComplaints.forEach { m -> assertFalse(m, t.any { it.contains(m, ignoreCase = true) }) }
            report.append("$name | ${e.optString("level")} | risk ${e.optInt("risk")} | $title | dup=${e.optJSONArray("findings")?.let { f -> (0 until f.length()).any { f.getJSONObject(it).optString("key").startsWith("dup") } }}\n")
            ReceiptStore.clear(c)
        }
        File("/workspace/shield_253_notes/live256.txt").writeText(report.toString())
    }
}
