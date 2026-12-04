package kz.shield.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.ExifInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.FloatBuffer

/**
 * 2.5.7: «фото/видео сделано ИИ?» прямо на телефоне. Модель — Ateeqq/ai-vs-human-image-detector (SigLIP, 224×224),
 * как на сервере: resize 224×224 билинейно (алгоритм Pillow), /255, mean=std=0.5; на выходе вероятность «ИИ».
 * На сервере усредняются две модели; на телефоне — одна (самая компактная), поэтому оценка может отличаться.
 * Метки ИИ в метаданных (C2PA, XMP, генераторы) ищем так же, как сервер; данные камеры — из EXIF.
 */
object OnDeviceImage {
    const val SIZE = 224
    const val GREEN_MAX = 35
    const val RED_MIN = 65
    const val VIDEO_FRAMES = 8

    private val AI_TOOLS = listOf(
        "midjourney", "dall-e", "dall·e", "dalle", "stable diffusion", "stablediffusion", "sdxl", "comfyui",
        "automatic1111", "novelai", "invokeai", "fooocus", "leonardo.ai", "firefly", "adobe firefly", "imagen",
        "gemini", "openai", "chatgpt", "gpt-4o", "sora", "flux", "black forest labs", "ideogram", "playground ai",
        "grok imagine", "aurora", "runway", "kling", "pika", "hailuo", "deepfacelab", "faceswap", "facefusion",
        "reface", "dreamstudio", "nightcafe", "craiyon", "bing image creator", "designer", "meta ai", "qwen-image",
        "kandinsky", "shedevrum", "шедеврум",
    )
    private val GENERIC = setOf("designer", "gemini", "openai", "aurora", "imagen", "flux", "sora")
    private val AI_SOURCE = listOf("trainedalgorithmicmedia", "compositewithtrainedalgorithmicmedia", "algorithmicmedia")

    // ---------- предобработка: Pillow Image.resize(BILINEAR) ----------

    private class Coeffs(val xmin: IntArray, val size: IntArray, val k: Array<IntArray>)

    /** Pillow precompute_coeffs + нормализация в фиксированную точку (22 бита), фильтр BILINEAR. */
    private fun coeffs(inSize: Int, outSize: Int): Coeffs {
        val scale = inSize.toDouble() / outSize
        val filterScale = maxOf(scale, 1.0)
        val support = 1.0 * filterScale
        val xmins = IntArray(outSize); val sizes = IntArray(outSize)
        val ks = Array(outSize) { IntArray(0) }
        for (xx in 0 until outSize) {
            val center = (xx + 0.5) * scale
            val ss = 1.0 / filterScale
            var xmin = (center - support + 0.5).toInt(); if (xmin < 0) xmin = 0
            var xmax = (center + support + 0.5).toInt(); if (xmax > inSize) xmax = inSize
            xmax -= xmin
            val w = DoubleArray(xmax)
            var ww = 0.0
            for (x in 0 until xmax) {
                val v = Math.abs((x + xmin - center + 0.5) * ss)
                w[x] = if (v < 1.0) 1.0 - v else 0.0
                ww += w[x]
            }
            val fixed = IntArray(xmax)
            for (x in 0 until xmax) {
                val n = if (ww != 0.0) w[x] / ww else w[x]
                fixed[x] = (if (n < 0) -0.5 + n * (1 shl 22) else 0.5 + n * (1 shl 22)).toInt()
            }
            xmins[xx] = xmin; sizes[xx] = xmax; ks[xx] = fixed
        }
        return Coeffs(xmins, sizes, ks)
    }

    private fun clip8(v: Long): Int { val r = (v shr 22).toInt(); return if (r < 0) 0 else if (r > 255) 255 else r }

