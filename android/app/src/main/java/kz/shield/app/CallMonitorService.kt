package kz.shield.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Foreground-сервис «Проверить звонок»: пишет МИКРОФОН (пользователь включил громкую связь)
 * кусками по 5 секунд (WAV 16 кГц mono), отправляет на /analyze-audio и обновляет экран предупреждения.
 *
 * Почему не MediaProjection/AudioPlaybackCapture: системный захват не отдаёт звук с usage
 * VOICE_COMMUNICATION (звонки), а источник VOICE_CALL доступен только системным приложениям.
 */
class CallMonitorService : Service() {
    companion object {
        const val SR = 16000
        const val CHUNK_SEC = 5
        const val MAX_MINUTES = 15
        const val ACTION_STOP = "kz.shield.app.STOP"

        /**
         * Запуск проверки разговора. На Android 14 сервис с типом microphone нельзя запускать без RECORD_AUDIO
         * (SecurityException в startForeground) и из фона (ForegroundServiceStartNotAllowedException) —
         * поэтому проверяем заранее и ловим всё; false = не запущено, вызывающий покажет сообщение.
         */
        fun start(c: Context, number: String): Boolean = try {
            if (ContextCompat.checkSelfPermission(c, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) false
            else {
                ContextCompat.startForegroundService(c, Intent(c, CallMonitorService::class.java).putExtra("number", number))
                true
            }
        } catch (t: Throwable) {
            try { CallHistory.handled(c, "monitor.start", t, number) } catch (_: Throwable) { }
            false
        }

        fun stop(c: Context) {
            try {
                c.startService(Intent(c, CallMonitorService::class.java).setAction(ACTION_STOP))
            } catch (_: Throwable) {
                // startService из фона запрещён (Android 8+): останавливаем напрямую
                try { c.stopService(Intent(c, CallMonitorService::class.java)) } catch (_: Throwable) { }
            }
        }
    }

    @Volatile private var active = false
    private var worker: Thread? = null
    private val uploader = Executors.newSingleThreadExecutor()
    private var maxLevel = "green"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopAll(); return START_NOT_STICKY }
        if (active) return START_NOT_STICKY
        val number = intent?.getStringExtra("number") ?: ""
        val type = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        try {
            // Без RECORD_AUDIO тип microphone на Android 14 даёт SecurityException — сначала проверка, потом startForeground.
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                throw SecurityException("RECORD_AUDIO not granted")
            ServiceCompat.startForeground(this, Notifier.ID_MONITOR, buildNotif(S.t("listening")), type)
        } catch (t: Throwable) {
            try { CallHistory.handled(this, "monitor.startForeground", t, number) } catch (_: Throwable) { }
            stopAll(); return START_NOT_STICKY
        }
        active = true
        MonitorBus.reset(); MonitorBus.setRunning(true)
        val session = UUID.randomUUID().toString()
        worker = Thread {
            try {
                recordLoop(number, session)
            } catch (t: Throwable) {
                // AudioRecord/ресурсы могут бросить что угодно (IllegalStateException и др.): не роняем процесс.
                try { CallHistory.handled(this, "monitor.record", t, number) } catch (_: Throwable) { }
                MonitorBus.post(org.json.JSONObject().put("level", "unknown").put("error", S.f("net_error", t.javaClass.simpleName)))
                stopAll()
            }
        }.also { it.name = "shield-monitor"; it.start() }
        return START_NOT_STICKY
    }

    private fun buildNotif(text: String): android.app.Notification {
        val open = PendingIntent.getActivity(this, 2, Intent(this, AlertActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getBroadcast(this, 4, Intent(this, MonitorStopReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, Notifier.CH_MONITOR)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(S.t("monitor_notif"))
            .setContentText(text)
            .setOngoing(true).setContentIntent(open)
            .addAction(0, S.t("stop_check"), stop)
            .build()
    }

    @SuppressLint("MissingPermission")
    private fun recordLoop(number: String, session: String) {
        val minBuf = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, SR * 2))
        } catch (e: Exception) { stopAll(); return }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); stopAll(); return }
        try { rec.startRecording() } catch (t: Throwable) { rec.release(); throw t }
        val chunkBytes = SR * 2 * CHUNK_SEC
        val deadline = System.currentTimeMillis() + MAX_MINUTES * 60_000L
        var silentChunks = 0
        try {
            while (active && System.currentTimeMillis() < deadline) {
                val pcm = ByteArray(chunkBytes)
                var off = 0
                while (active && off < chunkBytes) {
                    val n = rec.read(pcm, off, chunkBytes - off)
                    if (n <= 0) break
                    off += n
                }
                if (off < SR) continue
                // Android во время звонка может отдавать приложению тишину: не шлём пустое на сервер, а честно говорим человеку
                if (peakOf(pcm, off) < 40) {
                    silentChunks++
                    if (silentChunks >= 2) MonitorBus.post(org.json.JSONObject().put("level", "mic").put("error", S.t("mic_silent")))
                    continue
                }
                silentChunks = 0
                val wav = Wav.wrap(pcm.copyOf(off), SR)
                try {
                    uploader.execute { upload(wav, session, number) }  // запись продолжается, пока идёт анализ
                } catch (_: java.util.concurrent.RejectedExecutionException) { break }
            }
        } finally {
            runCatching { rec.stop() }; rec.release()
        }
        if (active) stopAll()
    }

    private fun peakOf(b: ByteArray, len: Int): Int {
        var peak = 0
        var i = 0
        while (i + 1 < len) {
            val v = ((b[i + 1].toInt() shl 8) or (b[i].toInt() and 0xFF)).toShort().toInt()
            val a = if (v < 0) -v else v
            if (a > peak) peak = a
            i += 2
        }
        return peak
    }

    private fun upload(wav: ByteArray, session: String, number: String) {
        try {
            val j = Api.analyzeAudio(this, wav, session, number)
            MonitorBus.post(j)
            val level = j.optString("level", "green")
            Prefs.saveLastCall(this, number, level)
            CallHistory.upsertSession(this, session, number, level, "ok")
            if (rank(level) > rank(maxLevel)) {
                maxLevel = level
                Notifier.vibrate(this, level == "red")
                val reasons = ArrayList<String>()
                j.optJSONArray("reasons")?.let { for (i in 0 until it.length()) reasons += it.optString(i) }
                Notifier.callAlert(this, number, level, reasons)
            }
            Notifier.notify(this, Notifier.ID_MONITOR, NotificationCompat.Builder(this, Notifier.CH_MONITOR)
                .setSmallIcon(R.drawable.ic_stat_shield).setContentTitle(S.t("lvl_$level"))
                .setContentText(S.f("risk", j.optInt("risk"))).setOngoing(true).setSilent(true))
        } catch (e: Throwable) {
            try { CallHistory.upsertSession(this, session, number, "unknown", Api.statusCode(e)) } catch (_: Throwable) { }
            MonitorBus.post(org.json.JSONObject().put("level", "unknown").put("error", S.f("net_error", e.javaClass.simpleName)))
        }
    }

    private fun rank(l: String) = when (l) { "red" -> 2; "yellow" -> 1; else -> 0 }

    private fun stopAll() {
        active = false
        MonitorBus.setRunning(false)
        try { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) } catch (_: Throwable) { }
        stopSelf()
    }

    override fun onDestroy() { active = false; try { uploader.shutdownNow() } catch (_: Throwable) { }; super.onDestroy() }
}
