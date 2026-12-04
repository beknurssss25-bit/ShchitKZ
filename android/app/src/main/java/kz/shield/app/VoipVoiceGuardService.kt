package kz.shield.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 2.5.0 «Голос во время звонка». Foreground-сервис (тип microphone, видимое уведомление).
 * Запускается ТОЛЬКО пользователем с экрана (Android 14+ не даёт запускать микрофонный сервис из фона) и только
 * при включённом согласии (Prefs.voiceGuard). Ждёт звонок WhatsApp/Telegram/Zoom (AudioManager.MODE_IN_COMMUNICATION),
 * тогда снимает микрофон кусками по 4 с, оценивает на сервере и показывает метку.
 *
 * ЧЕСТНО: Android 10+ отдаёт обычному приложению ТИШИНУ, пока звонок держит микрофон. Три куска тишины подряд —
 * молча освобождаем микрофон и тихо пробуем снова (на экране и в уведомлении ничего не меняется: «Защита звонка активна»).
 * Звук звонка не трогаем: источник VOICE_RECOGNITION не «приватный», звонок всегда в приоритете у системы.
 * Рядом с CallMonitorService (обычные звонки) не работаем: при MODE_IN_CALL или его работе ждём.
 * НИКАКОЙ вибрации и звука. Куски нигде не сохраняются.
 */
