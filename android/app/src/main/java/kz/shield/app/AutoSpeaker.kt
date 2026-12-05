package kz.shield.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * 2.5.11 «Автопроверка на громкой связи». Звонок принят (OFFHOOK) после того, как звонил (RINGING) -> открываем AlertActivity
 * с флагом auto_speaker; активность, пока видна, раз в секунду ~15 с смотрит, включена ли громкая связь, и запускает CallMonitorService.
 * Запуск микрофонного foreground-сервиса из фона запрещён (Android 12+), поэтому сам сервис стартует только из видимой активности.
 * Без звука, без вибрации, без сброса звонка.
 */
object AutoSpeaker {
    const val WINDOW_MS = 15_000L
    const val CH_AUTO = "auto_speaker"
    const val ID_AUTO = 1005
    private const val RING_VALID_MS = 3 * 60_000L

    private fun sp(c: Context) = c.getSharedPreferences("auto_speaker_state", Context.MODE_PRIVATE)

    /** Запоминаем, что входящий звонок звонил (номер может быть пустым: системная рассылка его часто не отдаёт). */
    fun noteRinging(c: Context, number: String) {
        try {
            val s = sp(c)
            val now = System.currentTimeMillis()
            val keep = if (number.isEmpty() && now - s.getLong("ring_time", 0L) < RING_VALID_MS) s.getString("ring_number", "") ?: "" else number
            s.edit().putLong("ring_time", now).putString("ring_number", keep).apply()
        } catch (_: Throwable) { }
    }

    /** Конец звонка: сбрасываем «звонил» (исходящий или пропущенный не должен запускать проверку) и убираем уведомление. */
    fun clearRing(c: Context) {
        try {
            sp(c).edit().clear().apply()
            cancelNotification(c)
        } catch (_: Throwable) { }
    }

    private fun takeRing(c: Context): String? {
        val s = sp(c)
        val t = s.getLong("ring_time", 0L)
        if (t == 0L || System.currentTimeMillis() - t > RING_VALID_MS) return null
        val n = s.getString("ring_number", "") ?: ""
        s.edit().clear().apply()
        return n
    }

    /** Звонок принят. Действуем, только если настройка включена, был входящий звонок и разрешён микрофон. */
    fun onOffhook(c: Context) {
        val app = c.applicationContext
        var number = ""
        try {
            if (!Prefs.autoSpeaker(app)) return
            number = takeRing(app) ?: return
            if (MonitorBus.running) return
            if (ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
            val intent = launchIntent(app, number)
            try {
                app.startActivity(intent)
            } catch (t: Throwable) {
                try { CallHistory.handled(app, "autoSpeaker.launch", t, number) } catch (_: Throwable) { }
            }
            // Android 10+ часто молча игнорирует запуск из фона: дублируем беззвучным уведомлением (его нажатие откроет тот же экран).
            // Если экран всё же открылся, он сам уберёт уведомление.
            postNotification(app, intent)
        } catch (t: Throwable) {
            try { CallHistory.handled(app, "autoSpeaker.offhook", t, number) } catch (_: Throwable) { }
        }
    }

    private fun launchIntent(c: Context, number: String): Intent {
        val i = Intent(c, AlertActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("auto_speaker", true)
        if (number.isNotEmpty()) {
            i.putExtra("number", number)
            val lvl = Prefs.lastLevel(c)
            if (Prefs.lastNumber(c) == number && lvl != "checking") i.putExtra("level", lvl)
        }
        return i
    }

    private fun postNotification(c: Context, intent: Intent) {
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        // отдельный канал: всплывает, но без звука и без вибрации
        nm.createNotificationChannel(NotificationChannel(CH_AUTO, "Автопроверка на громкой связи", NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(false); setSound(null, null)
        })
        val pi = PendingIntent.getActivity(c, 5, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val b = NotificationCompat.Builder(c, CH_AUTO)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(S.t("check_call"))
            .setContentText(S.t("auto_spk_notif"))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(pi)
            .setFullScreenIntent(pi, true)
            .setAutoCancel(true)
            .setSilent(true)
            .setTimeoutAfter(RING_VALID_MS)
        Notifier.notify(c, ID_AUTO, b)
    }

    fun cancelNotification(c: Context) {
        try { NotificationManagerCompat.from(c).cancel(ID_AUTO) } catch (_: Throwable) { }
    }

    /** Громкая связь включена? API 31+: устройство связи = встроенный динамик; иначе (или если система его не назвала) isSpeakerphoneOn. */
    @Suppress("DEPRECATION")
    fun speakerOn(c: Context): Boolean {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        if (Build.VERSION.SDK_INT >= 31) {
            val d = am.communicationDevice
            if (d != null) return d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        }
        return am.isSpeakerphoneOn
    }
}
