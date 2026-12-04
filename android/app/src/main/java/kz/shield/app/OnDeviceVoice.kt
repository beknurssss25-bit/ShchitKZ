package kz.shield.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * 2.5.7: «настоящий или ИИ-голос» прямо на телефоне. Повторяет серверный voice_auth.py:
 * 16 кГц моно, окна по 4 с (тихие пропускаем, хвост ≥1 с дополняем повтором, не более 6 окон),
 * layer_norm окна — внутри ONNX-графа, по окнам — медиана, пороги lo/hi.
 * Без расшифровки речи язык неизвестен, поэтому берём единые пороги «по умолчанию» (lo 0.01 / hi 0.50) — это
 * строже порога для казахского (0.02), т.е. «настоящий» ставится реже, «не уверено» — чаще.
 */
object OnDeviceVoice {
    const val SR = 16000
    const val WIN = 4 * SR
    const val MAX_WINDOWS = 6
    const val LO = 0.01
    const val HI = 0.50
    const val MAX_SECONDS = 180

    private val TEXT = mapOf(
        "real" to ("Голос: похож на настоящий" to "Дауыс: нағыз дауысқа ұқсайды"),
        "ai" to ("Возможно ИИ-голос" to "ЖИ дауысы болуы мүмкін"),
        "unsure" to ("Не уверено" to "Сенімді емес"),
        "na" to ("Голос не удалось оценить (слишком коротко или нет речи)" to "Дауысты бағалау мүмкін болмады (тым қысқа немесе сөз жоқ)"),
    )
    private const val DISC_RU = "Это оценка нейросети, а не доказательство: новые ИИ-голоса бывают неотличимы, а плохая связь иногда похожа на ИИ. " +
        "Если просят деньги или код — перезвоните человеку на его обычный номер."
    private const val DISC_KK = "Бұл нейрожелінің бағасы, дәлел емес: жаңа ЖИ дауыстарын ажырату қиын, ал нашар байланыс кейде ЖИ-ге ұқсайды. " +
        "Ақша не код сұраса — адамға оның әдеттегі нөміріне өзіңіз қоңырау шалыңыз."

    /** voice_auth.windows(): окна по 4 с без тишины. */
    fun windows(a: FloatArray): List<FloatArray> {
        if (a.size < SR) return emptyList()
        var peak = 0.0
        for (x in a) { val v = Math.abs(x.toDouble()); if (v > peak) peak = v }
        if (peak == 0.0) peak = 1.0
        val minRms = maxOf(0.004, 0.02 * peak)
        val out = ArrayList<FloatArray>()
        var s = 0
        while (s < a.size) {
            val end = minOf(s + WIN, a.size)
            val n = end - s
            if (n < SR) break
            var sum = 0.0
            for (i in s until end) { val v = a[i].toDouble(); sum += v * v }
            val rms = Math.sqrt(sum / n)
            if (rms >= minRms) {
                val c = FloatArray(WIN)
                for (i in 0 until WIN) c[i] = a[s + (i % n)]   // np.tile(...)[:WIN]
                out.add(c)
                if (out.size >= MAX_WINDOWS) break
            }
            s += WIN
        }
        return out
    }

    fun median(v: DoubleArray): Double {
        val s = v.sortedArray()
        val n = s.size
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2.0
    }

    fun label(p: Double?): String = when {
        p == null -> "na"
        p >= HI -> "ai"
        p <= LO -> "real"
        else -> "unsure"
    }

