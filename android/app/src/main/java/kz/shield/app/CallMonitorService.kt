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
import android.media.AudioManager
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
        /** 2.5.12: пик (1.0 = 32768) ниже этого значения ~1 с подряд = источник отдаёт тишину -> сразу следующий источник. */
        const val SWITCH_PEAK = 0.004f
        /** Чистый «железный» ноль: только такой звук можно не отправлять (после того как все источники исчерпаны). */
        const val ZERO_PEAK = 0.0005f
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

    /** Кандидаты источника, в порядке перебора. VOICE_COMMUNICATION не используем: AEC вырезает голос из динамика. */
    private fun sourceList(): List<Int> {
        val list = ArrayList<Int>(4)
        list += MediaRecorder.AudioSource.VOICE_RECOGNITION
        list += MediaRecorder.AudioSource.MIC
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        // Документация Android: значение "1"; на всякий случай принимаем и "true".
        val raw = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)
        if (raw == "true" || raw == "1") list += MediaRecorder.AudioSource.UNPROCESSED
        list += MediaRecorder.AudioSource.CAMCORDER
        return list
    }

    @SuppressLint("MissingPermission")
    private fun openRecorder(source: Int, buf: Int): AudioRecord? {
        return try {
            val rec = AudioRecord(source, SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buf)
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                null
            } else rec
        } catch (_: Exception) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun startOrNull(source: Int, buf: Int): AudioRecord? {
        val rec = openRecorder(source, buf) ?: return null
        return try {
            rec.startRecording()
            rec
        } catch (_: Throwable) {
            runCatching { rec.release() }
            null
        }
    }

    /**
     * Пик и RMS, нормализованные так, что 1.0 = 32768 (полная шкала int16).
     * Тишина железа — только когда пик почти ноль (~0.004). Тихую живую речь не отбрасываем.
     */
    private fun peakAndRms(b: ByteArray, from: Int, len: Int): Pair<Float, Float> {
        var peak = 0
        var sumSq = 0.0
        var n = 0
        var i = from
        while (i + 1 < len) {
            val v = ((b[i + 1].toInt() shl 8) or (b[i].toInt() and 0xFF)).toShort().toInt()
            val a = if (v < 0) -v else v
            if (a > peak) peak = a
            sumSq += v.toDouble() * v.toDouble()
            n++
            i += 2
        }
        val scale = 32768f
        val rms = if (n == 0) 0f else kotlin.math.sqrt(sumSq / n).toFloat() / scale
        return (peak / scale) to rms
    }

    /**
     * 2.5.12: читаем по ~1 с. Источник отдал ~ноль (пик < SWITCH_PEAK) 1 с -> сразу следующий (VOICE_RECOGNITION -> MIC ->
     * UNPROCESSED -> CAMCORDER), не ждём два куска по 5 с. Куски не теряем: шлём каждый, у которого есть звук, и неполный остаток
     * при остановке (>= 1 с). Пропускаем только чистый ноль после того, как исчерпаны все источники; тогда — подсказка mic_silent
     * и остановка примерно через 30 с тишины.
     */
    @SuppressLint("MissingPermission")
    private fun recordLoop(number: String, session: String) {
        val minBuf = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val buf = maxOf(minBuf, SR * 2)
        val sources = sourceList()
        var idx = 0
        var first: AudioRecord? = null
        while (idx < sources.size && first == null) {
            first = startOrNull(sources[idx], buf)
            if (first == null) idx++
        }
        var cur: AudioRecord = first ?: run { stopAll(); return }
        val chunkBytes = SR * 2 * CHUNK_SEC
        val subBytes = SR * 2
        val minSend = SR * 2
        val deadline = System.currentTimeMillis() + MAX_MINUTES * 60_000L
        var pcm = ByteArray(chunkBytes)
        var off = 0
        var zeroMs = 0L
        var exhausted = false
        var warned = false
        var silentAfterMs = 0L
        var readErrors = 0

        fun switchSource(): Boolean {
            var next = idx + 1
            var nextRec: AudioRecord? = null
            while (next < sources.size && nextRec == null) {
                nextRec = startOrNull(sources[next], buf)
                if (nextRec == null) next++
            }
            if (nextRec == null) return false
            runCatching { cur.stop() }; cur.release()
            cur = nextRec
            idx = next
            return true
        }

        fun submit(data: ByteArray, len: Int): Boolean {
            val wav = Wav.wrap(data.copyOf(len), SR)
            return try {
                uploader.execute { upload(wav, session, number) }  // запись продолжается, пока идёт анализ
                true
            } catch (_: java.util.concurrent.RejectedExecutionException) { false }
        }

        try {
            while (active && System.currentTimeMillis() < deadline) {
                val start = off
                val n = cur.read(pcm, off, minOf(subBytes, chunkBytes - off))
                if (n < 0) {
                    readErrors++
                    if (readErrors >= 3) {
                        if (!switchSource()) break
                        readErrors = 0
                    } else Thread.sleep(50)
                    continue
                }
                if (n == 0) { Thread.sleep(20); continue }
                readErrors = 0
                off += n
                val (peak, _) = peakAndRms(pcm, start, off)
                if (peak < SWITCH_PEAK) {
                    zeroMs += n / 2 * 1000L / SR
                    if (!exhausted && zeroMs >= 900L) {
                        if (switchSource()) { off = start; zeroMs = 0; continue }
                        exhausted = true
                    }
                    if (peak < ZERO_PEAK) {
                        off = start  // чистый ноль серверу ни к чему
                        if (exhausted) {
                            if (!warned) {
                                warned = true
                                MonitorBus.post(org.json.JSONObject().put("level", "mic").put("error", S.t("mic_silent")))
                            }
                            silentAfterMs += n / 2 * 1000L / SR
                            if (silentAfterMs >= 30_000L) break
                        }
                        continue
                    }
                } else {
                    zeroMs = 0; silentAfterMs = 0; warned = false
                }
                if (off >= chunkBytes) {
                    if (!submit(pcm, off)) break
                    pcm = ByteArray(chunkBytes); off = 0
                }
            }
            // остановка/конец звонка: неполный кусок со звуком (>= 1 с) тоже уходит на анализ
            if (off >= minSend && peakAndRms(pcm, 0, off).first >= ZERO_PEAK) submit(pcm, off)
        } finally {
            runCatching { cur.stop() }; cur.release()
            uploader.shutdown()  // уже поставленные куски (в т.ч. последний) дойдут до сервера
        }
        if (active) stopAll()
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
            // после остановки (последний кусок ещё в пути) постоянное уведомление не обновляем: его уже убрали
            if (active) Notifier.notify(this, Notifier.ID_MONITOR, NotificationCompat.Builder(this, Notifier.CH_MONITOR)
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

    // 2.5.12: запись сама закрывает uploader (shutdown) после отправки последнего куска; без записи — сразу
    override fun onDestroy() { active = false; if (worker == null) { try { uploader.shutdownNow() } catch (_: Throwable) { } }; super.onDestroy() }
}
