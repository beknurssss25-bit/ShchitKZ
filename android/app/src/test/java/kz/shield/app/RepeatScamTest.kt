package kz.shield.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
class RepeatScamTest {
    private lateinit var c: Context
    private val n = "+77015550000"

    @Before fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        S.lang = "ru"
        CallHistory.clear(c)
        Blacklist.clear(c)
    }

    @Test fun badgeAfterThreeIn24h() {
        val now = 1_700_000_000_000L
        assertEquals(3, RepeatScam.THRESHOLD)
        assertEquals(24L * 60 * 60 * 1000, RepeatScam.WINDOW_MS)
        CallHistory.add(c, n, level = "red", source = "server", server = "ok", time = now - 1_000)
        CallHistory.add(c, n, level = "red", source = "server", server = "ok", time = now - 2_000)
        assertFalse(RepeatScam.marked(c, n, now, currentIsScam = false))
        assertTrue(RepeatScam.marked(c, n, now, currentIsScam = true)) // третья, ещё не в журнале
        CallHistory.add(c, n, level = "red", source = "server", server = "ok", time = now)
        assertTrue(RepeatScam.marked(c, n, now, currentIsScam = true, currentId = CallHistory.all(c).first().id))
        assertEquals("Мошенник, три раза за сутки", RepeatScam.badge())
        S.lang = "kk"
        assertEquals("Алаяқ, тәулігіне үш рет", RepeatScam.badge())
    }

    @Test fun oldEntriesOutsideWindowDoNotCount() {
        val now = 2_000_000_000_000L
        CallHistory.add(c, n, level = "red", source = "server", server = "ok", time = now - RepeatScam.WINDOW_MS - 1)
        CallHistory.add(c, n, level = "red", source = "server", server = "ok", time = now - RepeatScam.WINDOW_MS - 5_000)
        CallHistory.add(c, n, level = "red", source = "server", server = "ok", time = now - RepeatScam.WINDOW_MS - 8_000)
        assertFalse(RepeatScam.marked(c, n, now, currentIsScam = false))
    }

    @Test fun doesNotChangeAutoBlockRule() {
        val v = NumberCheck.Verdict("red", arrayListOf("x"), blacklisted = false, trusted = false, source = "server", serverStatus = "ok")
        assertFalse(ShieldScreeningService.shouldBlock(v, autoBlock = false))
        val local = NumberCheck.Verdict("red", arrayListOf("x"), blacklisted = true, trusted = false, source = "blacklist", serverStatus = "skipped")
        assertTrue(ShieldScreeningService.shouldBlock(local, autoBlock = false)) // прежнее правило чёрного списка, не «×3»
    }
}
