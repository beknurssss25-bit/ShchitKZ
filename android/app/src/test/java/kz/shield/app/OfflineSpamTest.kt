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
import java.io.IOException

/** 2.5.7: снимок базы жалоб в приложении — работает, только когда сервер недоступен. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OfflineSpamTest {
    private lateinit var c: Context

    @Before fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        OfflineSpam.reset()
        IncomingCallGuard.resetForTests()
        IncomingCallGuard.async = false
        IncomingCallGuard.contactFn = { _, _ -> false }
        IncomingCallGuard.hourFn = { 14 }
        IncomingCallGuard.checkGetcontactFn = { _, _ -> throw IOException("offline") }
        IncomingCallGuard.checkNumberFn = { _, _ -> throw IOException("offline") }
        S.lang = "ru"
        Blacklist.clear(c)
    }

    @Test fun bundledSnapshotKnowsDemoSpamNumbers() {
        val h = OfflineSpam.lookup(c, "+70000000001")
        assertNotNull(h)
        assertTrue(h!!.isSpam)
        assertEquals(7, h.reports)
        assertEquals("red", h.level())
        assertNotNull(OfflineSpam.lookup(c, "8 000 000 00 01".replace("8 000", "7 000")))   // другой формат записи
        assertNull(OfflineSpam.lookup(c, "+77016418502"))
        assertNull(OfflineSpam.lookup(c, ""))
        assertTrue(h.message().contains("снимок"))
        S.lang = "kk"
        assertTrue(h.message().contains("көшірме"))
    }

    @Test fun incomingCallWithoutServerUsesSnapshot() {
        IncomingCallGuard.start(c, "+70000000001")
        val s = IncomingCallGuard.lastSnapshot()!!
        assertEquals("offline_db", s.serverStatus)
        assertTrue(s.isSpam)
        assertEquals(7, s.reports)
        val v = NumberCheckUi.finished(s)
        assertEquals("red", v.level)
        assertTrue(v.reasons.any { it.contains("снимок") })
    }

    @Test fun unknownNumberWithoutServerStaysUnknown_noInventedVerdict() {
        IncomingCallGuard.start(c, "+77016418502")
        val s = IncomingCallGuard.lastSnapshot()!!
        assertFalse(s.isSpam)
        assertFalse(s.serverStatus == "ok" || s.serverStatus == "offline_db")
        assertEquals("unknown", NumberCheckUi.finished(s).level)
    }

    @Test fun serverAnswerWinsOverSnapshot() {
        IncomingCallGuard.checkNumberFn = { _, _ ->
            org.json.JSONObject().put("reports", 0).put("threshold", 3).put("is_spam", false).put("message_ru", "Жалоб на номер нет.")
        }
        IncomingCallGuard.start(c, "+70000000001")
        val s = IncomingCallGuard.lastSnapshot()!!
        assertEquals("ok", s.serverStatus)
        assertFalse(s.isSpam)
    }
}