    /** Вероятность «ИИ» для каждого окна. */
    fun windowProbs(session: OrtSession, ws: List<FloatArray>): DoubleArray {
        val env = OrtEnvironment.getEnvironment()
        val name = session.inputNames.first()
        return DoubleArray(ws.size) { i ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(ws[i]), longArrayOf(1, ws[i].size.toLong())).use { t ->
                session.run(mapOf(name to t)).use { r ->
                    when (val v = r[0].value) {
                        is FloatArray -> v[0].toDouble()
                        is Array<*> -> (v[0] as FloatArray)[0].toDouble()
                        else -> throw IllegalStateException("bad model output")
                    }
                }
            }
        }
    }

    class Scored(val label: String, val percent: Int?, val windows: Int, val probs: DoubleArray, val median: Double?)

    fun score(session: OrtSession, audio: FloatArray): Scored {
        val ws = windows(audio)
        if (ws.isEmpty()) return Scored("na", null, 0, DoubleArray(0), null)
        val probs = windowProbs(session, ws)
        val p = median(probs)
        var lbl = label(p)
        if (ws.size == 1 && lbl == "real" && p > LO / 2) lbl = "unsure"   // одно окно — без уверенного «настоящий»
        return Scored(lbl, Math.rint(p * 100).toInt(), ws.size, probs, p)
    }

    /** Ответ в форме серверного /check-voice-note (voice_auth + карточка) с пометкой offline_local. */
    fun toJson(s: Scored, durationSec: Double): JSONObject {
        val (ru, kk) = TEXT.getValue(s.label)
        val va = JSONObject().put("label", s.label).put("label_ru", ru).put("label_kk", kk)
            .put("ai_percent", s.percent ?: JSONObject.NULL).put("language", "default").put("windows", s.windows)
            .put("models", JSONArray().put("Wav2Vec2-Large-AntiDeepfake (int8, на телефоне)"))
            .put("window_scores", JSONArray(s.probs.map { Math.round(it * 1000) / 1000.0 }))
            .put("disclaimer_ru", DISC_RU).put("disclaimer_kk", DISC_KK)
        val level = VoiceAuthUi.levelFor(s.label)
        val (rr, rk) = when (s.label) {
            "ai" -> "Голос похож на синтезированный нейросетью (оценка ${s.percent}%)" to "Дауыс нейрожелі жасаған дауысқа ұқсайды (баға ${s.percent}%)"
            "real" -> "Признаков ИИ-голоса не найдено (оценка ${s.percent}%) — это не гарантия" to "ЖИ дауысының белгісі табылмады (баға ${s.percent}%) — бұл кепілдік емес"
            "unsure" -> "Нейросеть не уверена (оценка ${s.percent}%): перепроверьте, позвонив человеку сами" to "Нейрожелі сенімді емес (баға ${s.percent}%): адамға өзіңіз қоңырау шалып тексеріңіз"
            else -> "Голос не удалось оценить: слишком коротко или нет речи" to "Дауысты бағалау мүмкін болмады: тым қысқа немесе сөз жоқ"
        }
        val j = JSONObject().put("available", true).put("offline_local", true).put("kind", "voice")
            .put("level", level).put("voice_auth", va).put("duration_sec", durationSec)
            .put("reasons_ru", JSONArray().put(rr)).put("reasons_kk", JSONArray().put(rk))
            .put("matched_phrases", JSONArray()).put("transcript", JSONObject.NULL)
            .put("disclaimer_ru", DISC_RU).put("disclaimer_kk", DISC_KK)
        if (s.percent != null) j.put("risk", s.percent)
        return j
    }

    // ---------- декодирование звука (Android) ----------

    /** Любое голосовое (ogg/opus, m4a, mp3, wav…) -> float32 моно 16 кГц, не длиннее [MAX_SECONDS]. */
    fun decode(c: Context, data: ByteArray): FloatArray {
        parseWav(data)?.let { return it }
        val f = File.createTempFile("vn", ".bin", c.cacheDir)
        try {
            f.writeBytes(data)
            return decodeFile(f.absolutePath)
        } finally { f.delete() }
    }

    private fun decodeFile(path: String): FloatArray {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(path)
            var track = -1; var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) { track = i; fmt = f; break }
            }
            if (track < 0 || fmt == null) throw OnDeviceAi.Unavailable("bad_audio")
            ex.selectTrack(track)
            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(fmt, null, null, 0)
            codec.start()
            var sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48000
            var ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1
            var float = false
            var pcm = FloatArray(sr * 20)
            var n = 0
            val info = MediaCodec.BufferInfo()
            var inDone = false; var outDone = false
            val t0 = System.currentTimeMillis()
            while (!outDone) {
                if (System.currentTimeMillis() - t0 > 120_000) break
                if (!inDone) {
                    val ib = codec.dequeueInputBuffer(10_000)
                    if (ib >= 0) {
                        val buf = codec.getInputBuffer(ib)!!
                        val sz = ex.readSampleData(buf, 0)
                        if (sz < 0) { codec.queueInputBuffer(ib, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { codec.queueInputBuffer(ib, 0, sz, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val ob = codec.dequeueOutputBuffer(info, 10_000)
                if (ob >= 0) {
                    val out = codec.getOutputBuffer(ob)!!
                    out.position(info.offset); out.limit(info.offset + info.size)
                    out.order(ByteOrder.LITTLE_ENDIAN)
                    val frames = if (float) info.size / 4 / ch else info.size / 2 / ch
                    if (n + frames > pcm.size) pcm = pcm.copyOf(maxOf(pcm.size * 2, n + frames))
                    for (k in 0 until frames) {
                        var s = 0f
                        for (cc in 0 until ch) s += if (float) out.getFloat() else out.getShort() / 32768f
                        pcm[n++] = s / ch
                    }
                    codec.releaseOutputBuffer(ob, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                    if (n >= sr.toLong() * MAX_SECONDS) outDone = true
                } else if (ob == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = codec.outputFormat
                    if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    float = of.containsKey("pcm-encoding") && of.getInteger("pcm-encoding") == 4
                }
            }
            if (n == 0) throw OnDeviceAi.Unavailable("bad_audio")
            return resample(pcm.copyOf(n), sr)
        } catch (e: OnDeviceAi.Unavailable) {
            throw e
        } catch (e: OutOfMemoryError) {
            throw e
        } catch (e: Throwable) {
            throw OnDeviceAi.Unavailable("bad_audio", cause = e)
        } finally {
            try { codec?.stop() } catch (_: Throwable) { }
            try { codec?.release() } catch (_: Throwable) { }
            try { ex.release() } catch (_: Throwable) { }
        }
    }

    /** WAV PCM16 (как есть, без MediaCodec) -> 16 кГц моно; иначе null. */
    fun parseWav(d: ByteArray): FloatArray? {
        if (d.size < 44 || String(d, 0, 4, Charsets.ISO_8859_1) != "RIFF" || String(d, 8, 4, Charsets.ISO_8859_1) != "WAVE") return null
        val bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12; var ch = 1; var sr = SR; var bits = 16; var fmtTag = 1
        while (pos + 8 <= d.size) {
            val id = String(d, pos, 4, Charsets.ISO_8859_1); val sz = bb.getInt(pos + 4)
            if (id == "fmt ") { fmtTag = bb.getShort(pos + 8).toInt(); ch = bb.getShort(pos + 10).toInt(); sr = bb.getInt(pos + 12); bits = bb.getShort(pos + 22).toInt() }
            if (id == "data") {
                if (bits != 16 || fmtTag != 1 || ch < 1) return null
                val len = if (sz < 0 || pos + 8 + sz > d.size) d.size - pos - 8 else sz
                val frames = len / 2 / ch
                val out = FloatArray(frames)
                var p = pos + 8
                for (i in 0 until frames) { var s = 0f; for (cc in 0 until ch) { s += bb.getShort(p) / 32768f; p += 2 }; out[i] = s / ch }
                return resample(if (frames > sr.toLong() * MAX_SECONDS) out.copyOf(sr * MAX_SECONDS) else out, sr)
            }
            pos += 8 + sz + (sz and 1)
            if (sz < 0) break
        }
        return null
    }

    /** Простая передискретизация к 16 кГц: скользящее среднее (анти-алиасинг) + линейная интерполяция. */
    fun resample(x: FloatArray, sr: Int): FloatArray {
        if (sr == SR || x.isEmpty()) return x
        val ratio = sr.toDouble() / SR
        val w = maxOf(1, Math.round(ratio).toInt())
        var src = x
        if (w > 1) {
            val pre = DoubleArray(x.size + 1)
            for (i in x.indices) pre[i + 1] = pre[i] + x[i]
            val half = w / 2
            src = FloatArray(x.size) { i ->
                val a = maxOf(0, i - half); val b = minOf(x.size, a + w)
                ((pre[b] - pre[a]) / (b - a)).toFloat()
            }
        }
        val n = Math.floor(src.size / ratio).toInt()
        return FloatArray(n) { i ->
            val pos = i * ratio; val i0 = pos.toInt(); val fr = (pos - i0).toFloat()
            val a = src[minOf(i0, src.size - 1)]; val b = src[minOf(i0 + 1, src.size - 1)]
            a + (b - a) * fr
        }
    }

    /** Всё вместе: файл голосового -> готовый ответ. Вызывать только в фоне. */
    fun analyze(c: Context, data: ByteArray, stage: (String) -> Unit = {}): JSONObject {
        val audio = decode(c, data)
        val dur = audio.size / SR.toDouble()
        val ws = windows(audio)
        if (ws.isEmpty()) return toJson(Scored("na", null, 0, DoubleArray(0), null), dur)
        val session = OnDeviceAi.open(c, OnDeviceAi.VOICE_ASSET, OnDeviceAi.VOICE_NEED_MB, stage)
        try {
            stage("st_local_voice")
            return toJson(score(session, audio), dur)
        } catch (e: OutOfMemoryError) {
            throw OnDeviceAi.Unavailable("oom", cause = e)
        } finally { try { session.close() } catch (_: Throwable) { } }
    }
}
