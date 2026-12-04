package kz.shield.app

import android.content.Context
import android.content.Intent
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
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
import org.robolectric.annotation.Config

/** 2.4.7: метка «Одноразовый номер» — только отображение ответа сервера (/check-number.disposable). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShieldApp::class)
class DisposableNumbersTest {
    private lateinit var c: Context
    private val n = "+77511234567"

    private fun resp(disposable: Boolean, conf: Int = 60, withField: Boolean = true): JSONObject {
        val j = JSONObject().put("phone", n).put("reports", 0).put("threshold", 3).put("is_spam", false)
            .put("message_ru", "Жалоб на номер нет.").put("message_kk", "Нөмірге шағым жоқ.")
        if (withField) j.put("disposable", JSONObject().put("is_disposable", disposable).put("confidence", conf)
            .put("reasons", JSONArray().put("Код +7 751 — VoIP-доступ (не мобильный)"))
            .put("reasons_kk", JSONArray().put("+7 751 коды — VoIP-қолжетімділік (мобильді емес)")))
        return j
    }

    private fun texts(v: android.view.View) = v.allViews().filterIsInstance<TextView>().map { it.text.toString() }

    @Before fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        S.lang = "ru"
        DisposableNumbers.clear(c); Blacklist.clear(c); Whitelist.clear(c); CallHistory.clear(c)
        IncomingCallGuard.resetForTests()
        IncomingCallGuard.async = false
        IncomingCallGuard.contactFn = { _, _ -> false }
        IncomingCallGuard.hourFn = { 14 }
        IncomingCallGuard.checkGetcontactFn = { _, _ -> JSONObject().put("ok", true).put("high_risk", false).put("message_ru", "").put("message_kk", "") }
    }

    @Test fun parseOnlyTrueFromServer() {
        assertNotNull(DisposableNumbers.parse(resp(true)))
        assertNull(DisposableNumbers.parse(resp(false, 25)))
        assertNull(DisposableNumbers.parse(resp(true, withField = false)))   // старый сервер без поля
        assertNull(DisposableNumbers.parse(null))
        assertNull(DisposableNumbers.parse(JSONObject().put("disposable", "bad")))
    }

    @Test fun rememberGetAndRemoveByLatestAnswer() {
        DisposableNumbers.remember(c, n, resp(true, 85))
        val i = DisposableNumbers.get(c, "8 751 123 45 67")   // другой формат того же номера? 8751… -> +7751…
        assertNotNull(i); assertEquals(85, i!!.confidence)
        DisposableNumbers.remember(c, n, resp(true, withField = false))   // нет поля: ничего не меняем
        assertNotNull(DisposableNumbers.get(c, n))
        DisposableNumbers.remember(c, n, resp(false, 10))                   // сервер сказал «нет»: метка уходит
        assertNull(DisposableNumbers.get(c, n))
        DisposableNumbers.remember(c, "", resp(true))                       // скрытый номер не запоминается
    }

    @Test fun reasonsFollowLanguageAndLabelStringsExistInBoth() {
        DisposableNumbers.remember(c, n, resp(true))
        val i = DisposableNumbers.get(c, n)!!
        S.lang = "ru"; assertTrue(i.line().startsWith("Одноразовый номер: Код +7 751"))
        S.lang = "kk"; assertTrue(i.line().startsWith("Бір реттік нөмір: +7 751"))
        assertTrue(S.t("disp_expl").startsWith("Виртуалды")); S.lang = "ru"
        assertTrue(S.t("disp_expl").startsWith("Похоже"))
    }

    @Test fun incomingCallGuardKeepsRiskAndShowsDisposable() {
        IncomingCallGuard.checkNumberFn = { _, _ -> resp(true) }
        IncomingCallGuard.start(c, n)
        val snap = IncomingCallGuard.lastSnapshot()!!
        assertNotNull(snap.disposable); assertEquals(60, snap.disposable!!.confidence)
        assertNotNull(DisposableNumbers.get(c, n))
        // оценка риска не меняется: то же, что без поля disposable
        val base = NumberRisk.assess(NumberRisk.Input(raw = n, inContacts = false, hour = 14, reports = 0, reportThreshold = 3))
        assertEquals(base.score, snap.risk.score)
        IncomingCallGuard.resetForTests(); IncomingCallGuard.async = false
        IncomingCallGuard.checkNumberFn = { _, _ -> resp(false, 0) }
        IncomingCallGuard.contactFn = { _, _ -> false }; IncomingCallGuard.hourFn = { 14 }
        IncomingCallGuard.checkGetcontactFn = { _, _ -> JSONObject().put("ok", true).put("high_risk", false).put("message_ru", "").put("message_kk", "") }
        IncomingCallGuard.start(c, n)
        assertNull(IncomingCallGuard.lastSnapshot()!!.disposable)
        assertNull(DisposableNumbers.get(c, n))
    }

    @Test fun alertScreenShowsLabelNextToExistingLabelsAndExplanation() {
        DisposableNumbers.remember(c, n, resp(true))
        val i = Intent(c, AlertActivity::class.java).putExtra("number", n).putExtra("level", "yellow")
        val v = Robolectric.buildActivity(AlertActivity::class.java, i).setup().get().window.decorView
        val t = texts(v)
        assertTrue(t.contains("Одноразовый номер"))
        assertTrue(t.any { it.startsWith("Похоже на виртуальный") })
        assertTrue(v.button("Мошенник") != null && v.button("Проверенный") != null)  // старые метки на месте
    }

    @Test fun alertScreenHasNoLabelForNormalNumber() {
        val i = Intent(c, AlertActivity::class.java).putExtra("number", "+77011234567").putExtra("level", "green")
        val v = Robolectric.buildActivity(AlertActivity::class.java, i).setup().get().window.decorView
        assertFalse(texts(v).contains("Одноразовый номер"))
    }

    @Test fun historyListAndDetailShowLabel() {
        val e = CallHistory.add(c, n, source = "server", level = "yellow", server = "ok")!!
        CallHistory.add(c, "+77011234567", source = "server", level = "green", server = "ok")
        DisposableNumbers.remember(c, n, resp(true))
        val hv = Robolectric.buildActivity(CallHistoryActivity::class.java).setup().get().window.decorView
        val r = hv.allViews().filterIsInstance<RecyclerView>().first()
        r.measure(android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY), android.view.View.MeasureSpec.makeMeasureSpec(4000, android.view.View.MeasureSpec.AT_MOST))
        r.layout(0, 0, 1080, 4000)
        assertEquals(1, texts(r).count { it == "Одноразовый номер" })      // только у нужного номера
        val dv = Robolectric.buildActivity(CallDetailActivity::class.java, Intent(c, CallDetailActivity::class.java).putExtra("id", e.id)).setup().get().window.decorView
        assertTrue(texts(dv).contains("Одноразовый номер"))
        assertTrue(texts(dv).any { it.contains("VoIP") })
        assertTrue(dv.button("Мошенник") != null && dv.button("Проверенный") != null)
    }
}
