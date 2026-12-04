package kz.shield.app

/**
 * 2.5.0: обработка одного куска звука — уровень, тишина, сглаживание. Без Android: оценщик подставляется
 * (в приложении — Api.scoreVoiceChunk, в тестах — заглушка). Не потокобезопасен: вызывать из одного потока.
 * Куски нигде не хранятся: после вызова [onChunk] ссылка на массив не удерживается.
 */
class VoiceGuardEngine(
    private val scorer: (ByteArray) -> Score,
    minScored: Int = VoiceGuardLogic.MIN_SCORED,
) {
    sealed class Score {
        data class Ok(val fake: Int) : Score()
        object TooQuiet : Score()     // сервер счёл кусок слишком тихим/коротким
        object Busy : Score()         // сервер занят — кусок пропускаем, без ошибки
        object Unavailable : Score()  // у сервера нет модели (запасной Hugging Face и т.п.)
        object Failed : Score()       // сеть/ошибка
    }

    private val smoother = VoiceGuardLogic.Smoother(minScored = minScored)
    val silence = VoiceGuardLogic.SilenceTracker()
    private var failures = 0
    var state = VoiceGuardBus.State(VoiceGuardBus.Phase.LISTENING)
        private set

    fun reset() { smoother.reset(); silence.reset(); failures = 0; state = VoiceGuardBus.State(VoiceGuardBus.Phase.LISTENING) }

    val silenced get() = silence.state == VoiceGuardLogic.Mic.SILENCED

    fun onChunk(pcm: ByteArray): VoiceGuardBus.State {
        val a = VoiceGuardLogic.classify(VoiceGuardLogic.rms(pcm))
        val mic = silence.onChunk(a)
        state = when {
            a == VoiceGuardLogic.Audio.SILENT ->
                if (mic == VoiceGuardLogic.Mic.SILENCED) VoiceGuardBus.State(VoiceGuardBus.Phase.UNAVAILABLE) else state.copy(phase = VoiceGuardBus.Phase.LISTENING)
            a == VoiceGuardLogic.Audio.QUIET -> state.copy(phase = VoiceGuardBus.Phase.QUIET)
            else -> when (val s = scorer(pcm)) {
                is Score.Ok -> {
                    failures = 0
                    val lvl = smoother.add(s.fake)
                    VoiceGuardBus.State(VoiceGuardBus.Phase.LISTENING, lvl, smoother.count)
                }
                Score.TooQuiet -> state.copy(phase = VoiceGuardBus.Phase.QUIET)
                Score.Busy -> state
                Score.Unavailable -> VoiceGuardBus.State(VoiceGuardBus.Phase.SERVER_DOWN)
                Score.Failed -> { failures++; if (failures >= 2) VoiceGuardBus.State(VoiceGuardBus.Phase.SERVER_DOWN) else state }
            }
        }
        return state
    }

    companion object {
        /** Разбор ответа /voice-live/score. */
        fun parse(j: org.json.JSONObject): Score = when {
            j.optBoolean("only_main_server") || !j.optBoolean("available", true) -> Score.Unavailable
            j.optBoolean("busy") -> Score.Busy
            j.optBoolean("scored") -> Score.Ok(j.optInt("fake_score", 50))
            j.optString("reason") in setOf("too_quiet", "too_short") -> Score.TooQuiet
            else -> Score.Failed
        }
    }
}
