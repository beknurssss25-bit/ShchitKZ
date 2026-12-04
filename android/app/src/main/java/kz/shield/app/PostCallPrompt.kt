package kz.shield.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * После завершения звонка: если номер был жёлтым или красным и его ещё нет в чёрном списке —
 * сразу показать диалог «Добавить этот номер в чёрный список?» (Да / Нет).
 *
 * Конец звонка ловится через TelephonyCallback (Android 12+) или PhoneStateListener,
 * плюс резервный PHONE_STATE-broadcast. Если система не даёт открыть Activity из фона —
 * показывается уведомление с полноэкранным intent.
 */
object PostCallPrompt {
    private val lastState = AtomicInteger(TelephonyManager.CALL_STATE_IDLE)
    private val registered = AtomicBoolean(false)
    @Volatile private var callback: Any? = null

    fun shouldAsk(c: Context): Boolean {
        val number = Prefs.lastNumber(c)
        if (number.isEmpty()) return false
        val level = Prefs.lastLevel(c)
        if (level != "red" && level != "yellow") return false
        if (Labels.get(c, number) != Label.NONE) return false // уже помечен (мошенник/проверенный)
        if (Prefs.lastPrompted(c)) return false
        if (System.currentTimeMillis() - Prefs.lastTime(c) >= 60 * 60 * 1000L) return false
        return true
    }

    /** Вызывать, когда звонок перешёл в IDLE. Идемпотентно (флаг lastPrompted). */
    fun onCallEnded(c: Context) {
        try { onCallEndedUnsafe(c) } catch (t: Throwable) {
            try { CallHistory.handled(c.applicationContext, "onCallEnded", t) } catch (_: Throwable) { }
        }
    }

    private fun onCallEndedUnsafe(c: Context) {
        val app = c.applicationContext
        if (MonitorBus.running) CallMonitorService.stop(app)
        if (!shouldAsk(app)) return
        Prefs.setLastPrompted(app)
        val number = Prefs.lastNumber(app)
        val intent = Intent(app, PostCallActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("number", number)
        var started = false
        try {
            app.startActivity(intent)
            started = true
        } catch (_: Exception) {
            started = false
        }
        // На Android 10+ startActivity из фона часто молча игнорируется — тогда выручает full-screen intent.
        if (!started) Notifier.postCall(app, number)
        else {
            // На части прошивок активность тоже не откроется, хотя исключения нет. Дублируем FSI;
            // PostCallActivity снимет уведомление, если диалог всё же открылся.
            Notifier.postCall(app, number)
        }
    }

    /** Подписка на состояние линии. Безопасно вызывать повторно; без разрешения — просто выходит. */
    fun register(c: Context) {
        val app = c.applicationContext
        if (registered.get()) return
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return
        val tm = app.getSystemService(TelephonyManager::class.java) ?: return
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) = onState(app, state, null)
                }
                tm.registerTelephonyCallback(app.mainExecutor, cb)
                callback = cb
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) = onState(app, state, phoneNumber)
                }
                @Suppress("DEPRECATION")
                tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                callback = listener
            }
            registered.set(true)
        } catch (_: Throwable) {
            // разрешения ещё нет или система не дала подписаться: приложение работает без этого сигнала (есть резервный broadcast)
        }
    }

    private fun onState(c: Context, state: Int, phoneNumber: String? = null) {
        try {
            val prev = lastState.getAndSet(state)
            if (state == TelephonyManager.CALL_STATE_RINGING) {
                // Запасной путь к классификатору, если есть номер (на API 31+ TelephonyCallback номер не даёт).
                val n = phoneNumber ?: ""
                if (n.isNotEmpty()) {
                    try { IncomingCallGuard.start(c, n) } catch (_: Throwable) { }
                }
            }
            if (state == TelephonyManager.CALL_STATE_IDLE && prev != TelephonyManager.CALL_STATE_IDLE) {
                onCallEnded(c)
            }
        } catch (_: Throwable) { /* колбэк системы не должен ронять процесс */ }
    }
}
