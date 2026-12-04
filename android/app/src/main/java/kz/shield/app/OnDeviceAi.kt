package kz.shield.app

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.app.ActivityManager
import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.channels.FileChannel

/**
 * 2.5.7: ИИ-модели внутри APK (onnxruntime). Голос: Wav2Vec2-Large-AntiDeepfake (int8, CC BY-NC-SA 4.0);
 * фото/видео: Ateeqq/ai-vs-human-image-detector (SigLIP, веса fp16, Apache-2.0). Работают без интернета.
 *
 * Модель читается прямо из APK (файл не сжат, mmap) — копия во внутреннюю память не нужна; если mmap не вышел,
 * копируем в filesDir. Загрузка — только в фоне (вызывающий код), с подписью этапа; перед загрузкой проверяем
 * свободную память: нативную нехватку памяти (убийство процесса) поймать нельзя, поэтому честно отказываемся заранее.
 */
object OnDeviceAi {
    const val VOICE_ASSET = "models/voice_antideepfake_int8.onnx"
    const val IMAGE_ASSET = "models/image_ai_detector.onnx"
    const val VOICE_NEED_MB = 700
    const val IMAGE_NEED_MB = 450

    /** kind: no_model | low_ram | oom | load_failed | bad_audio | bad_image */
    class Unavailable(val kind: String, val freeMb: Int = 0, val needMb: Int = 0, cause: Throwable? = null) : Exception(kind, cause)

    /** Для тестов: сколько свободно памяти. */
    @Volatile var memoryProbe: (Context) -> Int = { c -> freeMb(c) }

    fun freeMb(c: Context): Int = try {
        val mi = ActivityManager.MemoryInfo()
        (c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
        (mi.availMem shr 20).toInt().let { if (it <= 0) Int.MAX_VALUE else it }   // 0 = система не сообщила
    } catch (_: Throwable) { Int.MAX_VALUE }

    fun hasAsset(c: Context, asset: String): Boolean = try { c.assets.openFd(asset).close(); true } catch (_: Throwable) { false }

    fun available(c: Context): Boolean = hasAsset(c, VOICE_ASSET) || hasAsset(c, IMAGE_ASSET)

    /** Понятное сообщение об ошибке запуска модели (рус/қаз). */
    fun message(e: Throwable): String {
        val u = e as? Unavailable
        return when (u?.kind) {
            "low_ram" -> S.f("local_low_ram", u.freeMb, u.needMb)
            "oom" -> S.t("local_oom")
            "no_model" -> S.t("local_no_model")
            "bad_audio" -> S.t("local_bad_audio")
            "bad_image" -> S.t("local_bad_image")
            else -> S.f("local_err", (e.cause ?: e).javaClass.simpleName)
        }
    }

    fun options(): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        val cores = Runtime.getRuntime().availableProcessors()
        setIntraOpNumThreads(cores.coerceIn(2, 4))
        setInterOpNumThreads(1)
        setMemoryPatternOptimization(false)
    }

    /** Открыть сессию модели из assets. [stage] получает ключ подписи этапа («Загрузка ИИ-модели…»). */
    fun open(c: Context, asset: String, needMb: Int, stage: (String) -> Unit = {}): OrtSession {
        if (!hasAsset(c, asset)) throw Unavailable("no_model")
        val free = memoryProbe(c)
        if (free < needMb) throw Unavailable("low_ram", free, needMb)
        stage("st_local_model")
        try {
            val env = OrtEnvironment.getEnvironment()
            try { env.setTelemetry(false) } catch (_: Throwable) { }   // телеметрия onnxruntime выключена (и провайдер вырезан из манифеста)
            try {
                return openMapped(c, env, asset)
            } catch (e: OutOfMemoryError) {
                throw e
            } catch (e: Throwable) {
                // mmap из APK не получился — копия во внутреннюю память, потом путь к файлу
                return env.createSession(copyToFiles(c, asset).absolutePath, options())
            }
        } catch (e: OutOfMemoryError) {
            throw Unavailable("oom", cause = e)
        } catch (e: Unavailable) {
            throw e
        } catch (e: Throwable) {
            throw Unavailable("load_failed", cause = e)
        }
    }

    private fun openMapped(c: Context, env: OrtEnvironment, asset: String): OrtSession {
        val afd = c.assets.openFd(asset)
        try {
            FileInputStream(afd.fileDescriptor).use { fis ->
                val buf = fis.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
                return env.createSession(buf, options())
            }
        } finally { try { afd.close() } catch (_: Throwable) { } }
    }

    private fun copyToFiles(c: Context, asset: String): File {
        val f = File(File(c.filesDir, "models").apply { mkdirs() }, asset.substringAfterLast('/'))
        val len = c.assets.openFd(asset).use { it.length }
        if (f.length() != len) {
            c.assets.open(asset).use { i -> FileOutputStream(f).use { o -> i.copyTo(o, 1 shl 20) } }
        }
        return f
    }
}
