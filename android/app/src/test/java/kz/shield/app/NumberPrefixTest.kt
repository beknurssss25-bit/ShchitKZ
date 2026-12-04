package kz.shield.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class NumberPrefixTest {
    @Before fun ru() { S.lang = "ru" }

    @Test fun kzMobileByCode() {
        val i = NumberPrefix.lookup("+77015551234")!!
        assertTrue(i.line().contains("Казахстан"))
        assertTrue(i.line().contains("Kcell"))
        assertTrue(i.line().endsWith("по коду номера"))
        assertTrue(NumberPrefix.line("+77070000000").contains("Tele2"))
        assertTrue(NumberPrefix.line("+77080000000").contains("Altel"))
        assertTrue(NumberPrefix.line("+77770000000").contains("Beeline"))
    }

    @Test fun kzCities() {
        assertTrue(NumberPrefix.line("+77271234567").contains("Алматы"))
        assertTrue(NumberPrefix.line("+77172555111").contains("Астана"))
        assertTrue(NumberPrefix.line("+77242555111").contains("Кызылорда"))
        assertFalse(NumberPrefix.line("+77271234567").contains("по коду номера")) // городской, не MNP
    }

    @Test fun russiaAndOthers() {
        assertEquals("Россия, мобильный", NumberPrefix.line("+79001234567"))
        assertTrue(NumberPrefix.line("+74951234567").startsWith("Россия"))
        assertEquals("Германия", NumberPrefix.line("+4915112345678"))
        assertEquals("США или Канада", NumberPrefix.line("+14155551234"))
    }

    @Test fun unknownAndKk() {
        assertNull(NumberPrefix.lookup("abc"))
        S.lang = "kk"
        val line = NumberPrefix.line("+77015551234")
        assertTrue(line.contains("Қазақстан"))
        assertTrue(line.contains("нөмір коды бойынша"))
    }
}
