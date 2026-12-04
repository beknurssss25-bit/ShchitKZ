package kz.shield.app

import android.app.Activity
import android.content.Context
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
 * Реальные экраны приложения v2.2 для демо-видео (три звонка). Запуск: ./gradlew testDebugUnitTest --tests '*DemoVideoShots'
 * Снимки: папка app/build/demo. Только демо-номера +7000000000x.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w412dp-h892dp-420dpi", application = ShieldApp::class)
class DemoVideoShots {
    private val c: Context get() = ApplicationProvider.getApplicationContext()

    private fun snap(name: String, act: Activity) {
        val v = act.window.decorView
        val w = act.resources.displayMetrics.widthPixels
        val h = act.resources.displayMetrics.heightPixels
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(bmp))
        val dir = File("build/demo").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun alert(level: String, number: String, reasons: List<String>) =
        Intent(c, AlertActivity::class.java).putExtra("number", number).putExtra("level", level)
            .putStringArrayListExtra("reasons", ArrayList(reasons))

    private fun reset() {
        S.lang = "ru"; Prefs.setLang(c, "ru")
        Blacklist.clear(c); Whitelist.clear(c); CallHistory.clear(c); CrashLog.clear(c)
    }

    @Test fun call1UnknownNumberServerSaysScam() {
        reset()
        val act = Robolectric.buildActivity(AlertActivity::class.java,
            alert("red", "+70000000001", listOf("Номер в базе спама: 5 жалоб(ы). Это мошенник! Положите трубку."))).setup().get()
        snap("a1_alert_red", act)
        act.window.decorView.button("Мошенник")!!.performClick() // реальное нажатие на кнопку метки
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        snap("a2_alert_red_marked", act)
    }

    @Test fun call2NumberFromMyLabels() {
        reset()
        val now = System.currentTimeMillis()
        Labels.set(c, "+70000000001", Label.SCAM)
        Labels.set(c, "+70000000002", Label.SCAM)
        snap("b1_labels", Robolectric.buildActivity(BlacklistActivity::class.java).setup().get())
        CallHistory.add(c, "+70000000001", "call", "server", "red", "ok", time = now - 3 * 3600_000)
        CallHistory.add(c, "+70000000002", "call", "blacklist", "red", "skipped", auto = true, time = now)
        snap("b2_history", Robolectric.buildActivity(CallHistoryActivity::class.java).setup().get())
        val e = CallHistory.all(c).first()
        snap("b3_detail", Robolectric.buildActivity(CallDetailActivity::class.java, Intent(c, CallDetailActivity::class.java).putExtra("id", e.id)).setup().get())
    }

    @Test fun call3TrustedNumber() {
        reset()
        Labels.set(c, "+70000000003", Label.TRUSTED)
        val v = NumberCheck.localOnly(c, "+70000000003")!!
        snap("c1_alert_green", Robolectric.buildActivity(AlertActivity::class.java, alert(v.level, "+70000000003", v.reasons)).setup().get())
    }
}
