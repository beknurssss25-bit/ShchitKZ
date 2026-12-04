package kz.shield.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 2.5.0: Getcontact — ГЛАВНЫЙ источник для каждого неопознанного номера; база сервера (/check-number) — тихий запасной.
 * Чёрный список и сохранённый контакт не ходят ни туда, ни туда.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GetcontactPrimaryTest {
    private lateinit var c: Context
    private var gcCalls = 0
    private var numCalls = 0
    private val num = "+77016418502"

    private fun gc(vararg tags: String, high: Boolean = false) = JSONObject().put("ok", true).put("high_risk", high)
        .put("tags", JSONArray(tags.toList()))
        .put("message_ru", if (tags.isEmpty()) "Getcontact: меток нет" else "Getcontact: " + tags.joinToString(", "))
        .put("message_kk", "Getcontact: " + tags.joinToString(", "))
    private val noKey = JSONObject().put("ok", false).put("tags", JSONArray()).put("reason", "no_key")
        .put("message_ru", "Getcontact: проверка недоступна").put("message_kk", "Getcontact: тексеру қолжетімсіз")
    private fun db(reports: Int, spam: Boolean) = JSONObject().put("reports", reports).put("threshold", 3).put("is_spam", spam)
        .put("message_ru", if (reports > 0) "Жалоб на номер: $reports" else "Жалоб на номер нет.").put("message_kk", "")

    private fun view() = NumberCheckUi.present(IncomingCallGuard.lastSnapshot()!!)
    private fun allText(v: NumberCheckUi.Presentation) = (listOf(v.title, v.subtitle) + v.reasons).joinToString(" | ")

    @Before fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        IncomingCallGuard.resetForTests()
        IncomingCallGuard.async = false
        IncomingCallGuard.contactFn = { _, _ -> false }
        IncomingCallGuard.hourFn = { 14 }
        S.lang = "ru"
        Blacklist.clear(c)
        gcCalls = 0; numCalls = 0
        IncomingCallGuard.checkNumberFn = { _, _ -> numCalls++; db(0, false) }
        IncomingCallGuard.checkGetcontactFn = { _, _ -> gcCalls++; gc() }
    }

    @Test fun calledForNonUncertainNumber() {
        IncomingCallGuard.start(c, "+870641850221")        // уверенно-спамовый по префиксу
        assertEquals(1, gcCalls); assertEquals(1, numCalls)
        IncomingCallGuard.resetForTests(); IncomingCallGuard.async = false; IncomingCallGuard.contactFn = { _, _ -> false }
        IncomingCallGuard.checkNumberFn = { _, _ -> numCalls++; db(0, false) }
        IncomingCallGuard.checkGetcontactFn = { _, _ -> gcCalls++; gc() }
        IncomingCallGuard.start(c, "+77011234567")         // обычный казахстанский
        assertEquals(2, gcCalls)
    }

    @Test fun getcontactTagsWinOverDbSpam() {
        IncomingCallGuard.checkNumberFn = { _, _ -> numCalls++; db(9, true) }
        IncomingCallGuard.checkGetcontactFn = { _, _ -> gcCalls++; gc("Курьер Яндекс") }
        IncomingCallGuard.start(c, num)
        val v = view()
        assertEquals("green", v.level)
        assertTrue(v.title.contains("Курьер Яндекс"))
        assertTrue("жалобы из базы остаются в пояснении", v.reasons.any { it.contains("Жалоб на номер: 9") })
        assertFalse(v.fullScreen); assertFalse(v.vibrate)
    }

    @Test fun getcontactRiskyTagsDecideLabel() {
        IncomingCallGuard.checkGetcontactFn = { _, _ -> gcCalls++; gc("Спам", "Банк Развод", high = true) }
        IncomingCallGuard.start(c, num)
        val v = view()
        assertEquals("yellow", v.level)
        assertTrue(v.title.contains("Спам"))
    }

    @Test fun noKeyFallsBackToDbSilently_clear() {
        IncomingCallGuard.checkGetcontactFn = { _, _ -> gcCalls++; noKey }
        IncomingCallGuard.start(c, num)
        val v = view()
        assertEquals(1, gcCalls)
        assertEquals("clear", v.level)
        assertEquals(S.t("num_not_found"), v.title)
        assertFalse(allText(v), allText(v).contains("Getcontact"))
        assertFalse(allText(v).contains(S.t("num_check_failed")))
        assertTrue(v.phase != NumberCheckUi.Phase.FAILED)
    }

    @Test fun noKeyFallsBackToDbSilently_dbSpamStands() {
        IncomingCallGuard.checkNumberFn = { _, _ -> numCalls++; db(7, true) }
        IncomingCallGuard.checkGetcontactFn = { _, _ -> gcCalls++; noKey }
        IncomingCallGuard.start(c, num)
        val v = view()
        assertEquals("red", v.level)
        assertFalse(allText(v).contains("Getcontact"))
    }

    @Test fun emptyGetcontactResultUsesDb() {
        IncomingCallGuard.checkNumberFn = { _, _ -> numCalls++; db(4, false) }
        IncomingCallGuard.checkGetcontactFn = { _, _ -> gcCalls++; gc() }   // ok, но меток нет
        IncomingCallGuard.start(c, num)
        val v = view()
        assertEquals("yellow", v.level)
        assertTrue(v.reasons.any { it.contains("4") })
        assertFalse(allText(v).contains("Getcontact"))
    }

    @Test fun getcontactCrashOrNetworkErrorUsesDbNoErrorText() {
        IncomingCallGuard.checkGetcontactFn = { _, _ -> gcCalls++; throw java.io.IOException("boom") }
        IncomingCallGuard.start(c, num)
        val v = view()
        assertEquals("clear", v.level)
        assertFalse(allText(v).contains("Getcontact")); assertFalse(allText(v).contains("boom"))
    }

    @Test fun dbFailureDoesNotHideGetcontactResult() {
        IncomingCallGuard.checkNumberFn = { _, _ -> numCalls++; throw java.io.IOException("db down") }
        IncomingCallGuard.checkGetcontactFn = { _, _ -> gcCalls++; gc("Такси") }
        IncomingCallGuard.start(c, num)
        val v = view()
        assertEquals("green", v.level); assertTrue(v.title.contains("Такси"))
    }

    @Test fun bothDownIsTheOnlyFailedCase() {
        IncomingCallGuard.checkNumberFn = { _, _ -> numCalls++; throw java.io.IOException("db down") }
        IncomingCallGuard.checkGetcontactFn = { _, _ -> gcCalls++; noKey }
        IncomingCallGuard.start(c, num)
        assertEquals(S.t("num_check_failed"), view().title)   // ошибка из-за базы, не из-за Getcontact
    }

    @Test fun savedContactCallsNeitherServer() {
        IncomingCallGuard.contactFn = { _, _ -> true }
        IncomingCallGuard.checkNumberFn = { _, _ -> error("db must not be called") }
        IncomingCallGuard.checkGetcontactFn = { _, _ -> error("getcontact must not be called") }
        val v = IncomingCallGuard.start(c, num)
        assertNotNull(v); assertEquals("green", v!!.level); assertEquals("contact", v.source)
        assertEquals(0, gcCalls); assertEquals(0, numCalls)
    }

    @Test fun blacklistedCallsNeitherServer() {
        Blacklist.add(c, num)
        IncomingCallGuard.checkNumberFn = { _, _ -> error("db must not be called") }
        IncomingCallGuard.checkGetcontactFn = { _, _ -> error("getcontact must not be called") }
        val v = IncomingCallGuard.start(c, "87016418502")
        assertNotNull(v); assertTrue(v!!.blacklisted)
        assertEquals(0, gcCalls); assertEquals(0, numCalls)
    }
}
