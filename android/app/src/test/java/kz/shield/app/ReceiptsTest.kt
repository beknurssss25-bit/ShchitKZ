package kz.shield.app

import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.widget.EditText
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONObject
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

fun fixture(name: String): String =
    ReceiptsTest::class.java.classLoader!!.getResource("receipts/$name.json")!!.readText()

/** Чеки v2.3: ссылки, домены, история, ручной ввод, буфер, QR со скриншота, «Поделиться», СМС/уведомления. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShieldApp::class)
class ReceiptsTest {
    private lateinit var c: Context
    private val sms = "Kaspi.kz: Вам перевели 15 000 ₸. Чек: https://kaspi.kz/receipt/7f3a9c21"
    private val fakeSms = "Kaspi: перевод 15 000 ₸ приостановлен. Подтвердите чек: https://kaspi-kz.top/receipt/7f3a9c21"

    @Before fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        S.lang = "ru"; Prefs.setLang(c, "ru")
        ReceiptStore.clear(c)
        Prefs.setServerUrl(c, "http://127.0.0.1:9") // закрытый порт: «нет сети»
        Prefs.setAutoServer(c, false)
    }

    private fun idleUntil(ms: Long = 8000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (cond()) return true
            Thread.sleep(25)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return cond()
    }

    private fun texts(v: android.view.View) = v.allViews().filterIsInstance<TextView>().map { it.text.toString() }

    // ---------- домены ----------
    @Test fun officialAndLookalikeDomains() {
        listOf("https://kaspi.kz/receipt/1", "https://pay.kaspi.kz/x", "https://KASPI.KZ/a", "kaspi.kz/r/1").forEach {
            assertEquals(it, "official", KaspiLink.classify(KaspiLink.extract(it)!!).verdict)
        }
        listOf("kaspi-kz.com", "kaspl.kz", "kasp1.kz", "kaspi.kz.secure-pay.top", "my-kaspi.xyz", "kaspii.kz",
            "xn--kspi-5ve.kz", "kаspi.kz", "kaspi.com").forEach {
            assertEquals(it, "lookalike", KaspiLink.classify("https://$it/receipt/1").verdict)
        }
        assertEquals("lookalike", KaspiLink.classify("https://kaspi.kz:8443/x").verdict)
        assertFalse(KaspiLink.classify("https://kaspi.kz@evil.top/x").verdict == "official")
        assertEquals("other", KaspiLink.classify("https://example.com/x").verdict)
        assertTrue(KaspiLink.classify("https://bit.ly/abc").short)
    }

    @Test fun linkFromSmsText() {
        assertEquals("https://kaspi.kz/receipt/7f3a9c21", KaspiLink.extract(sms))   // не «Kaspi.kz:» из подписи
        assertEquals("https://kaspi.kz/r/123", KaspiLink.extract("чек тут: kaspi.kz/r/123."))
        assertNull(KaspiLink.extract("нет ссылок, только 15.000 тг"))
        // Обычные ссылки из СМС не считаются чеками и не уходят на сервер.
        assertNull(KaspiLink.candidate("Скидки до 50%: https://shop.example.com/sale"))
        assertNotNull(KaspiLink.candidate(fakeSms))
    }

    @Test fun offlineVerdictNeverInventsFields() {
        val ok = KaspiLink.offline(sms)
        assertEquals("yellow", ok.getString("level")); assertEquals("official", ok.getString("verdict"))
        assertEquals(0, ok.getJSONObject("fields").length())
        val bad = KaspiLink.offline(fakeSms)
        assertEquals("red", bad.getString("level")); assertTrue(bad.getJSONArray("reasons").getString(0).contains("kaspi-kz.top"))
        assertEquals("no_link", KaspiLink.offline("привет").getString("verdict"))
    }

    // ---------- история ----------
    @Test fun storeNewestFirstLimitAndRecent() {
        ReceiptStore.add(c, "sms", JSONObject(fixture("sms_green_ru")), now = 1000)
        ReceiptStore.add(c, "manual", JSONObject(fixture("manual_yellow_ru")), now = 2000)
        val all = ReceiptStore.all(c)
        assertEquals("manual", all[0].source); assertEquals("15 000 ₸", all[1].amount); assertEquals("Айгерим С.", all[1].recipient)
        assertEquals("QR90417735", all[1].number)
        assertNotNull(ReceiptStore.recent(c, "https://kaspi.kz/receipt/5c0d2e9a", now = 2000 + 60_000))
        assertNull(ReceiptStore.recent(c, "https://kaspi.kz/receipt/5c0d2e9a", now = 2000 + 11 * 60_000))
        for (i in 0 until 310) ReceiptStore.add(c, "qr", JSONObject().put("url", "https://kaspi.kz/r/$i").put("level", "yellow"))
        assertEquals(ReceiptStore.LIMIT, ReceiptStore.all(c).size)
    }

    @Test fun corruptStoreStartsClean() {
        File(c.filesDir, "receipts.json").writeText("{не json")
        assertTrue(ReceiptStore.all(c).isEmpty())
        assertNotNull(ReceiptStore.add(c, "sms", JSONObject(fixture("sms_red_ru"))))
        assertEquals(1, ReceiptStore.all(c).size)
    }

    // ---------- конвейер ----------
    @Test fun pipelineUsesServerAndSavesSource() {
        TestServer(200, fixture("sms_green_ru")).use { srv ->
            Prefs.setServerUrl(c, srv.url)
            val (j, e) = ReceiptCheck.run(c, sms, "sms")
            assertEquals("green", j.getString("level")); assertEquals(1, srv.hits.get())
            assertEquals("sms", e!!.source); assertEquals("15 000 ₸", e.amount); assertEquals("kaspi.kz", e.host)
        }
    }

    @Test fun pipelineWithoutServerGivesDomainVerdictOnly() {
        val (j, e) = ReceiptCheck.run(c, fakeSms, "sms")
        assertEquals("red", j.getString("level")); assertTrue(j.optBoolean("offline"))
        assertEquals("lookalike", e!!.verdict); assertEquals("", e.amount)
        val (j2, _) = ReceiptCheck.run(c, sms, "push")
        assertEquals("yellow", j2.getString("level"))
        assertEquals(2, ReceiptStore.all(c).size)
    }

    @Test fun intakeDeduplicatesAndNotifies() {
        TestServer(200, fixture("sms_red_ru")).use { srv ->
            Prefs.setServerUrl(c, srv.url)
            val e = ReceiptIntake.handle(c, fakeSms, "sms")
            assertNotNull(e)
            assertNull(ReceiptIntake.handle(c, fakeSms, "push"))          // та же ссылка из уведомления — не дублируем
            assertNull(ReceiptIntake.handle(c, "Акция: https://shop.example.com", "sms")) // не ссылка на чек — не трогаем
            assertEquals(1, srv.hits.get())
            val nm = c.getSystemService(NotificationManager::class.java)
            val n = shadowOf(nm).allNotifications.last()
            assertEquals(S.t("rn_red"), n.extras.getCharSequence("android.title").toString())
            assertEquals(e!!.id, shadowOf(n.contentIntent).savedIntent.getLongExtra("receipt_id", -1))
        }
    }

    @Test fun packageHasNoSmsOrNotificationListener() {
        val pm = c.packageManager
        val pi = pm.getPackageInfo(c.packageName, android.content.pm.PackageManager.GET_PERMISSIONS
            or android.content.pm.PackageManager.GET_SERVICES or android.content.pm.PackageManager.GET_RECEIVERS)
        val perms = pi.requestedPermissions?.toList().orEmpty()
        assertFalse(perms.any { it.contains("SMS") || it.contains("QUERY_ALL_PACKAGES") })
        assertTrue(pi.receivers.orEmpty().none { it.name.endsWith("SmsReceiptReceiver") })
        assertTrue(pi.services.orEmpty().none { it.name.endsWith("ReceiptNotificationListener") })
    }

    // ---------- экран «Проверить чек» ----------
    @Test fun manualLinkGoesThroughPipelineAndIsSavedAsManual() {
        TestServer(200, fixture("sms_green_ru")).use { srv ->
            Prefs.setServerUrl(c, srv.url)
            val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
            val root = a.window.decorView
            root.allViews().filterIsInstance<EditText>().first().setText("https://kaspi.kz/receipt/7f3a9c21")
            root.button(S.t("rc2_check_link"))!!.performClick()
            assertTrue(idleUntil { ReceiptStore.all(c).isNotEmpty() && texts(root).contains("15 000 ₸") })
            val e = ReceiptStore.all(c).first()
            assertEquals("manual", e.source); assertEquals(1, srv.hits.get())
            assertTrue(texts(root).contains(S.t("rc_saved")))
            assertTrue(texts(root).contains("Айгерим С."))
        }
    }

    @Test fun pasteButtonTakesLinkFromClipboard() {
        val cm = c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("sms", sms))
        val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
        a.window.decorView.button(S.t("rc_paste"))!!.performClick()
        assertEquals("https://kaspi.kz/receipt/7f3a9c21", a.window.decorView.allViews().filterIsInstance<EditText>().first().text.toString())
        assertTrue(ReceiptStore.all(c).isEmpty()) // вставка сама не проверяет
    }

    @Test fun emptyOrNoLinkShowsError() {
        val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
        val input = a.window.decorView.allViews().filterIsInstance<EditText>().first()
        a.window.decorView.button(S.t("rc2_check_link"))!!.performClick()
        assertEquals(S.t("rc_link_empty"), input.error?.toString())
        input.setText("просто текст")
        a.window.decorView.button(S.t("rc2_check_link"))!!.performClick()
        assertEquals(S.t("rc_no_link"), input.error?.toString())
        assertTrue(ReceiptStore.all(c).isEmpty())
    }

    @Test fun qrFromScreenshotUsesLinkPipeline() {
        TestServer(200, fixture("qr_green_ru")).use { srv ->
            Prefs.setServerUrl(c, srv.url)
            val shot = screenshotWithQr("https://kaspi.kz/receipt/b81e4d07")
            val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
            assertEquals("https://kaspi.kz/receipt/b81e4d07", a.decodeQr(shot))
            a.onBitmap(shot)
            assertTrue(idleUntil { ReceiptStore.all(c).isNotEmpty() })
            assertEquals("qr", ReceiptStore.all(c).first().source)
            assertTrue(idleUntil { texts(a.window.decorView).contains("4 990 ₸") })
        }
    }

    @Test fun incomingExtrasCheckAndStoredResultReopens() {
        TestServer(200, fixture("sms_red_ru")).use { srv ->
            Prefs.setServerUrl(c, srv.url)
            val i = Intent(c, ReceiptCheckActivity::class.java).putExtra("text", fakeSms).putExtra("source", "share")
            val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java, i).setup().get()
            assertTrue(idleUntil { ReceiptStore.all(c).isNotEmpty() })
            assertEquals("share", ReceiptStore.all(c).first().source)
            a.finish()
        }
        Prefs.setServerUrl(c, "http://127.0.0.1:9")
        val id = ReceiptStore.all(c).first().id
        val b = Robolectric.buildActivity(ReceiptCheckActivity::class.java, Intent(c, ReceiptCheckActivity::class.java).putExtra("receipt_id", id)).setup().get()
        val t = texts(b.window.decorView)
        assertTrue(t.contains(S.t("rcpt_red"))); assertTrue(t.contains(S.t("rc_f_none_fake")))
        assertEquals(1, ReceiptStore.all(c).size) // повторный показ не создаёт запись
    }

    @Test fun sharedKaspiTextOpensReceiptScreen() {
        val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, sms)
        val a = Robolectric.buildActivity(LinkCheckActivity::class.java, i).setup().get()
        val next = shadowOf(a).nextStartedActivity
        assertEquals(ReceiptCheckActivity::class.java.name, next.component!!.className)
        assertEquals("share", next.getStringExtra("source"))
        // обычная ссылка по-прежнему проверяется на экране ссылок
        val j = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "https://example.com")
        val b = Robolectric.buildActivity(LinkCheckActivity::class.java, j).setup().get()
        assertNull(shadowOf(b).nextStartedActivity)
        // настоящий kaspi.kz без признаков чека (магазин) — тоже экран ссылок; подделка — экран чека
        assertNull(KaspiLink.receiptLike("Проверь https://kaspi.kz/shop"))
        assertNotNull(KaspiLink.receiptLike("Проверь https://kaspl.kz/shop"))
    }

    @Test fun historyHasReceiptsTab() {
        ReceiptStore.add(c, "sms", JSONObject(fixture("sms_green_ru")))
        ReceiptStore.add(c, "sms", JSONObject(fixture("sms_red_ru")))
        val a = Robolectric.buildActivity(CallHistoryActivity::class.java, Intent(c, CallHistoryActivity::class.java).putExtra("tab", "receipts")).setup().get()
        val rv = a.window.decorView.allViews().filterIsInstance<RecyclerView>().first()
        assertEquals(2, rv.adapter!!.itemCount)
        val tabCalls = a.window.decorView.allViews().filterIsInstance<TextView>().first { it.text.toString().startsWith(S.t("htab_calls")) }
        tabCalls.performClick(); shadowOf(Looper.getMainLooper()).idle()
        assertEquals(CallHistory.all(c).size, rv.adapter!!.itemCount)
        val tabR = a.window.decorView.allViews().filterIsInstance<TextView>().first { it.text.toString().startsWith(S.t("htab_receipts")) }
        assertEquals(S.t("htab_receipts") + " · 2", tabR.text.toString())
    }

    @Test fun settingsHaveNoSmsOrNotificationToggle() {
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val t = texts(a.window.decorView)
        assertFalse(t.contains(S.t("rc_sms_switch"))); assertFalse(t.contains(S.t("rc_push_btn")))
        assertFalse(t.contains(S.t("rc_settings")))
    }

    @Test fun kazakhStringsPresent() {
        val keys = listOf("rc_link_label", "rc_paste", "rc_saved", "rc_data", "rc_f_amount", "rcpt_red", "rcpt_green", "rsrc_manual",
            "rsrc_sms", "rn_red", "htab_receipts", "rh_empty", "rc_lookalike")
        S.lang = "ru"; val ru = keys.map { S.t(it) }
        S.lang = "kk"; val kk = keys.map { S.t(it) }
        S.lang = "ru"
        keys.indices.forEach { i -> assertTrue(keys[i], kk[i] != keys[i] && (kk[i] != ru[i] || keys[i] == "rsrc_sms")) }
        assertEquals("вручную", ru[keys.indexOf("rsrc_manual")])
    }

    companion object {
        /** Имитация скриншота чека: серый фон, белая карточка и QR в ней. */
        fun screenshotWithQr(content: String, w: Int = 720, h: Int = 1280): Bitmap {
            val m = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 360, 360)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.rgb(236, 239, 244))
            val ox = (w - 360) / 2; val oy = 520
            for (x in 0 until 400) for (y in 0 until 400) bmp.setPixel(ox - 20 + x, oy - 20 + y, Color.WHITE)
            for (x in 0 until 360) for (y in 0 until 360) if (m[x, y]) bmp.setPixel(ox + x, oy + y, Color.BLACK)
            return bmp
        }
    }
}
