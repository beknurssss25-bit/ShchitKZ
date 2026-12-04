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

/** 2.5.8: фильтр звонков — сброс только заблокированных пользователем номеров; метка в уведомлении; кнопка «Заблокировать». */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CallScreeningBlockTest {
    private val c: Context get() = ApplicationProvider.getApplicationContext()
    private val n = "+77011234567"
    @Before fun setUp() { S.lang = "ru"; Blacklist.clear(c); Whitelist.clear(c); Prefs.setAutoBlock(c, true) }

    @Test fun onlyUserBlockedNumbersAreRejected() {
        assertEquals(null, NumberCheck.localOnly(c, n))
        Labels.set(c, n, Label.SCAM)   // то, что делает кнопка «Заблокировать»
        val v = NumberCheck.localOnly(c, n)!!
        assertTrue(ShieldScreeningService.shouldBlock(v, false))
        Labels.set(c, n, Label.TRUSTED)
        assertFalse(ShieldScreeningService.shouldBlock(NumberCheck.localOnly(c, n)!!, true))
        val serverRed = NumberCheck.Verdict("red", arrayListOf("жалобы"), false, false, "server", "ok")
        assertFalse(ShieldScreeningService.shouldBlock(serverRed, true))
    }

    @Test fun callTags() {
        assertEquals("Мошенник", Notifier.callTag(c, n, "red"))
        assertEquals("Проверенный", Notifier.callTag(c, n, "green"))
        assertEquals("Неизвестный номер", Notifier.callTag(c, n, "yellow"))
        Labels.set(c, n, Label.TRUSTED); assertEquals("Проверенный", Notifier.callTag(c, n, "red"))
        Labels.set(c, n, Label.SCAM); assertEquals("Мошенник", Notifier.callTag(c, n, "unknown"))
        S.lang = "kk"; assertEquals("Бұғаттау", S.t("block_btn")); S.lang = "ru"
        assertEquals("Заблокировать", S.t("block_btn"))
        assertEquals("Включить фильтр звонков", S.t("role_btn"))
    }
}
