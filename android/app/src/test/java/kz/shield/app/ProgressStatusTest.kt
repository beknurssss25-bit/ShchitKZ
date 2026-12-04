package kz.shield.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** 2.5.2: единый статус «Проверка запущена…» + этапы + секунды, блокировка кнопки, ошибка + «Проверить ещё раз». */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShieldApp::class)
class ProgressStatusTest {
    private lateinit var c: Context
    private val savedProber = AutoServer.prober

    @Before fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        S.lang = "ru"; Prefs.setLang(c, "ru")
        Prefs.setAutoServer(c, false)
        AutoServer.prober = { true }
    }

    @After fun tearDown() {
        AutoServer.prober = savedProber
        Servers.spaceUrl = Servers.defaultSpaceUrl()
        Prefs.setServerUrl(c, "")
        S.lang = "ru"
    }

    private fun texts(v: android.view.View): List<String> = v.allViews().filterIsInstance<TextView>().map { it.text.toString() }

    private fun waitUntil(ms: Long = 8000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (cond()) return
            Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun stagesFollowElapsedTime() {
        assertEquals("st_started", ProgressLogic.stageKey(ProgressLogic.VOICE, 0))
        assertEquals("st_upload", ProgressLogic.stageKey(ProgressLogic.VOICE, 1000))
        assertEquals("st_voice", ProgressLogic.stageKey(ProgressLogic.VOICE, 3000))
        assertEquals("st_transcribe", ProgressLogic.stageKey(ProgressLogic.VOICE, 60000))
        assertEquals("st_receipt", ProgressLogic.stageKey(ProgressLogic.RECEIPT, 5000))
        assertEquals("st_server", ProgressLogic.stageKey(ProgressLogic.SERVER, 0))
        assertEquals("7 с", ProgressLogic.elapsedText(7400))
        listOf(ProgressLogic.VOICE, ProgressLogic.VIDEO, ProgressLogic.IMAGE, ProgressLogic.RECEIPT, ProgressLogic.LINK,
            ProgressLogic.TEXT, ProgressLogic.NUMBER).forEach { assertEquals("st_started", it.first().second) }
    }

    @Test fun statusStringsInRussianAndKazakh() {
        val keys = listOf("st_started", "st_upload", "st_voice", "st_transcribe", "st_receipt", "st_image", "st_video", "st_link",
            "st_text", "st_number", "st_server", "st_qr", "st_elapsed", "st_failed", "st_conn_ok", "st_conn_fallback", "st_conn_fail",
            "va_title", "va_real", "va_ai", "va_unsure", "va_pct", "va_na", "va_disclaimer", "rc_noqr_title", "rc_f_merchant", "rc_f_items")
        for (lang in listOf("ru", "kk")) {
            S.lang = lang
            keys.forEach { k -> assertFalse("$lang:$k", S.t(k) == k || S.t(k).isBlank()) }
        }
        S.lang = "ru"; assertEquals("Проверка запущена…", S.t("st_started"))
        S.lang = "kk"; assertEquals("Тексеру басталды…", S.t("st_started"))
    }

    @Test fun withStatusShowsImmediatelyDisablesButtonAndRemovesWhenDone() {
        val a = Robolectric.buildActivity(TextCheckActivity::class.java).setup().get()
        val box = LinearLayout(a); val btn = Button(a)
        a.setContentView(LinearLayout(a).apply { addView(box); addView(btn) })
        val gate = java.util.concurrent.CountDownLatch(1)
        var got: Result<Int>? = null
        Run.withStatus(box, ProgressLogic.LINK, btn, work = { gate.await(); 42 }) { got = it }
        val st = Run.find(box)
        assertNotNull(st)
        assertEquals("Проверка запущена…", st!!.labelText())
        assertFalse(btn.isEnabled)
        gate.countDown()
        waitUntil { got != null }
        assertEquals(42, got!!.getOrNull())
        assertTrue(btn.isEnabled)
        assertNull(Run.find(box))
    }

    @Test fun withStatusFailureShowsErrorAndRetry() {
        val a = Robolectric.buildActivity(TextCheckActivity::class.java).setup().get()
        val box = LinearLayout(a)
        a.setContentView(box)
        var retried = 0; var done = false
        Run.withStatus<Int>(box, ProgressLogic.IMAGE, retry = { retried++ }, work = { throw java.io.IOException("boom") }) { done = true }
        waitUntil { done }
        val t = texts(box)
        assertTrue(t.any { it.startsWith("Проверка не удалась") })
        val retry = box.allViews().filterIsInstance<TextView>().first { it.text.toString() == S.t("retry_check") }
        (generateSequence(retry as android.view.View) { it.parent as? android.view.View }.first { it.hasOnClickListeners() }).performClick()
        assertEquals(1, retried)
    }

    @Test fun sharedVoiceNoteShowsStatusBeforeAnyWork() {
        TestServer(200, """{"available":true,"level":"green","risk":5,"transcript":"привет","voice_auth":{"label":"real","ai_percent":7}}""").use { srv ->
            srv.delayMs = 1500
            assertTrue(Prefs.setServerUrl(c, srv.url)); Servers.spaceUrl = ""
            val f = File(c.cacheDir, "PTT-1.opus").apply { writeBytes("OggS\u0000\u0002".toByteArray(Charsets.ISO_8859_1) + ByteArray(4000)) }
            val i = Intent(c, VoiceNoteActivity::class.java).setAction(Intent.ACTION_SEND).setType("audio/ogg")
                .putExtra(Intent.EXTRA_STREAM, Uri.fromFile(f))
            val a = Robolectric.buildActivity(VoiceNoteActivity::class.java, i).setup().get()
            // статус уже на экране сразу после открытия из «Поделиться» (до чтения файла и ответа сервера)
            val st = Run.find(a.window.decorView)
            assertNotNull(st)
            assertEquals("Проверка запущена…", st!!.labelText())
            waitUntil { Run.find(a.window.decorView) == null && texts(a.window.decorView).contains(S.t("va_real")) }
            assertNull(Run.find(a.window.decorView))
            assertTrue(texts(a.window.decorView).contains(S.t("va_real")))
        }
    }

    @Test fun sharedVideoShowsStatusThenVoiceCard() {
        TestServer(200, """{"level":"yellow","risk":40,"reasons_ru":[],"voice_auth":{"label":"unsure","ai_percent":55}}""").use { srv ->
            srv.delayMs = 1500
            assertTrue(Prefs.setServerUrl(c, srv.url)); Servers.spaceUrl = ""
            val f = File(c.cacheDir, "v.mp4").apply { writeBytes("\u0000\u0000\u0000\u0018ftypmp42".toByteArray(Charsets.ISO_8859_1) + ByteArray(4000)) }
            val i = Intent(c, MediaCheckActivity::class.java).setAction(Intent.ACTION_SEND).setType("video/mp4")
                .putExtra(Intent.EXTRA_STREAM, Uri.fromFile(f))
            val a = Robolectric.buildActivity(MediaCheckActivity::class.java, i).setup().get()
            assertNotNull(Run.find(a.window.decorView))
            waitUntil { texts(a.window.decorView).contains(S.t("va_unsure")) }
            assertNull(Run.find(a.window.decorView))
            assertTrue(texts(a.window.decorView).contains(S.f("va_pct", 55)))
        }
    }

    @Test fun voiceFailureShowsRetry() {
        TestServer(500, """{"detail":"x"}""").use { srv ->
            srv.delayMs = 1500
            assertTrue(Prefs.setServerUrl(c, srv.url)); Servers.spaceUrl = ""
            val f = File(c.cacheDir, "PTT-2.opus").apply { writeBytes("OggS\u0000\u0002".toByteArray(Charsets.ISO_8859_1) + ByteArray(4000)) }
            val i = Intent(c, VoiceNoteActivity::class.java).setAction(Intent.ACTION_SEND).setType("audio/ogg")
                .putExtra(Intent.EXTRA_STREAM, Uri.fromFile(f))
            val a = Robolectric.buildActivity(VoiceNoteActivity::class.java, i).setup().get()
            waitUntil(15000) { texts(a.window.decorView).contains(S.t("retry_check")) }
            assertTrue(texts(a.window.decorView).any { it.startsWith("Проверка не удалась") })
            assertTrue(texts(a.window.decorView).contains(S.t("retry_check")))
        }
    }

    @Test fun textCheckShowsStatusAndDisablesButton() {
        TestServer(200, """{"level":"green","risk":0}""").use { srv ->
            srv.delayMs = 1500
            assertTrue(Prefs.setServerUrl(c, srv.url)); Servers.spaceUrl = ""
            val i = Intent(c, TextCheckActivity::class.java).putExtra("text", "привет")
            val a = Robolectric.buildActivity(TextCheckActivity::class.java, i).setup().get()
            assertNotNull(Run.find(a.window.decorView))
            val btn = a.window.decorView.allViews().first { it.hasOnClickListeners() && it.contentDescription?.toString()?.contains(S.t("check")) == true || (it is TextView && it.text.toString() == S.t("check") && it.hasOnClickListeners()) }
            assertFalse(btn.isEnabled)
            waitUntil { Run.find(a.window.decorView) == null }
            assertTrue(btn.isEnabled)
        }
    }

    @Test fun linkCheckShowsStatus() {
        TestServer(200, """{"level":"green","risk":0,"url":"https://kaspi.kz"}""").use { srv ->
            srv.delayMs = 1500
            assertTrue(Prefs.setServerUrl(c, srv.url)); Servers.spaceUrl = ""
            val a = Robolectric.buildActivity(LinkCheckActivity::class.java, Intent(c, LinkCheckActivity::class.java).putExtra("qr", "https://kaspi.kz")).setup().get()
            val st = Run.find(a.window.decorView)
            assertNotNull(st); assertEquals("Проверка запущена…", st!!.labelText())
            waitUntil { Run.find(a.window.decorView) == null }
            assertNull(Run.find(a.window.decorView))
        }
    }

    @Test fun connStatusStates() {
        assertEquals("ok", ConnStatus.state(Result.success(JSONObject().put("features", JSONObject().put("voice_note", true)))))
        assertEquals("fallback", ConnStatus.state(Result.success(JSONObject().put("features", JSONObject().put("voice_note", false)))))
        assertEquals("fail", ConnStatus.state(Result.failure(java.io.IOException("x"))))
        assertEquals(S.t("st_conn_ok"), ConnStatus.text(Result.success(JSONObject())))
    }

    @Test fun voiceAuthParse() {
        val v = VoiceAuthUi.parse(JSONObject().put("voice_auth", JSONObject().put("label", "ai").put("ai_percent", 91)
            .put("label_ru", "Возможно ИИ-голос").put("label_kk", "ЖИ дауысы болуы мүмкін")))!!
        assertEquals("ai", v.label); assertEquals(91, v.percent); assertEquals("red", v.level); assertEquals("Возможно ИИ-голос", v.title)
        S.lang = "kk"
        assertEquals("ЖИ дауысы болуы мүмкін", VoiceAuthUi.parse(JSONObject().put("voice_auth", JSONObject().put("label", "ai").put("label_kk", "ЖИ дауысы болуы мүмкін")))!!.title)
        S.lang = "ru"
        // старый сервер: только voice_fake_score
        assertEquals("ai", VoiceAuthUi.parse(JSONObject().put("voice_fake_score", 91))!!.label)
        assertEquals("unsure", VoiceAuthUi.parse(JSONObject().put("voice_fake_score", 50))!!.label)
        assertEquals("real", VoiceAuthUi.parse(JSONObject().put("voice_fake_score", 10))!!.label)
        assertEquals("na", VoiceAuthUi.parse(JSONObject().put("voice_fake_score", JSONObject.NULL))!!.label)
        assertNull(VoiceAuthUi.parse(JSONObject()))
    }

    @Test fun receiptNoQrShowsYellowTitleAndFields() {
        val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
        a.showResult(JSONObject().put("level", "yellow").put("risk", 50).put("no_qr", true)
            .put("findings", org.json.JSONArray().put(JSONObject().put("level", "yellow").put("message_ru", "Чек без QR")))
            .put("fields", JSONObject().put("amount_raw", "15 000 ₸").put("merchant", "ТОО Магнум").put("receipt_number", "123456")))
        val t = texts(a.window.decorView)
        assertTrue(t.contains(S.t("rc_noqr_title")))
        assertTrue(t.any { it.contains("ТОО Магнум") })
    }

    @Test fun originalKaspiPayReceiptFieldsShown() {
        val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
        a.showResult(JSONObject().put("level", "yellow").put("risk", 45).put("no_qr", true)
            .put("findings", org.json.JSONArray())
            .put("fields", JSONObject().put("amount_raw", "500 ₸").put("date_raw", "02.12.2026 11:31")
                .put("receipt_number", "QR18904898020").put("merchant", "ИП Б.").put("shop_name", "Магжан")
                .put("buyer", "Б. Е.").put("payment_method", "с Kaspi Gold")))
        val t = texts(a.window.decorView)
        listOf(S.t("rc_noqr_title"), S.t("rc_f_shop"), "Магжан", "QR18904898020", "с Kaspi Gold", S.t("rc_f_buyer")).forEach {
            assertTrue(it, t.contains(it))
        }
        S.lang = "kk"
        assertEquals("Сауда нүктесі", S.t("rc_f_shop"))
    }
}
