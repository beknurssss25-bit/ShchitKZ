package kz.shield.app

import kz.shield.app.VoiceGuardBus.Phase as P
import kz.shield.app.VoiceGuardLogic.Audio
import kz.shield.app.VoiceGuardLogic.Level
import kz.shield.app.VoiceGuardLogic.Mic
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin

/** 2.5.0 «Голос во время звонка»: уровни звука, тишина, сглаживание, движок. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceGuardTest {
    private fun pcm(sec: Double, amp: Double): ByteArray {
        val n = (sec * VoiceGuardLogic.SR).toInt()
        val b = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) b.putShort((amp * 32767 * sin(2 * Math.PI * 220 * i / VoiceGuardLogic.SR)).toInt().toShort())
        return b.array()
    }

    // ---------- уровень звука и тишина ----------
    @Test fun rmsOfSilenceIsZeroAndClassifiedSilent() {
        val z = ByteArray(VoiceGuardLogic.SR * 2 * 4)
        assertEquals(0.0, VoiceGuardLogic.rms(z), 0.0)
        assertEquals(Audio.SILENT, VoiceGuardLogic.classify(VoiceGuardLogic.rms(z)))
    }
    @Test fun speechLevelIsOk_quietIsQuiet() {
        assertEquals(Audio.OK, VoiceGuardLogic.classify(VoiceGuardLogic.rms(pcm(1.0, 0.2))))
        assertEquals(Audio.QUIET, VoiceGuardLogic.classify(VoiceGuardLogic.rms(pcm(1.0, 0.002))))
        assertEquals(Audio.SILENT, VoiceGuardLogic.classify(VoiceGuardLogic.rms(pcm(1.0, 0.0001))))
    }
    @Test fun rmsOfSineIsAmpOverSqrt2() = assertEquals(0.5 / Math.sqrt(2.0), VoiceGuardLogic.rms(pcm(1.0, 0.5)), 0.005)
    @Test fun voipDetectedOnlyInCommunicationMode() {
        assertTrue(VoiceGuardLogic.isVoipMode(3))     // MODE_IN_COMMUNICATION
        assertFalse(VoiceGuardLogic.isVoipMode(2))    // MODE_IN_CALL: обычный звонок — CallMonitorService
        assertFalse(VoiceGuardLogic.isVoipMode(0))    // MODE_NORMAL
        assertEquals(android.media.AudioManager.MODE_IN_COMMUNICATION, VoiceGuardLogic.MODE_IN_COMMUNICATION)
        assertEquals(android.media.AudioManager.MODE_IN_CALL, VoiceGuardLogic.MODE_IN_CALL)
    }

    @Test fun threeSilentChunksMeanSilencedAndRecovers() {
        val t = VoiceGuardLogic.SilenceTracker()
        assertEquals(Mic.ACTIVE, t.onChunk(Audio.SILENT))
        assertEquals(Mic.ACTIVE, t.onChunk(Audio.SILENT))
        assertEquals(Mic.SILENCED, t.onChunk(Audio.SILENT))
        assertEquals(Mic.SILENCED, t.onChunk(Audio.SILENT))
        assertEquals(Mic.ACTIVE, t.onChunk(Audio.OK))       // звонок закончился — звук вернулся
    }
    @Test fun oneOkChunkResetsSilenceRun() {
        val t = VoiceGuardLogic.SilenceTracker()
        t.onChunk(Audio.SILENT); t.onChunk(Audio.SILENT); t.onChunk(Audio.OK); t.onChunk(Audio.SILENT)
        assertEquals(Mic.ACTIVE, t.state)
        assertEquals(Mic.QUIET, t.onChunk(Audio.QUIET))
    }

    // ---------- сглаживание ----------
    @Test fun noLabelBeforeThreeScored() {
        val s = VoiceGuardLogic.Smoother()
        assertEquals(Level.COLLECTING, s.add(100)); assertEquals(Level.COLLECTING, s.add(100))
        assertEquals(Level.AI, s.add(100))
    }
    @Test fun singleOutlierDoesNotFlipReal() {
        val s = VoiceGuardLogic.Smoother()
        listOf(0, 1, 0, 0).forEach { s.add(it) }
        assertEquals(Level.REAL, s.shown)
        s.add(100)   // как на реальной речи: один выброс 100
        assertEquals(Level.REAL, s.shown)
    }
    @Test fun mixedWindowIsUnsure() {
        val s = VoiceGuardLogic.Smoother()
        listOf(0, 100, 0, 100, 50).forEach { s.add(it) }
        assertEquals(Level.UNSURE, s.shown)
    }
    @Test fun realToAiNeedsSeveralChunksNotOne() {
        val s = VoiceGuardLogic.Smoother()
        repeat(5) { s.add(2) }
        assertEquals(Level.REAL, s.shown)
        repeat(3) { s.add(99) }    // окно 2,2,99,99,99: ни «ИИ», ни «настоящий», но смена метки ещё не подтверждена
        assertEquals(Level.REAL, s.shown)
        repeat(2) { s.add(99) }
        assertEquals(Level.AI, s.shown)
    }
    @Test fun aiBackToRealRequiresSustainedRealChunks() {
        val s = VoiceGuardLogic.Smoother()
        repeat(5) { s.add(98) }
        assertEquals(Level.AI, s.shown)
        s.add(3); assertEquals(Level.AI, s.shown)
        repeat(4) { s.add(3) }
        assertEquals(Level.REAL, s.shown)
    }
    @Test fun scoresAreClampedAndResetClears() {
        val s = VoiceGuardLogic.Smoother()
        repeat(3) { s.add(500) }
        assertEquals(Level.AI, s.shown)
        s.reset(); assertEquals(Level.COLLECTING, s.shown); assertEquals(0, s.count)
    }
    @Test fun rawLevelThresholds() {
        assertEquals(Level.COLLECTING, VoiceGuardLogic.rawLevel(listOf(100, 100)))
        assertEquals(Level.AI, VoiceGuardLogic.rawLevel(listOf(70, 70, 70)))
        assertEquals(Level.REAL, VoiceGuardLogic.rawLevel(listOf(30, 30, 30)))
        assertEquals(Level.UNSURE, VoiceGuardLogic.rawLevel(listOf(31, 69, 50)))
    }

    // ---------- нарезка ----------
    @Test fun splitTenSecondsIntoFourFourTwo() {
        val parts = VoiceGuardLogic.split(ByteArray(VoiceGuardLogic.SR * 2 * 10))
        assertEquals(listOf(4, 4, 2), parts.map { it.size / (VoiceGuardLogic.SR * 2) })
    }
    @Test fun splitDropsTinyTail() {
        assertEquals(1, VoiceGuardLogic.split(ByteArray(VoiceGuardLogic.SR * 2 * 4 + 1000)).size)
    }

    // ---------- движок: тишина не уходит на сервер ----------
    @Test fun silenceNeverReachesScorerAndShowsUnavailable() {
        var calls = 0
        val e = VoiceGuardEngine({ calls++; VoiceGuardEngine.Score.Ok(99) })
        val z = ByteArray(VoiceGuardLogic.SR * 2 * 4)
        e.onChunk(z); e.onChunk(z)
        assertEquals(VoiceGuardBus.Phase.LISTENING, e.state.phase)
        e.onChunk(z)
        assertEquals(VoiceGuardBus.Phase.UNAVAILABLE, e.state.phase)
        assertTrue(e.silenced)
        assertEquals(0, calls)
    }
    @Test fun audioReturningRecoversFromUnavailable() {
        val e = VoiceGuardEngine({ VoiceGuardEngine.Score.Ok(1) })
        val z = ByteArray(VoiceGuardLogic.SR * 2 * 4)
        repeat(3) { e.onChunk(z) }
        val st = e.onChunk(pcm(4.0, 0.3))
        assertEquals(VoiceGuardBus.Phase.LISTENING, st.phase); assertFalse(e.silenced)
    }
    @Test fun engineProducesRealThenAi() {
        var next = 2
        val e = VoiceGuardEngine({ VoiceGuardEngine.Score.Ok(next) })
        val sp = pcm(4.0, 0.3)
        repeat(3) { e.onChunk(sp) }
        assertEquals(Level.REAL, e.state.level)
        next = 99
        repeat(5) { e.onChunk(sp) }
        assertEquals(Level.AI, e.state.level); assertEquals(5, e.state.scored)
    }
    @Test fun quietChunkIsNotScored() {
        var calls = 0
        val e = VoiceGuardEngine({ calls++; VoiceGuardEngine.Score.Ok(50) })
        assertEquals(VoiceGuardBus.Phase.QUIET, e.onChunk(pcm(4.0, 0.002)).phase)
        assertEquals(0, calls)
    }
    @Test fun serverProblemsAreNeutral() {
        val sp = pcm(4.0, 0.3)
        val un = VoiceGuardEngine({ VoiceGuardEngine.Score.Unavailable })
        assertEquals(VoiceGuardBus.Phase.SERVER_DOWN, un.onChunk(sp).phase)
        val f = VoiceGuardEngine({ VoiceGuardEngine.Score.Failed })
        assertEquals(VoiceGuardBus.Phase.LISTENING, f.onChunk(sp).phase)   // одна ошибка — не пугаем
        assertEquals(VoiceGuardBus.Phase.SERVER_DOWN, f.onChunk(sp).phase)
        val b = VoiceGuardEngine({ VoiceGuardEngine.Score.Busy })
        assertEquals(VoiceGuardBus.Phase.LISTENING, b.onChunk(sp).phase)
    }
    @Test fun parseServerReplies() {
        assertEquals(VoiceGuardEngine.Score.Ok(83), VoiceGuardEngine.parse(JSONObject("""{"available":true,"scored":true,"fake_score":83}""")))
        assertEquals(VoiceGuardEngine.Score.Unavailable, VoiceGuardEngine.parse(JSONObject("""{"available":false,"only_main_server":true}""")))
        assertEquals(VoiceGuardEngine.Score.Busy, VoiceGuardEngine.parse(JSONObject("""{"available":true,"busy":true,"scored":false}""")))
        assertEquals(VoiceGuardEngine.Score.TooQuiet, VoiceGuardEngine.parse(JSONObject("""{"available":true,"scored":false,"reason":"too_quiet"}""")))
        assertEquals(VoiceGuardEngine.Score.Failed, VoiceGuardEngine.parse(JSONObject("""{"available":true,"scored":false,"reason":"?"}""")))
    }

    // ---------- строки и опт-ин ----------
    @Test fun labelsRuAndKkAndOptInDefaultOff() {
        val c = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        assertFalse(Prefs.voiceGuard(c)); Prefs.setVoiceGuard(c, true); assertTrue(Prefs.voiceGuard(c))
        S.lang = "ru"
        assertEquals("Голос: похож на настоящий", levelText(Level.REAL))
        assertEquals("Голос: не уверено", levelText(Level.UNSURE))
        assertEquals("Возможно ИИ-голос", levelText(Level.AI))
        S.lang = "kk"
        assertTrue(levelText(Level.REAL) != "vg_real" && S.t("vg_ai_warn") != "vg_ai_warn")
        S.lang = "ru"
    }

    @Test fun noVibrationInVoiceGuardFiles() {
        val dir = java.io.File("src/main/java/kz/shield/app")
        for (n in listOf("VoipVoiceGuardService.kt", "VoiceGuardActivity.kt", "VoiceGuardLogic.kt", "VoiceGuardEngine.kt", "VoiceGuardBus.kt", "VoiceGuardUi.kt", "VoiceWarnActivity.kt")) {
            val t = java.io.File(dir, n).readText()
            assertFalse("$n must not vibrate", Regex("Vibrator|VibrationEffect|vibrate\\(|setVibrate|VIBRATION").containsMatchIn(t.replace("enableVibration(false)", "")))
        }
    }

    // ---------- 2.5.0 правка: живой звонок молчит, пока нет настоящей оценки ----------

    @Test fun withoutRealScoreOnlyNeutralActiveText() {
        for (lang in listOf("ru", "kk")) {
            S.lang = lang
            val neutral = S.t("vg_n_active")
            assertEquals(if (lang == "ru") "Защита звонка активна" else "Қоңырау қорғанысы белсенді", neutral)
            for (ph in P.values()) {
                if (ph == P.LISTENING) continue
                assertEquals("$lang $ph", neutral, VoiceGuardUi.statusText(VoiceGuardBus.State(ph, Level.AI, 9)))
            }
            assertEquals(neutral, VoiceGuardUi.statusText(VoiceGuardBus.State(P.LISTENING, Level.COLLECTING, 1)))
            assertEquals(levelText(Level.REAL), VoiceGuardUi.statusText(VoiceGuardBus.State(P.LISTENING, Level.REAL, 4)))
        }
        S.lang = "ru"
    }

    @Test fun noUnavailableOrUploadPromptsReachableFromLiveFlow() {
        // 1) этих строк больше нет вообще
        for (lang in listOf("ru", "kk")) {
            S.lang = lang
            for (k in listOf("vg_unavailable", "vg_fallback", "vg_server", "vg_quiet", "vg_manual", "vg_recording", "vg_manual_hint", "vg_note_btn", "vg_wait", "vg_n_wait", "vg_collecting"))
                assertEquals("string $k must be removed", k, S.t(k))
            // 2) в оставшихся vg_* нет «недоступно» / «записать 10 секунд» / «загрузить голосовое»
            val bad = Regex("недоступ|қолжетімсіз|10 секунд|10 секунд жазу|Проверить голосовое|Дауыстық хабарламаны тексеру", RegexOption.IGNORE_CASE)
            for (k in listOf("vg_title", "vg_intro", "vg_consent", "vg_agree", "vg_start", "vg_start_hint", "vg_stop", "vg_off_btn", "vg_limits", "vg_off",
                "vg_n_title", "vg_n_active", "vg_real", "vg_unsure", "vg_ai", "vg_ai_warn", "vg_disclaimer", "vg_disclaimer_short", "vg_ok"))
                assertFalse("$lang $k: ${S.t(k)}", bad.containsMatchIn(S.t(k)))
        }
        S.lang = "ru"
        // 3) код живого экрана/сервиса не ссылается на удалённые строки, ручную запись и экран загрузки голосового
        val dir = java.io.File("src/main/java/kz/shield/app")
        for (n in listOf("VoipVoiceGuardService.kt", "VoiceGuardActivity.kt", "VoiceGuardUi.kt", "VoiceWarnActivity.kt")) {
            val t = java.io.File(dir, n).readText().lines().filterNot { it.trim().startsWith("*") || it.trim().startsWith("//") || it.trim().startsWith("/**") }.joinToString("\n")
            assertFalse("$n", Regex("vg_unavailable|vg_fallback|vg_manual|vg_note_btn|vg_server|vg_quiet|VoiceNoteActivity|recordAndScore").containsMatchIn(t))
        }
    }

    @Test fun warnGateFiresOncePerCallAndOnlyForAi() {
        val g = VoiceGuardLogic.WarnGate()
        assertFalse(g.shouldWarn(Level.COLLECTING)); assertFalse(g.shouldWarn(Level.REAL)); assertFalse(g.shouldWarn(Level.UNSURE))
        assertTrue(g.shouldWarn(Level.AI))
        assertFalse(g.shouldWarn(Level.AI))                         // тот же звонок: повторов нет
        assertFalse(g.shouldWarn(Level.REAL)); assertFalse(g.shouldWarn(Level.AI))   // даже если метка «мигнула» и вернулась
        g.reset()                                                  // звонок закончился
        assertTrue(g.shouldWarn(Level.AI))                         // новый звонок — снова можно
    }

    @Test fun warnGateSkipsSavedContact() {
        val g = VoiceGuardLogic.WarnGate()
        assertFalse(g.shouldWarn(Level.AI, knownSavedContact = true))
        assertFalse(g.hasFired)
    }

    @Test fun warningTriggersOnlyOnConfidentAiThroughEngineAndGate() {
        val sp = pcm(4.0, 0.3); val g = VoiceGuardLogic.WarnGate(); var fires = 0
        var next = 99
        val e = VoiceGuardEngine({ VoiceGuardEngine.Score.Ok(next) })
        // два куска «ИИ» — ещё меньше трёх, окна нет
        repeat(2) { if (g.shouldWarn(e.onChunk(sp).level)) fires++ }
        assertEquals(0, fires)
        repeat(6) { if (g.shouldWarn(e.onChunk(sp).level)) fires++ }
        assertEquals(1, fires)
        // «не уверено» (смесь) не предупреждает
        val g2 = VoiceGuardLogic.WarnGate(); val seq = listOf(100, 0, 100, 0, 50).iterator()
        val e2 = VoiceGuardEngine({ VoiceGuardEngine.Score.Ok(seq.next()) })
        repeat(5) { assertFalse(g2.shouldWarn(e2.onChunk(sp).level)) }
    }

    @Test fun warningNotificationIsFullScreenSilentAndHeadsUpCapable() {
        val c = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        VoipVoiceGuardService.ensureChannels(c)
        S.lang = "ru"
        val n = VoiceWarnActivity.buildNotification(c).build()
        assertTrue("full-screen intent", n.fullScreenIntent != null)
        assertTrue("content intent (heads-up tap)", n.contentIntent != null)
        assertEquals(androidx.core.app.NotificationCompat.PRIORITY_HIGH, n.priority)
        assertTrue(n.vibrate == null || n.vibrate.isEmpty())
        assertEquals("Возможно мошенник, бросайте трубку", n.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
        val nm = c.getSystemService(android.app.NotificationManager::class.java)
        val ch = nm.getNotificationChannel(VoipVoiceGuardService.CH_WARN)
        assertEquals(android.app.NotificationManager.IMPORTANCE_HIGH, ch.importance)
        assertFalse(ch.shouldVibrate()); assertTrue(ch.sound == null)
        val live = nm.getNotificationChannel(VoipVoiceGuardService.CH_LIVE)
        assertFalse(live.shouldVibrate()); assertTrue(live.sound == null)
    }

    @Test fun fullScreenWarningActivityRuKkAndDismiss() {
        for ((lang, text, ok) in listOf(Triple("ru", "Возможно мошенник, бросайте трубку", "Понятно"), Triple("kk", S.t("vg_ai_warn"), "Түсінікті"))) {
            S.lang = lang
            val a = org.robolectric.Robolectric.buildActivity(VoiceWarnActivity::class.java).setup()
            val act = a.get()
            val big = act.findViewById<android.widget.TextView>(R.id.vg_warn_text)
            val btn = act.findViewById<android.widget.TextView>(R.id.vg_warn_ok)
            assertEquals(if (lang == "kk") "Алаяқ болуы мүмкін, тұтқаны қойыңыз" else text, big.text.toString())
            assertEquals(ok, btn.text.toString())
            assertEquals(34f, big.textSize / act.resources.displayMetrics.scaledDensity, 0.5f)
            btn.performClick()
            assertTrue(act.isFinishing)
        }
        S.lang = "ru"
    }
}
