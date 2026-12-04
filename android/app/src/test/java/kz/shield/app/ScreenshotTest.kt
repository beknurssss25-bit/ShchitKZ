package kz.shield.app

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Снимки экранов для README/жюри. Запуск: ./gradlew testDebugUnitTest  -> папку app/build/screenshots
 * Это НЕ настоящий телефон: Robolectric (нативная графика), шрифты и тени могут отличаться от реального устройства.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w412dp-h892dp-420dpi")
class ScreenshotLight : ShotBase("light")

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w412dp-h892dp-night-420dpi")
class ScreenshotDark : ShotBase("dark")

abstract class ShotBase(private val mode: String) {
    private fun shot(name: String, intent: Intent, cls: Class<out Activity>, lang: String = "ru") {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        Prefs.setLang(app, lang)
        val ac = Robolectric.buildActivity(cls, intent).setup()
        val act = ac.get()
        val v = act.window.decorView
        val w = act.resources.displayMetrics.widthPixels
        val h = act.resources.displayMetrics.heightPixels
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(bmp))
        val dir = File(System.getProperty("shots.dir") ?: "build/screenshots").apply { mkdirs() }
        File(dir, "${name}_$mode.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun alert(level: String, reasons: List<String>, extra: Intent.() -> Unit = {}) =
        Intent(ApplicationProvider.getApplicationContext(), AlertActivity::class.java)
            .putExtra("number", "+7 000 000 00 01").putExtra("level", level)
            .putStringArrayListExtra("reasons", ArrayList(reasons)).apply(extra)

    private fun notifMock(searching: Boolean, elapsed: Int): android.view.View {
        val c = ApplicationProvider.getApplicationContext<android.content.Context>()
        Ui.init(c)
        val card = android.widget.LinearLayout(c).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.parseColor(if (searching) "#E8EEF6" else "#FFFFFF"))
            setPadding(Ui.dp(c, 16), Ui.dp(c, 12), Ui.dp(c, 16), Ui.dp(c, 12))
        }
        val title = if (searching) S.f("num_checking_t", elapsed) else S.t("num_not_found")
        val sub = if (searching) S.t("num_checking_sub") else NumberPrefix.line("+77015551234")
        card.addView(Ui.text(c, "Щит KZ", 11f, true, Ui.MUTED))
        card.addView(Ui.text(c, "$title — +7 701 555 12 34", 16f, true))
        card.addView(Ui.text(c, sub, 13f, false, Ui.MUTED))
        if (searching) {
            card.addView(android.widget.ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal).apply {
                isIndeterminate = true
                layoutParams = android.widget.LinearLayout.LayoutParams(-1, Ui.dp(c, 4)).apply { topMargin = Ui.dp(c, 8) }
            })
        }
        return card
    }

    private fun shotView(name: String, view: android.view.View) {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        Prefs.setLang(app, "ru")
        val w = 412 * app.resources.displayMetrics.density.toInt().coerceAtLeast(3)
        val width = (412 * app.resources.displayMetrics.density).toInt()
        view.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED),
        )
        val h = view.measuredHeight.coerceAtLeast(200)
        view.layout(0, 0, width, h)
        val bmp = android.graphics.Bitmap.createBitmap(width, h, android.graphics.Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bmp))
        val dir = java.io.File(System.getProperty("shots.dir") ?: "build/screenshots").apply { mkdirs() }
        java.io.File(dir, "${name}_$mode.png").outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun main() = shot("01_main", Intent(), MainActivity::class.java)
    @Test fun mainKk() = shot("02_main_kk", Intent(), MainActivity::class.java, "kk")
    @Test fun alertRed() = shot("03_alert_red", alert("red", listOf("Номер в базе спама: 5 жалоб(ы). Это мошенник! Положите трубку.")), AlertActivity::class.java)
    @Test fun alertYellow() = shot("04_alert_yellow", alert("yellow", listOf("На номер есть 1 жалоба.")), AlertActivity::class.java)
    @Test fun alertGreen() = shot("05_alert_green", alert("clear", listOf()), AlertActivity::class.java)
    @Test fun alertSearching() = shot(
        "34_alert_searching",
        alert("checking", listOf()).putExtra("checking", true).putExtra("checkStart", System.currentTimeMillis() - 3000),
        AlertActivity::class.java,
    )
    @Test fun alertNotFound() = shot("35_alert_notfound", alert("clear", listOf("Международный номер")), AlertActivity::class.java)
    @Test fun alertFailed() = shot("36_alert_failed", alert("unknown", listOf("Скрытый номер")), AlertActivity::class.java)
    @Test fun alertSaved() = shot(
        "40_alert_saved",
        alert("saved", listOf()).putExtra("savedContact", true).putExtra("contactName", "Мама"),
        AlertActivity::class.java,
    )
    @Test fun alertRepeatScam() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        val now = System.currentTimeMillis()
        repeat(3) { i -> CallHistory.add(app, "+7 000 000 00 01", level = "red", source = "server", server = "ok", time = now - i * 1000L) }
        shot("37_alert_repeat", alert("red", listOf("Номер в базе спама: 5 жалоб.")), AlertActivity::class.java)
    }
    @Test fun notifSearchingMock() = shotView("38_notif_searching", notifMock(searching = true, elapsed = 3))
    @Test fun notifResultMock() = shotView("39_notif_result", notifMock(searching = false, elapsed = 0))

    @Test fun link() = shot("06_link", Intent(ApplicationProvider.getApplicationContext(), LinkCheckActivity::class.java), LinkCheckActivity::class.java)
    @Test fun family() = shot("07_family", Intent(), FamilyActivity::class.java)
    @Test fun drops() = shot("08_drops", Intent(), DropsActivity::class.java)
    @Test fun advice() = shot("09_advice", Intent(), AdviceActivity::class.java)
    @Test fun settings() = shot("10_settings", Intent(), SettingsActivity::class.java)
    @Test fun text() = shot("11_text", Intent(), TextCheckActivity::class.java)
    @Test fun blacklist() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        Blacklist.clear(app)
        Blacklist.add(app, "+70000000001")
        Blacklist.add(app, "8 701 555 12 34")
        Blacklist.add(app, "+7 777 000 00 02")
        shot("12_blacklist", Intent(), BlacklistActivity::class.java)
    }
    @Test fun receipt() = shot("13_receipt", Intent(), ReceiptCheckActivity::class.java)
    @Test fun media() = shot("30_media", Intent(), MediaCheckActivity::class.java)
    @Test fun voice() = shot("31_voice", Intent(), VoiceNoteActivity::class.java)
    @Test fun setup() = shot("32_phone_setup", Intent(), PhoneSetupActivity::class.java)
    @Test fun setupKk() = shot("33_phone_setup_kk", Intent(), PhoneSetupActivity::class.java, "kk")

    private fun seedHistory(app: android.content.Context) {
        CallHistory.clear(app); Blacklist.clear(app); Whitelist.clear(app); CrashLog.clear(app)
        val now = System.currentTimeMillis()
        Labels.set(app, "+70000000001", Label.SCAM)
        Labels.set(app, "+77015551234", Label.TRUSTED)
        CallHistory.add(app, "+70000000001", "call", "blacklist", "red", "skipped", auto = true, time = now - 4 * 60_000)
        CallHistory.add(app, "+77015551234", "call", "whitelist", "green", "skipped", time = now - 35 * 60_000)
        CallHistory.add(app, "+70000000005", "call", "server", "yellow", "ok", time = now - 2 * 3600_000)
        CallHistory.add(app, "+70000000007", "call", "server", "unknown", "http:530", time = now - 3 * 3600_000)
        CallHistory.add(app, "", "hidden", "hidden", "yellow", "skipped", time = now - 5 * 3600_000)
        CallHistory.add(app, "+70000000009", "call", "server", "unknown", "skipped", crash = "fatal", note = "java.lang.IllegalStateException", time = now - 26 * 3600_000)
        CallHistory.add(app, "+70000000003", "demo", "server", "red", "ok", time = now - 30 * 3600_000)
    }
    @Test fun history() {
        seedHistory(ApplicationProvider.getApplicationContext())
        shot("14_history", Intent(), CallHistoryActivity::class.java)
    }
    @Test fun historyKk() {
        seedHistory(ApplicationProvider.getApplicationContext())
        shot("15_history_kk", Intent(), CallHistoryActivity::class.java, "kk")
    }
    @Test fun historyEmpty() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        CallHistory.clear(app)
        shot("16_history_empty", Intent(), CallHistoryActivity::class.java)
    }
    @Test fun historyDetail() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        seedHistory(app)
        val e = CallHistory.all(app).first()
        shot("17_history_detail", Intent(app, CallDetailActivity::class.java).putExtra("id", e.id), CallDetailActivity::class.java)
    }
    @Test fun labelsScam() {
        seedHistory(ApplicationProvider.getApplicationContext())
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        Labels.set(app, "8 701 555 12 34", Label.SCAM); Labels.set(app, "+7 777 000 00 02", Label.SCAM)
        Labels.set(app, "+77015551234", Label.TRUSTED)
        shot("18_labels_scam", Intent(), BlacklistActivity::class.java)
    }
    @Test fun labelsTrusted() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        seedHistory(app); Labels.set(app, "+7 777 111 22 33", Label.TRUSTED)
        shot("19_labels_trusted", Intent(app, BlacklistActivity::class.java).putExtra("tab", "trusted"), BlacklistActivity::class.java)
    }

    // v2.3: проверка чеков
    @Test fun receiptScreen() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        shot("20_receipt", Intent(app, ReceiptCheckActivity::class.java), ReceiptCheckActivity::class.java)
    }
    @Test fun receiptsHistory() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        ReceiptStore.clear(app)
        for (n in listOf("sms_green", "sms_red", "qr_green", "manual_yellow"))
            ReceiptStore.add(app, org.json.JSONObject(fixture("${n}_ru")).getString("source"), org.json.JSONObject(fixture("${n}_ru")))
        shot("21_history_receipts", Intent(app, CallHistoryActivity::class.java).putExtra("tab", "receipts"), CallHistoryActivity::class.java)
    }
    @Test fun receiptStoredKk() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        ReceiptStore.clear(app)
        val e = ReceiptStore.add(app, "sms", org.json.JSONObject(fixture("sms_red_kk")))!!
        shot("22_receipt_fake_kk", Intent(app, ReceiptCheckActivity::class.java).putExtra("receipt_id", e.id), ReceiptCheckActivity::class.java, "kk")
    }
}
