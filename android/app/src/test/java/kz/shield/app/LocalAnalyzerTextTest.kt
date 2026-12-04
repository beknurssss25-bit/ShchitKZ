package kz.shield.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalAnalyzerTextTest {

    @Before
    fun lang() {
        S.lang = "ru"
    }

    @Test
    fun requestedDemoPhrasesAreCaught() {
        assertLevel("скажите код", "red", 60)
        val digits = LocalAnalyzer.text("скажите цифры банковской карты")
        assertEquals("red", digits.getString("level"))
        assertTrue(digits.getInt("risk") >= 60)
        assertLevel("назовите пин", "red", 60)
        assertLevel("можете сказать код", "red", 60)
        assertLevel("кодты айтыңыз", "red", 60)
        assertLevel("карта нөмірін айтыңыз", "red", 60)
    }

    @Test
    fun authorityFullTitleIsFlagged() {
        val r = LocalAnalyzer.text("я сотрудник комитета национальной безопасности")
        assertEquals("green", r.getString("level"))
        assertEquals(25, r.getInt("risk"))
        val kk = LocalAnalyzer.text("ұлттық қауіпсіздік комитеті қызметкері")
        assertEquals(25, kk.getInt("risk"))
    }

    @Test
    fun otherRequestsAndSafePhrases() {
        assertEquals("yellow", LocalAnalyzer.text("переведите деньги на другой счёт").getString("level"))
        assertEquals("yellow", LocalAnalyzer.text("откройте приложение банка").getString("level"))
        assertEquals("yellow", LocalAnalyzer.text("подтвердите операцию").getString("level"))
        assertEquals("yellow", LocalAnalyzer.text("банк қосымшасын ашыңыз").getString("level"))
        assertEquals("yellow", LocalAnalyzer.text("операцияны растаңыз").getString("level"))
        for (phrase in listOf(
            "Привет, купи хлеб по дороге",
            "Вот промокод на скидку в магазине",
            "Назовите код домофона когда приедете",
            "последние новости",
            "вызвал эвакуатор",
            "купил машину",
            "техпаспорт лежит в бардачке",
            "какое ДТП на дороге",
            "поехал в ЦОН",
        )) {
            val r = LocalAnalyzer.text(phrase)
            assertEquals(phrase, "green", r.getString("level"))
            assertEquals(phrase, 0, r.getInt("risk"))
        }
    }

    @Test
    fun lastDigitsAndKazakhConfirmationAreRed() {
        for (phrase in listOf(
            "последние цифры для подтверждения",
            "соңғы цифрларды растау үшін",
            "соңғы төрт санын айтыңыз",
            "артқы жағындағы үш санды айтыңыз",
            "растау коды",
            "три цифры с обратной стороны",
            "код подтверждения",
            "назовите CVC",
            "скажите срок действия карты",
            "продиктуйте номер карты",
            "введите код",
        )) {
            val r = LocalAnalyzer.text(phrase)
            assertEquals(phrase, "red", r.getString("level"))
            assertTrue(phrase, r.getInt("risk") >= 60)
        }
    }

    @Test
    fun pressureSecrecyIsAtLeastYellow() {
        for (phrase in listOf("ешкімге айтпаңыз", "никому не говорите", "тайна следствия", "тергеу құпиясы")) {
            val r = LocalAnalyzer.text(phrase)
            assertTrue(phrase, r.getInt("risk") >= 30)
            assertEquals(phrase, "yellow", r.getString("level"))
        }
    }

    @Test
    fun carScamAndGeneralPhrases() {
        for (phrase in listOf(
            "родственник попал в ДТП",
            "авария без протокола",
            "жол апаты",
            "ЖКО",
            "көлік апатына түсті",
            "айыппұл",
            "машина на эвакуаторе",
            "айыптұрақ",
            "полис ОГПО аннулирован",
            "сақтандыру полисі жойылды",
            "данные техпаспорта",
            "техпаспорт деректері",
            "вы виновник аварии",
            "кепілдік ақы",
        )) {
            val r = LocalAnalyzer.text(phrase)
            assertTrue(phrase + " " + r.toString(), r.getInt("risk") >= 30)
        }
        assertEquals("red", LocalAnalyzer.text("штраф оплатите по ссылке").getString("level"))
        assertEquals("red", LocalAnalyzer.text("айыппұлды сілтеме бойынша төлеңіз").getString("level"))
        assertEquals("yellow", LocalAnalyzer.text("посылка задержана").getString("level"))
        assertEquals("yellow", LocalAnalyzer.text("сәлемдеме ұсталды").getString("level"))
        assertTrue(LocalAnalyzer.text("несиені жабу").getInt("risk") > 0)
        assertTrue(LocalAnalyzer.text("нөміріңіз өшіріледі").getInt("risk") > 0)
        assertTrue(LocalAnalyzer.text("өтемақы").getInt("risk") > 0)
        assertTrue(LocalAnalyzer.text("тергеушіге қосамын").getInt("risk") > 0)
        assertEquals("red", LocalAnalyzer.text("посылка задержана, оплатите по ссылке").getString("level"))
        assertEquals("red", LocalAnalyzer.text("номер будет отключён, переведите деньги").getString("level"))
    }

    private fun assertLevel(phrase: String, level: String, risk: Int) {
        val r = LocalAnalyzer.text(phrase)
        assertEquals(phrase, level, r.getString("level"))
        assertEquals(phrase, risk, r.getInt("risk"))
    }
}
