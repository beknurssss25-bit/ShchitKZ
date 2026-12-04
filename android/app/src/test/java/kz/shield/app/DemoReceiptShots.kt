package kz.shield.app

import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Реальные экраны v2.3 (чеки Kaspi) для демо-видео. Запуск: ./gradlew testDebugUnitTest --tests '*DemoReceiptShots'
 * Ответы сервера — фикстуры, полученные настоящей функцией сервера на вымышленных страницах (demo/make_receipt_fixtures.py).
 * Снимки и тексты уведомлений: app/build/demo (r*.png, r*_notif.json).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w412dp-h892dp-420dpi", application = ShieldApp::class)
class DemoReceiptShots {
    private val c: Context get() = ApplicationProvider.getApplicationContext()
    private val dir = File("build/demo").apply { mkdirs() }

    private fun idleUntil(ms: Long = 8000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idle(); if (cond()) break; Thread.sleep(25) }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Снимок; scrollTo — текст, до которого прокрутить экран (как пользователь пальцем). */
    private fun snap(name: String, act: Activity, scrollTo: String? = null, offsetDp: Int = 12) {
        val v = act.window.decorView
        val w = act.resources.displayMetrics.widthPixels
        val h = act.resources.displayMetrics.heightPixels
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, w, h)
        if (scrollTo != null) {
            val sv = v.allViews().filterIsInstance<ScrollView>().firstOrNull()
            val target = v.allViews().filterIsInstance<TextView>().firstOrNull { it.text.toString() == scrollTo }
            if (sv != null && target != null) {
                var y = 0; var cur: View = target
                while (cur !== sv && cur.parent is View) { y += cur.top; cur = cur.parent as View }
                sv.scrollTo(0, (y - Ui.dp(act, offsetDp)).coerceAtLeast(0))
                v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                v.layout(0, 0, w, h)
            }
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(bmp))
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        // центры кнопок (доли экрана) — чтобы «палец» в видео нажимал точно на настоящую кнопку
        val btns = JSONObject()
        v.allViews().filterIsInstance<com.google.android.material.button.MaterialButton>().forEach { b ->
            val loc = IntArray(2); b.getLocationInWindow(loc)
            btns.put(b.text.toString(), org.json.JSONArray().put((loc[0] + b.width / 2.0) / w).put((loc[1] + b.height / 2.0) / h))
        }
        File(dir, "${name}_buttons.json").writeText(btns.toString())
    }

    private fun reset() {
        S.lang = "ru"; Prefs.setLang(c, "ru"); Prefs.setAutoServer(c, false)
        ReceiptStore.clear(c); CallHistory.clear(c)
    }

    /** Тексты настоящего уведомления приложения — для макета баннера в видео. */
    private fun saveNotif(name: String) {
        val n = shadowOf(c.getSystemService(NotificationManager::class.java)).allNotifications.last()
        File(dir, "${name}_notif.json").writeText(JSONObject()
            .put("title", n.extras.getCharSequence("android.title").toString())
            .put("text", n.extras.getCharSequence("android.text").toString()).toString())
    }

    private fun open(id: Long) = Robolectric.buildActivity(ReceiptCheckActivity::class.java,
        Intent(c, ReceiptCheckActivity::class.java).putExtra("receipt_id", id)).setup().get()

    @Test fun scenes() {
        reset()
        // 1. СМС со ссылкой на настоящий чек Kaspi: обнаружено, проверено, сохранено.
        val sms = "Kaspi.kz: Вам перевели 15 000 ₸. Чек: https://kaspi.kz/receipt/7f3a9c21"
        val e1 = TestServer(200, fixture("sms_green_ru")).use { srv -> Prefs.setServerUrl(c, srv.url); ReceiptIntake.handle(c, sms, "sms")!! }
        saveNotif("r1")
        val a1 = open(e1.id)
        snap("r1_sms_top", a1)
        snap("r1_sms_result", a1, scrollTo = S.f("rc_saved_at", CallHistory.timeShort(e1.time), ReceiptStore.sourceText("sms")))

        // 2. Поддельная ссылка (kaspi-kz.top): красное предупреждение, сайт не открывается.
        val fake = "Kaspi: перевод 15 000 ₸ приостановлен. Подтвердите чек: https://kaspi-kz.top/receipt/7f3a9c21"
        val e2 = TestServer(200, fixture("sms_red_ru")).use { srv -> Prefs.setServerUrl(c, srv.url); ReceiptIntake.handle(c, fake, "sms")!! }
        saveNotif("r2")
        snap("r2_fake_result", open(e2.id), scrollTo = S.f("rc_saved_at", CallHistory.timeShort(e2.time), ReceiptStore.sourceText("sms")))

        // 3. QR со скриншота чека.
        TestServer(200, fixture("qr_green_ru")).use { srv ->
            Prefs.setServerUrl(c, srv.url)
            val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
            snap("r3_qr_before", a, scrollTo = S.t("rc2_extra").uppercase())
            a.onBitmap(ReceiptsTest.screenshotWithQr("https://kaspi.kz/receipt/b81e4d07"))
            idleUntil { a.window.decorView.allViews().filterIsInstance<TextView>().any { it.text.toString() == "4 990 ₸" } }
            snap("r3_qr_preview", a, scrollTo = S.t("rc2_extra").uppercase())
            snap("r3_qr_result", a, scrollTo = S.t("rc_data").uppercase(), offsetDp = 150)
        }

        // 4. Ссылка вручную: вставить и «Проверить».
        TestServer(200, fixture("manual_yellow_ru")).use { srv ->
            Prefs.setServerUrl(c, srv.url)
            val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
            snap("r4_manual_empty", a)
            a.window.decorView.allViews().filterIsInstance<EditText>().first().setText("https://kaspi.kz/receipt/5c0d2e9a")
            snap("r4_manual_typed", a)
            a.window.decorView.button(S.t("rc2_check_link"))!!.performClick()
            idleUntil { ReceiptStore.all(c).size >= 4 }
            snap("r4_manual_result", a, scrollTo = S.t("rc_link_label").uppercase())
        }

        // 5. История → Чеки.
        val h = Robolectric.buildActivity(CallHistoryActivity::class.java,
            Intent(c, CallHistoryActivity::class.java).putExtra("tab", "receipts")).setup().get()
        snap("r5_history", h)
    }
}
