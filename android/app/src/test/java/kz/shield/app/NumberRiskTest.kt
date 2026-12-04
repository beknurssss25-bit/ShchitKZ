package kz.shield.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Примеры: уверенный спам, уверенно низкий риск, неясный путь (должен включать Getcontact).
 * Дневное время = 14:00, если не указано иное. Сети нет.
 */
class NumberRiskTest {

    @Test
    fun confidentSpamRussianMobileAtNight() {
        // +7 9XX (РФ) + ночь + не в контактах: 40+30+8+12 = 90
        val r = NumberRisk.assess(NumberRisk.Input("+79166418502", inContacts = false, hour = 2))
        assertEquals(90, r.score)
        assertEquals("high", r.band)
        assertTrue(r.confident)
        assertTrue(r.reasons.any { it.contains("9XX") })
        assertTrue(r.reasons.any { it.contains("ночное") })
    }

    @Test
    fun confidentSpamSatellite() {
        // +870 Inmarsat + не в контактах: 40+45+8 = 93
        val r = NumberRisk.assess(NumberRisk.Input("+870641850221", inContacts = false, hour = 14))
        assertEquals(93, r.score)
        assertTrue(r.confident)
        assertEquals("high", r.band)
        assertTrue(r.reasons.any { it.contains("Спутниковый") || it.contains("премиум") })
    }

    @Test
    fun confidentSafeKnownContact() {
        // Валидный Kcell 701, в контактах, день, без жалоб: 40-20-25-10 = 0? wait 40-20=-20, -25=-45, -10=-55 -> 0
        val r = NumberRisk.assess(
            NumberRisk.Input("+77016418502", inContacts = true, hour = 14, reports = 0)
        )
        assertEquals(0, r.score)
        assertEquals("low", r.band)
        assertTrue(r.confident)
        assertTrue(r.reasons.any { it.contains("нумерации") })
        assertTrue(r.reasons.any { it.contains("контактах") })
    }

    @Test
    fun uncertainOrdinaryKzMobileTriggersGetcontactPath() {
        // Обычный неизвестный KZ днём, жалоб ещё нет: 40-20+8 = 28
        val r = NumberRisk.assess(NumberRisk.Input("+77016418502", inContacts = false, hour = 14))
        assertEquals(28, r.score)
        assertEquals("mid", r.band)
        assertTrue(r.uncertain)
        assertFalse(r.confident)
    }

    @Test
    fun voipPrefixIsRiskyButMayBeUncertain() {
        // 751 VoIP + не в контактах: 40+25+8 = 73 — уверенно высокий
        val r = NumberRisk.assess(NumberRisk.Input("+77516418502", inContacts = false, hour = 14))
        assertEquals(73, r.score)
        assertTrue(r.confident)
        assertTrue(r.reasons.any { it.contains("VoIP") })
    }

    @Test
    fun unassigned703IsAnomaly() {
        val r = NumberRisk.assess(NumberRisk.Input("+77036418502", inContacts = false, hour = 14))
        assertTrue(r.reasons.any { it.contains("703") })
        // 40+25+8 = 73
        assertEquals(73, r.score)
        assertTrue(r.confident)
    }

    @Test
    fun almatyLandlineIsGeographic() {
        val r = NumberRisk.assess(NumberRisk.Input("+77276418502", inContacts = false, hour = 14))
        assertTrue(r.reasons.any { it.contains("городской") })
        // 40-5+8 = 43 uncertain
        assertEquals(43, r.score)
        assertTrue(r.uncertain)
    }

    @Test
    fun reportsRaiseScore() {
        val base = NumberRisk.assess(NumberRisk.Input("+77016418502", inContacts = false, hour = 14))
        val spam = NumberRisk.assess(
            NumberRisk.Input("+77016418502", inContacts = false, hour = 14, reports = 3, reportThreshold = 3)
        )
        assertTrue(spam.score >= 70)
        assertTrue(spam.score > base.score)
        assertTrue(spam.confident)
    }

    @Test
    fun latencyUnder50ms() {
        val samples = LongArray(3000)
        // прогрев
        repeat(50) { NumberRisk.assess(NumberRisk.Input("+77016418502", hour = 14)) }
        for (i in samples.indices) {
            val n = if (i % 3 == 0) "+77016418502" else if (i % 3 == 1) "+79166418502" else "+870641850221"
            val t0 = System.nanoTime()
            NumberRisk.assess(NumberRisk.Input(n, inContacts = i % 5 == 0, hour = 14))
            samples[i] = System.nanoTime() - t0
        }
        val maxNs = samples.maxOrNull()!!
        val avgNs = samples.average()
        val maxMs = maxNs / 1_000_000.0
        val avgMs = avgNs / 1_000_000.0
        println("NumberRisk latency: avg=${"%.4f".format(avgMs)} ms, max=${"%.4f".format(maxMs)} ms, n=${samples.size}")
        assertTrue("max latency ${maxMs}ms must be < 50ms", maxMs < 50.0)
        assertTrue("average latency ${avgMs}ms should be well under 50ms", avgMs < 5.0)
    }
}
