package kz.shield.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Нормализация казахстанских номеров и короткое замыкание: чёрный список проверяется без сервера. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BlacklistTest {

    private lateinit var c: Context

    @Before
    fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        Blacklist.clear(c)
        S.lang = "ru"
    }

    @Test
    fun normalizeKzFormats() {
        assertEquals("+77015551234", Blacklist.normalize("8 (701) 555-12-34"))
        assertEquals("+77015551234", Blacklist.normalize("+7 701 555 12 34"))
        assertEquals("+77015551234", Blacklist.normalize("7 701 555 12 34"))
        assertEquals("+77015551234", Blacklist.normalize("7015551234"))
        assertEquals("+77015551234", Blacklist.normalize("87015551234"))
        // международный в разумных пределах длины — как есть
        assertEquals("+12125550100", Blacklist.normalize("+1 212 555 0100"))
        assertNull(Blacklist.normalize("123"))
        assertNull(Blacklist.normalize(""))
        assertNull(Blacklist.normalize("abc"))
        assertNull(Blacklist.normalize("++"))
    }

    @Test
    fun containsMatchesAnyKzFormat() {
        assertEquals("+77015551234", Blacklist.add(c, "8 701 555 12 34"))
        assertTrue(Blacklist.contains(c, "+7 701 555 12 34"))
        assertTrue(Blacklist.contains(c, "87015551234"))
        assertTrue(Blacklist.contains(c, "7015551234"))
        assertFalse(Blacklist.contains(c, "87019990000"))
        assertEquals(listOf("+77015551234"), Blacklist.all(c))
    }

    @Test
    fun removeNormalizesToo() {
        Blacklist.add(c, "+77015551234")
        assertEquals("+77015551234", Blacklist.remove(c, "8 (701) 555-12-34"))
        assertFalse(Blacklist.contains(c, "+77015551234"))
        assertNull(Blacklist.remove(c, "+77015551234"))
    }

    @Test
    fun shortCircuitDoesNotCallRemote() {
        Blacklist.add(c, "+7 000 000 00 01")
        var called = false
        val v = NumberCheck.evaluate(c, "8 000 000 00 01") {
            called = true
            NumberCheck.Verdict("green", arrayListOf("не должно вызываться"), false)
        }
        assertFalse("сервер не должен вызываться для номера из чёрного списка", called)
        assertEquals("red", v.level)
        assertTrue(v.blacklisted)
        assertEquals(S.t("bl_local_reason"), v.reasons.first())
    }

    @Test
    fun shortCircuitWorksInKazakh() {
        S.lang = "kk"
        Blacklist.add(c, "80000000001")
        var called = false
        val v = NumberCheck.evaluate(c, "+70000000001") {
            called = true
            NumberCheck.Verdict("green", arrayListOf("x"), false)
        }
        assertFalse(called)
        assertEquals("red", v.level)
        assertEquals(S.t("bl_local_reason"), v.reasons.first())
    }

    @Test
    fun notInListCallsRemote() {
        var called = false
        val v = NumberCheck.evaluate(c, "+77010000000") {
            called = true
            NumberCheck.Verdict("green", arrayListOf("ok"), false)
        }
        assertTrue("если номера нет в списке, должна вызваться удалённая проверка", called)
        assertEquals("green", v.level)
        assertFalse(v.blacklisted)
    }

    @Test
    fun hiddenNumberDoesNotCallRemote() {
        var called = false
        val v = NumberCheck.evaluate(c, "") {
            called = true
            NumberCheck.Verdict("green", arrayListOf("x"), false)
        }
        assertFalse(called)
        assertEquals("yellow", v.level)
        assertFalse(v.blacklisted)
    }

    @Test
    fun localOnlyNullMeansNeedServer() {
        assertNull(NumberCheck.localOnly(c, "+77010000000"))
        Blacklist.add(c, "+77010000000")
        val v = NumberCheck.localOnly(c, "87010000000")!!
        assertEquals("red", v.level)
        assertTrue(v.blacklisted)
    }
}