    /** rgb: ARGB-пиксели w×h -> три канала uint8 [3][outH*outW]. Горизонталь, затем вертикаль — как Pillow. */
    fun resizePil(argb: IntArray, w: Int, h: Int, outW: Int = SIZE, outH: Int = SIZE): Array<IntArray> {
        val cx = coeffs(w, outW); val cy = coeffs(h, outH)
        return Array(3) { ch ->
            val shift = 16 - 8 * ch   // R=16, G=8, B=0
            val tmp = IntArray(h * outW)
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until outW) {
                    var acc = 1L shl 21
                    val k = cx.k[x]; val x0 = cx.xmin[x]
                    for (i in 0 until cx.size[x]) acc += ((argb[row + x0 + i] shr shift) and 255).toLong() * k[i]
                    tmp[y * outW + x] = clip8(acc)
                }
            }
            val out = IntArray(outH * outW)
            for (y in 0 until outH) {
                val k = cy.k[y]; val y0 = cy.xmin[y]
                for (x in 0 until outW) {
                    var acc = 1L shl 21
                    for (i in 0 until cy.size[y]) acc += tmp[(y0 + i) * outW + x].toLong() * k[i]
                    out[y * outW + x] = clip8(acc)
                }
            }
            out
        }
    }

    /** CHW float32: (v/255 − 0.5)/0.5. */
    fun tensorData(ch: Array<IntArray>): FloatArray {
        val n = SIZE * SIZE
        val out = FloatArray(3 * n)
        val sc = 1f / 255f
        for (c in 0 until 3) for (i in 0 until n) out[c * n + i] = (ch[c][i] * sc - 0.5f) / 0.5f
        return out
    }

    fun preprocess(bmp: Bitmap): FloatArray {
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        return tensorData(resizePil(px, w, h))
    }

    fun probAi(session: OrtSession, data: FloatArray): Double {
        val env = OrtEnvironment.getEnvironment()
        val name = session.inputNames.first()
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(data), longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())).use { t ->
            session.run(mapOf(name to t)).use { r ->
                when (val v = r[0].value) {
                    is FloatArray -> v[0].toDouble()
                    is Array<*> -> (v[0] as FloatArray)[0].toDouble()
                    else -> throw IllegalStateException("bad model output")
                }
            }
        }
    }

    // ---------- метаданные (порт media_checker.metadata_hints) ----------

    class Meta(var c2pa: Boolean = false, var c2paAi: Boolean = false, var aiTool: String? = null,
               var camera: String? = null, var software: String? = null)

    fun metadata(data: ByteArray, camera: String?, software: String?): Meta {
        val m = Meta(camera = camera?.takeIf { it.isNotBlank() }, software = software?.takeIf { it.isNotBlank() })
        val head = data.copyOfRange(0, minOf(data.size, 4 * 1024 * 1024))
        val low = String(head, Charsets.ISO_8859_1).lowercase()
        if (low.contains("c2pa") && (low.contains("jumb") || low.contains("c2pa.claim") || low.contains("c2pa.manifest"))) {
            m.c2pa = true
            if (AI_SOURCE.any { low.contains(it) }) m.c2paAi = true
        } else if (AI_SOURCE.any { low.contains(it) }) m.c2paAi = true
        // PNG-тексты Stable Diffusion / ComfyUI
        if (data.size > 8 && data[0] == 0x89.toByte() && data[1] == 'P'.code.toByte()) {
            if (low.contains("parameters\u0000")) m.aiTool = "Stable Diffusion"
            else if (low.contains("workflow\u0000") || low.contains("prompt\u0000{")) m.aiTool = "ComfyUI"
        }
        var hay = (m.software ?: "").lowercase()
        val fields = hay
        if (m.c2pa || low.contains("xmpmeta")) hay += " " + low.take(600000)
        for (tool in AI_TOOLS) {
            if (tool in GENERIC && !fields.contains(tool) && !m.c2pa) continue
            if (Regex("(?<![a-z])" + Regex.escape(tool) + "(?![a-z])").containsMatchIn(hay)) {
                if (m.aiTool == null) m.aiTool = tool.replaceFirstChar { it.uppercase() }
                break
            }
        }
        return m
    }

    fun exifCameraSoftware(data: ByteArray): Pair<String?, String?> = try {
        val ex = ExifInterface(ByteArrayInputStream(data))
        val cam = listOfNotNull(ex.getAttribute(ExifInterface.TAG_MAKE), ex.getAttribute(ExifInterface.TAG_MODEL))
            .map { it.trim('\u0000', ' ') }.filter { it.isNotEmpty() }.joinToString(" ").take(60).ifEmpty { null }
        cam to ex.getAttribute(ExifInterface.TAG_SOFTWARE)?.trim('\u0000', ' ')?.take(60)
    } catch (_: Throwable) { null to null }

    // ---------- ответ в форме сервера (порт media_checker.build_result) ----------

    private const val DISC_RU = "Это оценка нейросети, а не доказательство. Современные подделки бывают очень качественными, " +
        "а настоящие фото после фильтров иногда похожи на сгенерированные. Не переводите деньги и не " +
        "передавайте данные только из-за фото или видео — перезвоните человеку сами."
    private const val DISC_KK = "Бұл нейрожелінің бағасы ғана, дәлел емес. Қазіргі жалған суреттер өте сапалы болуы мүмкін, ал " +
        "сүзгіден өткен нағыз фото кейде жасанды сияқты көрінеді. Тек фото немесе бейнеге сеніп ақша " +
        "аудармаңыз және деректеріңізді бермеңіз — адамға өзіңіз қайта қоңырау шалыңыз."

    fun level(score: Int) = if (score >= RED_MIN) "red" else if (score >= GREEN_MAX) "yellow" else "green"

    fun buildResult(p: Double, meta: Meta, kind: String, frames: List<Double>? = null): JSONObject {
        val ru = ArrayList<String>(); val kk = ArrayList<String>()
        var score = Math.rint(p * 100).toInt()
        val pct = score
        if (pct >= RED_MIN) { ru += "Нейросеть-детектор считает, что это сгенерировано ИИ (вероятность $pct%)"; kk += "Детектор-нейрожелі мұны ЖИ жасаған деп санайды (ықтималдық $pct%)" }
        else if (pct >= GREEN_MAX) { ru += "Детектор сомневается: вероятность ИИ $pct%"; kk += "Детектор күмәнді: ЖИ ықтималдығы $pct%" }
        else { ru += "Детектор не видит следов генерации (вероятность ИИ $pct%)"; kk += "Детектор генерация іздерін көрмейді (ЖИ ықтималдығы $pct%)" }
        if (frames != null && frames.isNotEmpty()) {
            val hi = frames.count { it >= 0.5 }
            ru += "Проверено кадров видео: ${frames.size}, похожих на ИИ: $hi"; kk += "Тексерілген бейне кадрлары: ${frames.size}, ЖИ-ге ұқсайтыны: $hi"
        }
        if (meta.c2paAi) {
            score = maxOf(score, 95)
            val sw = meta.software?.let { " ($it)" } ?: ""
            ru += "В метаданных (C2PA) прямо записано, что файл создан нейросетью$sw"; kk += "Метадеректерде (C2PA) файлды нейрожелі жасағаны тікелей жазылған$sw"
        } else if (meta.aiTool != null) {
            score = maxOf(score, 90)
            ru += "В метаданных найден генератор ИИ: ${meta.aiTool}"; kk += "Метадеректерде ЖИ генераторы табылды: ${meta.aiTool}"
        } else if (meta.c2pa) {
            ru += "Есть подпись Content Credentials (C2PA) — источник файла записан в метаданных"; kk += "Content Credentials (C2PA) қолтаңбасы бар — файл көзі метадеректерде жазылған"
        }
        if (meta.camera != null) {
            ru += "Есть данные камеры: ${meta.camera} (их можно подделать, это не гарантия)"; kk += "Камера деректері бар: ${meta.camera} (оны жасауға болады, кепілдік емес)"
            if (!(meta.c2paAi || meta.aiTool != null)) score = maxOf(0, score - 5)
        } else if (kind == "image") {
            ru += "Нет данных камеры (EXIF). Так бывает у скриншотов и пересланных фото, но и у сгенерированных картинок"
            kk += "Камера деректері (EXIF) жоқ. Бұл скриншот пен қайта жіберілген фотода да, жасанды суретте де болады"
        }
        if (kind == "video") {
            ru += "На телефоне проверены только кадры видео; звук и метаданные видео без интернета не проверялись"
            kk += "Телефонда тек бейне кадрлары тексерілді; бейне дыбысы мен метадеректері интернетсіз тексерілмеді"
        }
        ru += "Проверка на телефоне работает на одной нейросети (на сервере — на двух), поэтому оценка может отличаться"
        kk += "Телефондағы тексеру бір нейрожелімен жүреді (серверде — екеуімен), сондықтан баға басқаша болуы мүмкін"
        score = score.coerceIn(0, 100)
        val lvl = level(score)
        val what = if (kind == "video") "видео" else "фото"
        val vr: String; val vk: String
        when (lvl) {
            "red" -> { vr = "Похоже, это $what сделано нейросетью или подделано ($score из 100)"; vk = "Бұл ${if (kind == "video") "бейне" else "фото"} нейрожелімен жасалған немесе жалған болуы ықтимал ($score/100)" }
            "yellow" -> { vr = "Есть признаки нейросети — $what стоит перепроверить ($score из 100)"; vk = "Нейрожелі белгілері бар — ${if (kind == "video") "бейнені" else "фотоны"} қайта тексерген жөн ($score/100)" }
            else -> { vr = "Явных признаков нейросети не найдено ($score из 100)"; vk = "Нейрожеліге тән анық белгілер табылмады ($score/100)" }
        }
        val j = JSONObject().put("kind", kind).put("risk", score).put("score", score).put("level", lvl)
            .put("verdict_ru", vr).put("verdict_kk", vk)
            .put("reasons_ru", JSONArray(ru)).put("reasons_kk", JSONArray(kk))
            .put("ai_probability", Math.round(p * 1000) / 1000.0).put("model_available", true)
            .put("models", JSONArray().put("ai-vs-human-image-detector (SigLIP, на телефоне)"))
            .put("only_main_server", false).put("offline_local", true)
            .put("disclaimer_ru", DISC_RU).put("disclaimer_kk", DISC_KK)
        if (frames != null) { j.put("frames_checked", frames.size); j.put("frames", JSONArray(frames.mapIndexed { i, v -> JSONObject().put("i", i).put("p", v) })) }
        return j
    }

    // ---------- Android: декодирование и запуск ----------

    fun decodeBitmap(data: ByteArray): Bitmap {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) throw OnDeviceAi.Unavailable("bad_image")
        var s = 1
        while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= 1600) s *= 2   // сервер уменьшает до 1600 px
        val bmp = BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply {
            inSampleSize = s; inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: throw OnDeviceAi.Unavailable("bad_image")
        return bmp
    }

    fun analyzeImage(c: Context, data: ByteArray, stage: (String) -> Unit = {}): JSONObject {
        val bmp = decodeBitmap(data)
        val tensor = try { preprocess(bmp) } finally { bmp.recycle() }
        val (cam, sw) = exifCameraSoftware(data)
        val meta = metadata(data, cam, sw)
        val session = OnDeviceAi.open(c, OnDeviceAi.IMAGE_ASSET, OnDeviceAi.IMAGE_NEED_MB, stage)
        try {
            stage("st_local_image")
            return buildResult(probAi(session, tensor), meta, "image")
        } catch (e: OutOfMemoryError) {
            throw OnDeviceAi.Unavailable("oom", cause = e)
        } finally { try { session.close() } catch (_: Throwable) { } }
    }

    /** Видео: 8 кадров поровну по длине, оценка как на сервере (среднее + верхняя половина). */
    fun analyzeVideo(c: Context, data: ByteArray, stage: (String) -> Unit = {}): JSONObject {
        val f = File.createTempFile("vid", ".bin", c.cacheDir)
        try {
            f.writeBytes(data)
            val mmr = MediaMetadataRetriever()
            val tensors = ArrayList<FloatArray>()
            try {
                mmr.setDataSource(f.absolutePath)
                val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                for (i in 0 until VIDEO_FRAMES) {
                    val t = if (durMs > 0) ((i + 0.5) / VIDEO_FRAMES * durMs * 1000).toLong() else 0L
                    val bmp = mmr.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: continue
                    try { tensors += preprocess(bmp) } finally { bmp.recycle() }
                }
            } catch (e: OnDeviceAi.Unavailable) { throw e } catch (e: Throwable) {
                throw OnDeviceAi.Unavailable("bad_image", cause = e)
            } finally { try { mmr.release() } catch (_: Throwable) { } }
            if (tensors.isEmpty()) throw OnDeviceAi.Unavailable("bad_image")
            val session = OnDeviceAi.open(c, OnDeviceAi.IMAGE_ASSET, OnDeviceAi.IMAGE_NEED_MB, stage)
            try {
                stage("st_local_image")
                val ps = tensors.map { probAi(session, it) }
                val sorted = ps.sorted()
                val top = sorted.subList(sorted.size / 2, sorted.size)
                val p = 0.5 * (ps.sum() / ps.size) + 0.5 * (top.sum() / top.size)
                return buildResult(p, metadata(data, null, null), "video", ps)
            } catch (e: OutOfMemoryError) {
                throw OnDeviceAi.Unavailable("oom", cause = e)
            } finally { try { session.close() } catch (_: Throwable) { } }
        } finally { f.delete() }
    }
}
