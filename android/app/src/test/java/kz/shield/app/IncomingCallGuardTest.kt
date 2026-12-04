package kz.shield.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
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
class IncomingCallGuardTest {

    private lateinit var c: Context
    private var gcCalls = 0
    private var numCalls = 0

    @Before
    fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        IncomingCallGuard.resetForTests()
        IncomingCallGuard.async = false
        IncomingCallGuard.contactFn = { _, _ -> false }
        IncomingCallGuard.hourFn = { 14 }
        IncomingCallGuard.checkNumberFn = { _, _ ->
            numCalls++
            JSONObject().put("reports", 0).put("threshold", 3).put("is_spam", false)
                .put("message_ru", "Жалоб на номер нет.").put("message_kk", "")
        }
        IncomingCallGuard.checkGetcontactFn = { _, _ ->
            gcCalls++
            JSONObject().put("ok", true).put("high_risk", false)
                .put("message_ru", "Getcontact: меток нет").put("message_kk", "Getcontact: белгі жоқ")
        }
        S.lang = "ru"
        Blacklist.clear(c)
        gcCalls = 0
        numCalls = 0
    }

    @Test
    fun uncertainFiresGetcontactAndCheckNumber() {
        val v = IncomingCallGuard.start(c, "+77016418502")
        assertNull(v)
        val snap = IncomingCallGuard.lastSnapshot()
        assertNotNull(snap)
        assertTrue(snap!!.firedGetcontact)
        assertEquals(1, gcCalls)
        assertEquals(1, numCalls)
        assertEquals("low", snap.risk.band) // после reports=0; Getcontact уже ушёл по начальной mid-оценке
        assertEquals(false, snap.getcontactHighRisk)
        assertEquals("ok", snap.serverStatus)
        // жалоб 0: 40-20+8-10 = 18 → после /check-number уже уверенно низкий
        assertEquals(18, snap.risk.score)
        assertTrue(snap.risk.confident)
    }

    @Test
    fun confidentSpamAlsoCallsGetcontact_2_5_0() {
        // Спутник +870: 40+45+8=93 — оценка уверенная. С 2.5.0 Getcontact всё равно вызывается (главный источник).
        val v = IncomingCallGuard.start(c, "+870641850221")
        assertNull(v)
        val snap = IncomingCallGuard.lastSnapshot()
        assertNotNull(snap)
        assertTrue(snap!!.firedGetcontact)
        assertEquals(1, gcCalls)
        assertEquals(1, numCalls)
        assertEquals("high", snap.risk.band)
        assertTrue(snap.risk.score >= 70)
    }

    @Test
    fun getcontactFallbackMessage() {
        IncomingCallGuard.checkGetcontactFn = { _, _ ->
            gcCalls++
            JSONObject().put("ok", false).put("message_ru", "Getcontact: проверка недоступна")
                .put("message_kk", "Getcontact: тексеру қолжетімсіз")
        }
        IncomingCallGuard.start(c, "+77016418502")
        val snap = IncomingCallGuard.lastSnapshot()!!
        assertEquals(1, gcCalls)
        assertEquals(false, snap.getcontactOk)
        assertEquals("Getcontact: проверка недоступна", snap.getcontactMessage)
    }

    @Test
    fun ringingDedupDoesNotRunTwice() {
        IncomingCallGuard.start(c, "8 701 641 85 02")
        val firstGc = gcCalls
        val again = IncomingCallGuard.start(c, "+77016418502")
        assertEquals(firstGc, gcCalls)
        // второй вызов — тот же номер в окне дедупа
        assertTrue(again == null || again.source.isNotEmpty())
    }

    @Test
    fun blacklistShortCircuitSkipsClassifierNetwork() {
        Blacklist.add(c, "+77016418502")
        val v = IncomingCallGuard.start(c, "87016418502")
        assertNotNull(v)
        assertEquals("red", v!!.level)
        assertTrue(v.blacklisted)
        assertEquals(0, gcCalls)
        assertEquals(0, numCalls)
        assertNull(IncomingCallGuard.lastSnapshot())
    }
}
