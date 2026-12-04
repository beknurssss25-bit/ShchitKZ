package kz.shield.app

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Один мягкий короткий вибросигнал и тихий звуковой сигнал, когда проверка номера закончилась.
 * Играется один раз на одну проверку (по checkStartMs). Не блокирует звонок и не повторяется.
 */
object FinishCue {
    @Volatile var lastPlayedStart: Long = -1L
        private set
    @Volatile var playCount: Int = 0
        private set
    /** В тестах можно отключить реальное вибро/тон. */
    @Volatile var enabled: Boolean = true

    fun resetForTests() {
        lastPlayedStart = -1L
        playCount = 0
        enabled = true
    }

    fun play(c: Context, startMs: Long = 0L) {
        if (startMs != 0L && lastPlayedStart == startMs) return
        lastPlayedStart = startMs
        playCount++
        if (!enabled) return
        softBuzz(c)
        chime()
    }

    private fun softBuzz(c: Context) {
        try {
            val v: Vibrator? = if (Build.VERSION.SDK_INT >= 31)
                c.getSystemService(VibratorManager::class.java)?.defaultVibrator
            else @Suppress("DEPRECATION") (c.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)
            if (v == null || !v.hasVibrator()) return
            // Короткий слабый импульс (~50 мс, амплитуда 64 из 255) — не тревожный паттерн входящего.
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(50, 64))
            else @Suppress("DEPRECATION") v.vibrate(50)
        } catch (_: Throwable) { }
    }

    private fun chime() {
        var tg: ToneGenerator? = null
        try {
            tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 40)
            // Короткое подтверждение (не мелодия звонка и не сирена).
            tg.startTone(ToneGenerator.TONE_PROP_ACK, 180)
        } catch (_: Throwable) {
        } finally {
            try {
                // Отпускаем генератор чуть позже, чтобы тон успел прозвучать.
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    try { tg?.release() } catch (_: Throwable) { }
                }, 300)
            } catch (_: Throwable) {
                try { tg?.release() } catch (_: Throwable) { }
            }
        }
    }
}
