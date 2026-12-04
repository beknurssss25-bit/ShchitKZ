package kz.shield.app

import android.content.Context
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 2.5.8: ответы сервера для чеков Halyk / Народный (bank, partial, новые ключи findings) показываются без падений. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReceiptHalykTest {
    private val c: Context get() = ApplicationProvider.getApplicationContext()
    @Before fun setUp() { S.lang = "ru"; Prefs.setLang(c, "ru"); ReceiptStore.clear(c) }

    private fun texts(v: android.view.View) = v.allViews().filterIsInstance<TextView>().map { it.text.toString() }
    private fun shown(j: JSONObject, lang: String = "ru"): List<String> {
        S.lang = lang
        val a = Robolectric.buildActivity(ReceiptCheckActivity::class.java).setup().get()
        a.showResult(j)
        return texts(a.window.decorView)
    }
    private fun f(st: String, key: String, text: String) = JSONObject().put("status", st).put("key", key).put("text", text)
    private fun resp(level: String, bank: Any?, vararg fs: JSONObject, official: String? = null, noQr: Boolean = false) =
        JSONObject().put("level", level).put("risk", 35).put("no_qr", noQr).put("bank", bank ?: JSONObject.NULL)
            .put("partial", bank == "halyk").put("official_url", official ?: JSONObject.NULL)
            .put("fields", JSONObject().put("amount_raw", "4 080 ₸").put("bank", bank ?: JSONObject.NULL).put("partial", bank == "halyk")
                .put("items", JSONArray().put(JSONObject().put("name", "Кофе"))))
            .put("findings", JSONArray().apply { fs.forEach { put(it) } })
            .put("reasons", JSONArray().apply { fs.forEach { put(it.optString("text")) } })
            .put("disclaimer", "Это не подтверждение банка.")

    @Test fun halykYellowShowsBankTagAndFindings() {
        val t = shown(resp("yellow", "halyk", f("yellow", "halyk_partial", "Чек Halyk разобран частично"),
            f("green", "qr_official", "QR ведёт на официальный домен банка"), official = "https://homebank.kz/receipt/1"))
        assertTrue(t.contains("Чек нужно проверить"))
        assertTrue(t.any { it.startsWith("Банк: Halyk") })
        assertTrue(t.any { it.contains("официальный домен банка") })
        assertTrue(t.contains(S.t("receipt_open")))
    }

    @Test fun halykRedAndGreenAndKk() {
        assertTrue(shown(resp("red", "halyk", f("red", "qr_lookalike", "QR ведёт на поддельный адрес банка"))).contains("Чек, скорее всего, поддельный"))
        assertTrue(shown(resp("green", "kaspi", f("green", "qr_official", "ok"))).contains("Банк: Kaspi"))
        assertTrue(shown(resp("yellow", "halyk", f("yellow", "halyk_partial", "x")), "kk").any { it.startsWith("Банк: Halyk") })
    }

    @Test fun unknownBankAndKeysDoNotCrashOrTag() {
        val t = shown(resp("yellow", "jusan", f("yellow", "brand_new_key", "Новый признак"), JSONObject().put("status", "weird")))
        assertTrue(t.any { it.contains("Новый признак") })
        assertFalse(t.any { it.startsWith("Банк:") })
        val noBank = JSONObject().put("level", "yellow").put("risk", 40)
        assertNull(ReceiptBank.of(noBank)); shown(noBank)
    }

    @Test fun officialDomains() {
        assertTrue(ReceiptBank.isOfficialUrl("https://kaspi.kz/receipt?x=1"))
        assertTrue(ReceiptBank.isOfficialUrl("https://www.halykbank.kz/a"))
        assertTrue(ReceiptBank.isOfficialUrl("https://homebank.kz/r/1"))
        assertFalse(ReceiptBank.isOfficialUrl("https://halykbank.kz.evil.top/a"))
        assertFalse(ReceiptBank.isOfficialUrl("https://homebank-kz.top/a"))
        assertFalse(ReceiptBank.isOfficialUrl("https://homebank.kz:8443/a"))
        assertEquals("halyk", ReceiptBank.bankOfHost("m.homebank.kz"))
        assertFalse(shown(resp("yellow", "halyk", official = "https://halykbank.kz.evil.top/x")).contains(S.t("receipt_open")))
    }

    @Test fun noKaspiInNeutralReceiptTexts() {
        for (lang in listOf("ru", "kk")) {
            S.lang = lang
            listOf("rc_noqr_title", "m_receipt", "receipt_intro", "rfile_noqr_ok", "rfile_noqr_hint", "rcpt_yellow", "rc_settings", "rc2_qr_none")
                .forEach { assertFalse("$lang/$it", S.t(it).contains("Kaspi")) }
        }
    }
}
