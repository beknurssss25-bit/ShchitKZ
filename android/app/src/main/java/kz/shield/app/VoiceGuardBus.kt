package kz.shield.app

import android.os.Handler
import android.os.Looper

/** Живое состояние проверки голоса: сервис -> открытый экран. Всё на главном потоке. */
object VoiceGuardBus {
    enum class Phase { OFF, WAITING, LISTENING, UNAVAILABLE, SERVER_DOWN, QUIET }

    data class State(
        val phase: Phase = Phase.OFF,
        val level: VoiceGuardLogic.Level = VoiceGuardLogic.Level.COLLECTING,
        val scored: Int = 0,
    )

    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<(State) -> Unit>()
    @Volatile var state = State()
        private set

    fun post(s: State) = main.post { state = s; listeners.toList().forEach { try { it(s) } catch (_: Throwable) { } } }
    fun add(l: (State) -> Unit) { listeners += l }
    fun remove(l: (State) -> Unit) { listeners -= l }
}
