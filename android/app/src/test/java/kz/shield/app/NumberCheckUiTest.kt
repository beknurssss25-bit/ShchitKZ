package kz.shield.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NumberCheckUiTest {
    private lateinit var c: Context

    @Before fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        S.lang = "ru"
        IncomingCallGuard.resetForTests()
        IncomingCallGuard.async = false
        IncomingCallGuard.contactFn = { _, _ -> false }
        IncomingCallGuard.hourFn = { 14 }
        CallHistory.clear(c)
        Blacklist.clear(c)
        FinishCue.enabled = false
    }

    private fun snap(
        number: String = "+77016418502",
        server: String = "pending",
        reports: Int? = null,
        spam: Boolean = false,
        start: Long = 1_000L,
        firedGc: Boolean = false,
        gcOk: Boolean? = null,
        msg: String? = null,
    ) = IncomingCallGuard.Snapshot(
        number = number, hid = -1L,
        risk = NumberRisk.assess(NumberRisk.Input(raw = number, hour = 14, reports = reports)),
        hour = 14, reports = reports, isSpam = spam, serverMessage = msg,
        serverStatus = server, firedGetcontact = firedGc, getcontactOk = gcOk,
        checkStartMs = start,
    )

    @Test fun searchingThenResultNotFound() {
        val start = 5_000L
        val pending = snap(server = "pending", start = start)
        val s = NumberCheckUi.present(pending, nowMs = start + 3_000)
        assertEquals(NumberCheckUi.Phase.SEARCHING, s.phase)
        assertEquals("Проверка номера… 3 с", s.title)
        assertFalse(s.title.contains("мошен", ignoreCase = true))
        assertEquals("checking", s.level)

        val done = snap(server = "ok", reports = 0, msg = "Жалоб на номер нет.", start = start)
        val r = NumberCheckUi.present(done, nowMs = start + 4_000)
        assertEquals(NumberCheckUi.Phase.RESULT, r.phase)
        assertEquals("Номер не найден в базах", r.title)
        assertFalse(r.reasons.any { it.contains("возможно, мошен", ignoreCase = true) })
        assertEquals("clear", r.level)
    }

    @Test fun searchingThenTimeout() {
        val start = 1_000L
        val pending = snap(server = "pending", start = start)
        assertEquals(NumberCheckUi.Phase.SEARCHING, NumberCheckUi.present(pending, start + 1_000).phase)
        val timed = snap(server = "timeout", start = start)
        val r = NumberCheckUi.present(timed, start + NumberCheckUi.TIMEOUT_MS)
        assertEquals(NumberCheckUi.Phase.FAILED, r.phase)
        assertEquals("Не удалось проверить номер", r.title)
        assertFalse(r.title.contains("мошен", ignoreCase = true))
    }

    @Test fun wordingKkAndFacts() {
        S.lang = "kk"
        assertEquals("Нөмір тексерілуде… 2 с", NumberCheckUi.checkingTitle(0, 2_000))
        val hidden = NumberCheckUi.fromLocal(NumberCheck.Verdict("yellow", arrayListOf(), false, false, "hidden", "skipped"), "")
        assertEquals("Нөмір базалардан табылмады", hidden.title)
        assertTrue(hidden.reasons.contains("Жасырын нөмір"))
        val intl = NumberCheckUi.formatFacts("+441234567890")
        assertTrue(intl.contains("Халықаралық нөмір"))
        S.lang = "ru"
        assertTrue(NumberCheckUi.formatFacts("+77511234567").contains("Код 751 — VoIP"))
        assertTrue(NumberCheckUi.formatFacts("+870641850221").any { it.contains("Спутниковый") })
    }

    @Test fun spamAndBlacklistKeepLabel() {
        val spam = NumberCheckUi.present(snap(server = "ok", reports = 5, spam = true, msg = "Номер в базе спама"))
        assertEquals("Это мошенник! Положите трубку", spam.title)
        assertEquals("red", spam.level)
        Blacklist.add(c, "+77016418502")
        val local = NumberCheck.localOnly(c, "+77016418502")!!
        val v = NumberCheckUi.fromLocal(local, "+77016418502")
        assertEquals("red", v.level)
        assertTrue(v.title.contains("мошенник", ignoreCase = true))
    }

    @Test fun timerResetAndStop() {
        var now = 10_000L
        val t = NumberCheckUi.Timer { now }
        t.start(10_000L)
        assertEquals(0, t.seconds)
        now = 13_000L
        assertEquals(3, t.tick(now))
        t.stop()
        now = 20_000L
        assertEquals(3, t.tick(now)) // после stop не идёт дальше
        assertFalse(t.running)
        t.reset(20_000L)
        assertEquals(0, t.seconds)
        assertTrue(t.running)
        now = 21_000L
        assertEquals(1, t.tick(now))
    }

    @Test fun guardExpireShowsFailedWithoutScamWording() {
        IncomingCallGuard.async = true
        val gate = java.util.concurrent.CountDownLatch(1)
        IncomingCallGuard.checkNumberFn = { _, _ -> gate.await(); JSONObject().put("reports", 0).put("is_spam", false) }
        IncomingCallGuard.checkGetcontactFn = { _, _ -> gate.await(); JSONObject().put("ok", false) }
        IncomingCallGuard.start(c, "+77016418502")
        val pending = IncomingCallGuard.lastSnapshot()!!
        assertEquals("pending", pending.serverStatus)
        assertEquals(NumberCheckUi.Phase.SEARCHING, NumberCheckUi.present(pending).phase)
        IncomingCallGuard.expire(c)
        val done = NumberCheckUi.present(IncomingCallGuard.lastSnapshot()!!)
        assertEquals(NumberCheckUi.Phase.FAILED, done.phase)
        assertEquals("Не удалось проверить номер", done.title)
        gate.countDown()
    }

    @Test fun finishCuePlaysOnce() {
        FinishCue.resetForTests()
        FinishCue.enabled = false
        FinishCue.play(c, 42L)
        FinishCue.play(c, 42L)
        assertEquals(1, FinishCue.playCount)
        FinishCue.play(c, 43L)
        assertEquals(2, FinishCue.playCount)
    }
}
