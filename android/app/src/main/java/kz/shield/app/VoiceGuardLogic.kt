package kz.shield.app

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 2.5.0 «Голос во время звонка»: чистая логика без Android (проверяется юнит-тестами).
 *  - уровень звука куска и определение «система отдала тишину» (звонок WhatsApp держит микрофон);
 *  - сглаживание оценок по последним N кускам и трёхуровневая метка с гистерезисом;
 *  - нарезка записи на куски.
 * Оценки вероятностные: метка никогда не говорит «точно».
 */
object VoiceGuardLogic {
    const val SR = 16000
    const val CHUNK_SEC = 4
    const val WINDOW = 5           // сколько последних оценок учитываем
    const val MIN_SCORED = 3       // меньше — метка «слушаю…»
    const val CONFIRM = 2          // смена метки только если новый уровень выпал подряд столько раз
    const val SILENT_RMS = 0.0003  // ниже — цифровая тишина (микрофон отдан другому приложению)
    const val QUIET_RMS = 0.004    // ниже — слишком тихо для оценки (шум, не речь)
    const val SILENCED_CHUNKS = 3  // подряд кусков тишины => «недоступно»
    const val AI_AT = 70           // оценка куска >= — «ИИ-подобный»
    const val REAL_AT = 30         // оценка куска <= — «настоящий»
    const val MODE_IN_COMMUNICATION = 3  // = AudioManager.MODE_IN_COMMUNICATION (звонок WhatsApp/Telegram/Zoom…)
    const val MODE_IN_CALL = 2           // = AudioManager.MODE_IN_CALL (обычный звонок: им занят CallMonitorService)

    enum class Audio { SILENT, QUIET, OK }
    enum class Level { COLLECTING, REAL, UNSURE, AI }
    enum class Mic { ACTIVE, QUIET, SILENCED }

    /** Среднеквадратичный уровень PCM16 little-endian, 0..1. */
    fun rms(pcm: ByteArray, len: Int = pcm.size): Double {
        val n = len / 2
        if (n <= 0) return 0.0
        var sum = 0.0
        for (i in 0 until n) {
            val v = ((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xff)).toShort() / 32768.0
            sum += v * v
        }
        return sqrt(sum / n)
    }

    fun peak(pcm: ByteArray, len: Int = pcm.size): Double {
        var p = 0
        for (i in 0 until len / 2) {
            val v = abs(((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xff)).toShort().toInt())
            if (v > p) p = v
        }
        return p / 32768.0
    }

    fun classify(rms: Double): Audio = when {
        rms < SILENT_RMS -> Audio.SILENT
        rms < QUIET_RMS -> Audio.QUIET
        else -> Audio.OK
    }

    fun isVoipMode(mode: Int) = mode == MODE_IN_COMMUNICATION

    /** Считает подряд идущие куски тишины. Три подряд — микрофон отдан звонку (или закрыт системой). */
    class SilenceTracker(private val limit: Int = SILENCED_CHUNKS) {
        private var run = 0
        @Volatile var state = Mic.ACTIVE
            private set
        fun onChunk(a: Audio): Mic {
            when (a) {
                Audio.SILENT -> { run++; if (run >= limit) state = Mic.SILENCED }
                Audio.QUIET -> { run = 0; state = Mic.QUIET }
                Audio.OK -> { run = 0; state = Mic.ACTIVE }
            }
            return state
        }
        fun reset() { run = 0; state = Mic.ACTIVE }
    }

    /** Уровень по окну оценок: доля «ИИ-подобных» и «настоящих» кусков (одна выбросная оценка ничего не решает). */
    fun rawLevel(scores: List<Int>, minScored: Int = MIN_SCORED): Level {
        if (scores.size < minScored) return Level.COLLECTING
        val n = scores.size.toDouble()
        val ai = scores.count { it >= AI_AT } / n
        val real = scores.count { it <= REAL_AT } / n
        return when {
            ai >= 0.7 -> Level.AI
            real >= 0.6 -> Level.REAL
            else -> Level.UNSURE
        }
    }

    /** Скользящее окно + гистерезис. [add] возвращает метку, которую можно показывать. */
    class Smoother(private val window: Int = WINDOW, private val minScored: Int = MIN_SCORED, private val confirm: Int = CONFIRM) {
        private val scores = ArrayDeque<Int>()
        var shown = Level.COLLECTING
            private set
        private var pending: Level? = null
        private var pendingCount = 0
        val count get() = scores.size

        fun add(fakeScore: Int): Level {
            scores.addLast(fakeScore.coerceIn(0, 100))
            while (scores.size > window) scores.removeFirst()
            val raw = rawLevel(scores.toList(), minScored)
            when {
                raw == shown -> { pending = null; pendingCount = 0 }
                shown == Level.COLLECTING -> { shown = raw; pending = null; pendingCount = 0 }  // первая метка сразу
                raw == Level.COLLECTING -> Unit
                else -> {
                    if (pending == raw) pendingCount++ else { pending = raw; pendingCount = 1 }
                    if (pendingCount >= confirm) { shown = raw; pending = null; pendingCount = 0 }
                }
            }
            return shown
        }

        fun reset() { scores.clear(); shown = Level.COLLECTING; pending = null; pendingCount = 0 }
    }

    /** Режет запись PCM16 на куски по [chunkSec] с; хвост короче [minTailSec] отбрасывается. */
    fun split(pcm: ByteArray, chunkSec: Int = CHUNK_SEC, minTailSec: Double = 1.5): List<ByteArray> {
        val size = SR * 2 * chunkSec
        val out = ArrayList<ByteArray>()
        var off = 0
        while (off < pcm.size) {
            val end = minOf(pcm.size, off + size)
            if (end - off >= minTailSec * SR * 2 || off == 0 && end == pcm.size && end > 0) out.add(pcm.copyOfRange(off, end))
            off = end
        }
        return out
    }

    /**
     * Полноэкранное предупреждение «Возможно мошенник, бросайте трубку» — РОВНО ОДИН раз за звонок.
     * Срабатывает, когда показанная (сглаженная, подтверждённая) метка = ИИ: >=70% кусков окна «ИИ-подобные», кусков >= 3.
     * Не срабатывает, если номер известен и это сохранённый контакт ([knownSavedContact]).
     * [reset] вызывается, когда звонок закончился.
     */
    class WarnGate {
        @Volatile private var fired = false
        fun shouldWarn(shown: Level, knownSavedContact: Boolean = false): Boolean {
            if (fired || shown != Level.AI || knownSavedContact) return false
            fired = true
            return true
        }
        fun reset() { fired = false }
        val hasFired get() = fired
    }
}
