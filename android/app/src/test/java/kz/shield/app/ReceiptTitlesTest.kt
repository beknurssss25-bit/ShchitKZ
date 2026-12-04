package kz.shield.app

import android.content.Context
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 2.5.4: у проверки ФАЙЛА чека свои заголовки — не «Подозрительная ссылка» (ссылочные тексты). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReceiptTitlesTest {
    private val c: Context get() = ApplicationProvider.getApplicationContext()
    @Before fun setUp() { S.lang = "ru"; Prefs.setLang(c, "ru"); ReceiptStore.clear(c) }

    private fun texts(v: android.view.View) = v.allViews().filterIsInstance<TextView>().map { it.text.toString() }
    private fun shown(j: JSONObject, lang: String = "ru"): List<String> {
        S.lang = lang
        val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
        a.showResult(j)
        return texts(a.window.decorView)
    }
    private val linkTitles = listOf("Подозрительная ссылка", "Опасная ссылка", "Ссылка выглядит безопасной",
        "Күдікті сілтеме", "Қауіпті сілтеме", "Сілтеме қауіпсіз", "Поддельная ссылка", "Жалған сілтеме")

    private fun j(level: String, noQr: Boolean = false, clean: Boolean = false) =
        JSONObject().put("level", level).put("risk", 30).put("no_qr", noQr).put("clean_noqr", clean)
            .put("reasons", JSONArray()).put("findings", JSONArray())

    @Test fun headlinesRu() {
        assertTrue(shown(j("green")).contains("Чек выглядит настоящим"))
        assertTrue(shown(j("yellow", noQr = true, clean = true)).contains("Чек выглядит настоящим — проверьте поступление в приложении банка"))
        assertTrue(shown(j("yellow", noQr = true)).contains("Чек нужно проверить"))
        assertTrue(shown(j("yellow")).contains("Чек нужно проверить"))
        assertTrue(shown(j("red")).contains("Чек, скорее всего, поддельный"))
    }

    @Test fun headlinesKk() {
        assertTrue(shown(j("green"), "kk").contains("Чек нағызға ұқсайды"))
        assertTrue(shown(j("yellow", true, true), "kk").contains("Чек нағызға ұқсайды — банк қолданбасынан түсімді тексеріңіз"))
        assertTrue(shown(j("yellow", true), "kk").contains("Чекті тексеру керек"))
        assertTrue(shown(j("red"), "kk").contains("Чек, сірә, жалған"))
    }

    @Test fun noLinkTitlesOnFileResults() {
        for (lang in listOf("ru", "kk")) for (lv in listOf("green", "yellow", "red")) for (clean in listOf(false, true)) {
            val t = shown(j(lv, noQr = lv == "yellow", clean = clean && lv == "yellow"), lang)
            linkTitles.forEach { m -> assertFalse("$lang/$lv: $m", t.any { it.contains(m) }) }
        }
    }

    @Test fun historyRowForFileReceiptUsesReceiptTitle() {
        assertEquals(S.t("rfile_noqr_ok"), Ui.receiptFileTitle(j("yellow", true, true)))
        assertEquals(S.t("rfile_red"), Ui.receiptFileTitle(j("red")))
    }

    @Test fun linkResultsKeepOwnTitles() {
        val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
        a.showResult(j("yellow"), url = true)
        val t = texts(a.window.decorView)
        assertTrue(t.contains(S.t("rcpt_yellow")))
        assertFalse(t.contains(S.t("rfile_yellow")))
    }

    @Test fun otherScreensDoNotReuseWrongTitles() {
        assertEquals(S.t("text_yellow"), Ui.levelTitle("yellow", "text"))
        assertEquals(S.t("media_yellow"), Ui.levelTitle("yellow", "media"))
        assertEquals(S.t("voice_yellow"), Ui.levelTitle("yellow", "voice"))
        
    }
}
