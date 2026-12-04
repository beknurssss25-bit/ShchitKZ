package kz.shield.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ContactsLookupTest {
    private lateinit var c: Context

    @Before fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        S.lang = "ru"
        IncomingCallGuard.resetForTests()
        IncomingCallGuard.async = false
        IncomingCallGuard.hourFn = { 14 }
        IncomingCallGuard.checkNumberFn = { _, _ -> error("server must not be called for a saved contact") }
        IncomingCallGuard.checkGetcontactFn = { _, _ -> error("getcontact must not be called for a saved contact") }
        CallHistory.clear(c)
        Blacklist.clear(c)
        Whitelist.clear(c)
        FinishCue.enabled = false
        FinishCue.resetForTests()
        ContactsLookup.resetForTests()
    }

    @Test fun variantsPlus7And8And10DigitsAreTheSameNumber() {
        val e164 = "+77011234567"
        assertEquals(e164, NumberRisk.normalize("+77011234567"))
        assertEquals(e164, NumberRisk.normalize("87011234567"))
        assertEquals(e164, NumberRisk.normalize("7011234567"))
        val a = ContactsLookup.candidates("+77011234567").toSet()
        val b = ContactsLookup.candidates("87011234567").toSet()
        val cands = ContactsLookup.candidates("7011234567").toSet()
        for (set in listOf(a, b, cands)) {
            assertTrue(set.contains("+77011234567"))
            assertTrue(set.contains("87011234567"))
            assertTrue(set.contains("7011234567"))
        }
    }

    @Test fun deniedPermissionFallsBackToNormalCheck() {
        ContactsLookup.permissionFn = { false }
        ContactsLookup.lookupFn = { _, _ -> error("must not query contacts without permission") }
        assertFalse(ContactsLookup.hasPermission(c))
        assertNull(ContactsLookup.lookup(c, "+77011234567"))
        IncomingCallGuard.contactFn = null
        IncomingCallGuard.checkNumberFn = { _, _ ->
            org.json.JSONObject().put("reports", 0).put("is_spam", false).put("message_ru", "Жалоб на номер нет.")
        }
        IncomingCallGuard.checkGetcontactFn = { _, _ -> org.json.JSONObject().put("ok", true).put("high_risk", false) }
        val v = IncomingCallGuard.start(c, "+77011234567")
        assertNull(v) // не контакт — пошла обычная проверка
        val snap = IncomingCallGuard.lastSnapshot()
        assertNotNull(snap)
        assertEquals("ok", snap!!.serverStatus)
        val view = NumberCheckUi.present(snap)
        assertFalse(view.savedContact)
        assertEquals("Номер не найден в базах", view.title)
    }

    @Test fun grantedContactIsGreenSavedAndSkipsServer() {
        ContactsLookup.permissionFn = { true }
        ContactsLookup.lookupFn = { _, n ->
            if (NumberRisk.normalize(n) == "+77011234567") ContactsLookup.Hit("Мама") else null
        }
        val v = IncomingCallGuard.start(c, "8 701 123 45 67")
        assertNotNull(v)
        assertEquals("contact", v!!.source)
        assertEquals("green", v.level)
        assertEquals("skipped", v.serverStatus)
        val view = NumberCheckUi.fromSavedContact("Мама")
        assertEquals("Номер сохранён: Мама", view.title)
        assertTrue(view.savedContact)
        assertEquals("green", view.level)
        S.lang = "kk"
        assertEquals("Нөмір сақталған: Мама", NumberCheckUi.fromSavedContact("Мама").title)
        S.lang = "ru"
        assertEquals(0, FinishCue.playCount) // отдельного сигнала нет
    }

    @Test fun blacklistWinsOverSavedContact() {
        Blacklist.add(c, "+77011234567")
        ContactsLookup.permissionFn = { true }
        ContactsLookup.lookupFn = { _, _ -> ContactsLookup.Hit("Мама") }
        IncomingCallGuard.contactFn = { _, _ -> true } // даже если isSavedContact=true
        val id = CallHistory.begin(c, "7011234567", "call")
        val v = IncomingCallGuard.start(c, "7011234567", id)
        assertNotNull(v)
        assertTrue(v!!.blacklisted)
        assertEquals("red", v.level)
        assertEquals("blacklist", v.source)
        val view = NumberCheckUi.fromLocal(v, "+77011234567")
        assertFalse(view.savedContact)
        assertTrue(view.title.contains("мошенник", ignoreCase = true))
        assertEquals(S.t("lvl_red"), NumberCheckUi.historyTitle(c, CallHistory.get(c, id)!!))
    }

    @Test fun historyAndCardShowSavedTitle() {
        val e = CallHistory.add(c, "+77011234567", kind = "call", source = "contact", level = "green", server = "skipped")!!
        CallHistory.finish(c, e.id, "green", "contact", "skipped", contactName = "Мама")
        val got = CallHistory.get(c, e.id)!!
        assertEquals("Мама", got.contactName)
        assertEquals("Номер сохранён: Мама", NumberCheckUi.historyTitle(c, got))
        assertFalse(RepeatScam.marked(c, got.number, currentIsScam = false))
    }
}