class VoipVoiceGuardService : Service() {
    companion object {
        const val ACTION_STOP = "kz.shield.app.VOICE_GUARD_STOP"
        const val ID_LIVE = 1010
        const val ID_WARN = 1011
        const val CH_LIVE = "voice_live"
        const val CH_WARN = "voice_live_warn"
        private const val IDLE_LIMIT_MS = 45 * 60_000L     // нет звонков 45 минут — выключаемся сами
        private const val TOTAL_LIMIT_MS = 3 * 60 * 60_000L
        private const val RETRY_MS = 16_000L                // тихая повторная попытка после тишины
        private const val CALL_GONE_MS = 8_000L

        val running = AtomicBoolean(false)

        /** Номер собеседника, если он известен (для VoIP обычно null). Если это сохранённый контакт — предупреждение не показываем. */
        @Volatile var callerNumber: String? = null

        fun start(c: Context): Boolean = try {
            if (!Prefs.voiceGuard(c)) false
            else if (ContextCompat.checkSelfPermission(c, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) false
            else { ContextCompat.startForegroundService(c, Intent(c, VoipVoiceGuardService::class.java)); true }
        } catch (t: Throwable) {
            try { CallHistory.handled(c, "voiceguard.start", t) } catch (_: Throwable) { }
            false
        }

        fun stop(c: Context) {
            try { c.startService(Intent(c, VoipVoiceGuardService::class.java).setAction(ACTION_STOP)) }
            catch (_: Throwable) { try { c.stopService(Intent(c, VoipVoiceGuardService::class.java)) } catch (_: Throwable) { } }
        }

        fun ensureChannels(c: Context) {
            val nm = c.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(NotificationChannel(CH_LIVE, "Голос во время звонка", NotificationManager.IMPORTANCE_LOW).apply {
                enableVibration(false); setSound(null, null)
            })
            // предупреждение «возможно ИИ-голос»: всплывает, но БЕЗ вибрации и звука
            nm.createNotificationChannel(NotificationChannel(CH_WARN, "Предупреждение: возможно ИИ-голос", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(false); setSound(null, null)
            })
        }

        /** Открывает микрофон: VOICE_RECOGNITION (не «приватный» — не мешает звонку), иначе MIC. */
        @SuppressLint("MissingPermission")
        fun openRecord(): AudioRecord? {
            val sr = VoiceGuardLogic.SR
            val min = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) return null
            for (src in intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)) {
                try {
                    val r = AudioRecord(src, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, sr / 2) * 2)
                    if (r.state == AudioRecord.STATE_INITIALIZED) return r
                    r.release()
                } catch (_: Throwable) { }
            }
            return null
        }
    }

    @Volatile private var armed = false
    private var worker: Thread? = null
    private val scorerPool = Executors.newSingleThreadExecutor()
    private val inFlight = AtomicBoolean(false)
    private lateinit var engine: VoiceGuardEngine
    private var lastText = ""
    private val gate = VoiceGuardLogic.WarnGate()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopAll(); return START_NOT_STICKY }
        if (armed) return START_NOT_STICKY
        val type = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        try {
            if (!Prefs.voiceGuard(this)) throw SecurityException("voice guard not enabled")
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                throw SecurityException("RECORD_AUDIO not granted")
            ensureChannels(this)
            ServiceCompat.startForeground(this, ID_LIVE, buildNotif(S.t("vg_n_active")).build(), type)
        } catch (t: Throwable) {
            try { CallHistory.handled(this, "voiceguard.startForeground", t) } catch (_: Throwable) { }
            stopAll(); return START_NOT_STICKY
        }
        armed = true; running.set(true)
        engine = VoiceGuardEngine({ pcm -> score(pcm) })
        VoiceGuardBus.post(VoiceGuardBus.State(VoiceGuardBus.Phase.WAITING))
        worker = Thread {
            try { loop() } catch (t: Throwable) {
                try { CallHistory.handled(this, "voiceguard.loop", t) } catch (_: Throwable) { }
            } finally { stopAll() }
        }.also { it.isDaemon = true; it.start() }
        return START_NOT_STICKY
    }

    private fun score(pcm: ByteArray): VoiceGuardEngine.Score = try {
        VoiceGuardEngine.parse(Api.scoreVoiceChunk(this, Wav.wrap(pcm)))
    } catch (_: Throwable) { VoiceGuardEngine.Score.Failed }

    private fun sleepWhileArmed(ms: Long) {
        var left = ms
        while (armed && left > 0) { Thread.sleep(minOf(300, left)); left -= 300 }
    }

    private fun loop() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val started = System.currentTimeMillis()
        var lastVoip = started
        var rec: AudioRecord? = null
        var shownWaiting = true
        val chunkBytes = VoiceGuardLogic.SR * 2 * VoiceGuardLogic.CHUNK_SEC
        val buf = ByteArray(chunkBytes)
        try {
            while (armed) {
                val now = System.currentTimeMillis()
                if (now - started > TOTAL_LIMIT_MS || now - lastVoip > IDLE_LIMIT_MS) break
                // звонок WhatsApp и т.п.; обычный звонок (MODE_IN_CALL) и работу CallMonitorService не трогаем
                val voip = VoiceGuardLogic.isVoipMode(am.mode) && !MonitorBus.running
                if (!voip) {
                    if (rec != null && now - lastVoip > CALL_GONE_MS) {
                        try { rec.stop() } catch (_: Throwable) { }; rec.release(); rec = null
                    }
                    if (rec == null && !shownWaiting) {
                        shownWaiting = true; engine.reset(); endCall()
                        publish(VoiceGuardBus.State(VoiceGuardBus.Phase.WAITING))
                    }
                    sleepWhileArmed(1500); continue
                }
                lastVoip = now; shownWaiting = false
                if (rec == null) {
                    rec = openRecord()
                    if (rec == null) { publish(VoiceGuardBus.State(VoiceGuardBus.Phase.UNAVAILABLE)); sleepWhileArmed(RETRY_MS); continue }
                    try { rec.startRecording() } catch (_: Throwable) { rec.release(); rec = null; sleepWhileArmed(RETRY_MS); continue }
                }
                var off = 0
                while (armed && off < chunkBytes) {
                    val n = rec.read(buf, off, minOf(3200, chunkBytes - off))
                    if (n <= 0) break
                    off += n
                }
                if (off < chunkBytes) { try { rec.stop() } catch (_: Throwable) { }; rec.release(); rec = null; sleepWhileArmed(1000); continue }
                // не копим очередь: пока предыдущий кусок оценивается, новый пропускаем (лимит ~15 запросов/мин)
                if (inFlight.compareAndSet(false, true)) {
                    val pcm = buf.copyOf()
                    scorerPool.execute {
                        try { publish(engine.onChunk(pcm)) } catch (_: Throwable) { } finally { inFlight.set(false) }
                    }
                }
                if (engine.silenced) {
                    // система отдаёт тишину: освобождаем микрофон и молча пробуем снова позже
                    try { rec.stop() } catch (_: Throwable) { }; rec.release(); rec = null
                    sleepWhileArmed(RETRY_MS)
                }
            }
        } finally {
            try { rec?.stop() } catch (_: Throwable) { }
            try { rec?.release() } catch (_: Throwable) { }
        }
    }

    private fun publish(s: VoiceGuardBus.State) {
        VoiceGuardBus.post(s)
        val text = VoiceGuardUi.statusText(s)   // без настоящей оценки — только «Защита звонка активна»
        if (text != lastText) {
            lastText = text
            Notifier.notify(this, ID_LIVE, buildNotif(text))
        }
        if (s.phase == VoiceGuardBus.Phase.LISTENING && gate.shouldWarn(s.level, knownSavedContact())) warn()
    }

    /** Номер собеседника в звонке WhatsApp/Telegram приложению недоступен; если он известен (callerNumber) и это контакт — не предупреждаем. */
    private fun knownSavedContact(): Boolean {
        val n = callerNumber?.takeIf { it.isNotBlank() } ?: return false
        return try { IncomingCallGuard.isSavedContact(this, n) } catch (_: Throwable) { false }
    }

    private fun pi(): PendingIntent = PendingIntent.getActivity(this, 10, Intent(this, VoiceGuardActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun buildNotif(text: String): androidx.core.app.NotificationCompat.Builder {
        val stop = PendingIntent.getService(this, 11, Intent(this, VoipVoiceGuardService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CH_LIVE)
            .setSmallIcon(R.drawable.ic_stat_shield).setContentTitle(S.t("vg_n_title")).setContentText(text)
            .apply { if (text != S.t("vg_n_active")) setStyle(NotificationCompat.BigTextStyle().bigText(text + "\n" + S.t("vg_disclaimer_short"))) }
            .setOngoing(true).setSilent(true).setOnlyAlertOnce(true).setContentIntent(pi())
            .addAction(0, S.t("vg_stop"), stop)
    }

    /** Один раз за звонок: полноэкранное красное окно через уведомление (full-screen intent; без права — heads-up). Без вибрации и звука. */
    private fun warn() {
        try { ensureChannels(this); Notifier.notify(this, ID_WARN, VoiceWarnActivity.buildNotification(this)) } catch (_: Throwable) { }
    }

    /** Звонок закончился: убираем предупреждение и разрешаем новое в следующем звонке. */
    private fun endCall() {
        gate.reset()
        try { getSystemService(NotificationManager::class.java)?.cancel(ID_WARN) } catch (_: Throwable) { }
    }

    private fun stopAll() {
        armed = false; running.set(false)
        VoiceGuardBus.post(VoiceGuardBus.State(VoiceGuardBus.Phase.OFF))
        try { endCall() } catch (_: Throwable) { }
        try { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) } catch (_: Throwable) { }
        stopSelf()
    }

    override fun onDestroy() {
        armed = false; running.set(false)
        try { scorerPool.shutdownNow() } catch (_: Throwable) { }
        super.onDestroy()
    }
}

/** Текст метки по уровню. */
fun levelText(l: VoiceGuardLogic.Level): String = when (l) {
    VoiceGuardLogic.Level.REAL -> S.t("vg_real")
    VoiceGuardLogic.Level.UNSURE -> S.t("vg_unsure")
    VoiceGuardLogic.Level.AI -> S.t("vg_ai")
    VoiceGuardLogic.Level.COLLECTING -> S.t("vg_collecting")
}
