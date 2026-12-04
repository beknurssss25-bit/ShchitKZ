package kz.shield.app

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 2.5.7: настоящие .onnx из assets (те же файлы, что едут в APK) на JVM-версии onnxruntime.
 * Ожидания посчитаны Python-скриптом по серверному коду (voice_auth.windows, HF-процессор Siglip): окна, вероятности, метки.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShieldApp::class)
class OnDeviceModelsTest {
    companion object {
        private val res = File("src/test/resources/ondevice")
        private val models = File("src/main/assets/models")
        private var voice: OrtSession? = null
        private var image: OrtSession? = null

        @BeforeClass @JvmStatic fun load() {
            val env = OrtEnvironment.getEnvironment()
            voice = env.createSession(File(models, "voice_antideepfake_int8.onnx").absolutePath, OnDeviceAi.options())
            image = env.createSession(File(models, "image_ai_detector.onnx").absolutePath, OnDeviceAi.options())
        }

        @AfterClass @JvmStatic fun close() { voice?.close(); image?.close() }

        fun f32(name: String): FloatArray {
            val b = ByteBuffer.wrap(File(res, name).readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            return FloatArray(b.remaining() / 4) { b.getFloat() }
        }
    }

    @Test fun voiceMatchesServerWindowsAndPython() {
        val exp = org.json.JSONArray(File(res, "voice_expected.json").readText())
        for (i in 0 until exp.length()) {
            val e = exp.getJSONObject(i)
            val a = f32(e.getString("file"))
            assertEquals(e.getInt("samples"), a.size)
            val ws = OnDeviceVoice.windows(a)
            assertEquals("windows ${e.getString("src")}", e.getInt("windows"), ws.size)
            if (ws.isNotEmpty()) {
                val head = e.getJSONArray("w0_head")
                for (k in 0 until 5) assertEquals(head.getDouble(k), ws[0][k].toDouble(), 1e-7)
            }
            val s = OnDeviceVoice.score(voice!!, a)
            val probs = e.getJSONArray("probs")
            for (k in 0 until probs.length()) assertEquals("p ${e.getString("src")}[$k]", probs.getDouble(k), s.probs[k], 2e-3)
            var lbl = e.getString("label")
            if (ws.size == 1 && lbl == "real" && e.getDouble("median") > OnDeviceVoice.LO / 2) lbl = "unsure"
            assertEquals("label ${e.getString("src")}", lbl, s.label)
            // JSON в форме сервера читается тем же VoiceAuthUi
            val j = OnDeviceVoice.toJson(s, a.size / 16000.0)
            assertTrue(j.getBoolean("offline_local"))
            val v = VoiceAuthUi.parse(j)!!
            assertEquals(lbl, v.label)
        }
    }

    @Test fun realAndAiVoicesAreSeparated() {
        val real = OnDeviceVoice.score(voice!!, f32("v0.f32"))
        val ai = OnDeviceVoice.score(voice!!, f32("v4.f32"))
        assertEquals("real", real.label)
        assertEquals("ai", ai.label)
        assertTrue(ai.percent!! >= 90)
    }

    @Test fun silenceAndShortAudioAreNotScored() {
        assertEquals(0, OnDeviceVoice.windows(FloatArray(16000 * 5)).size)
        assertEquals(0, OnDeviceVoice.windows(FloatArray(8000) { 0.3f }).size)
        val s = OnDeviceVoice.score(voice!!, FloatArray(16000 * 5))
        assertEquals("na", s.label)
        assertEquals("na", VoiceAuthUi.parse(OnDeviceVoice.toJson(s, 5.0))!!.label)
    }

    @Test fun tailIsTiledAndWindowsCapped() {
        val a = FloatArray(16000 * 5) { if (it % 2 == 0) 0.2f else -0.2f }
        val ws = OnDeviceVoice.windows(a)
        assertEquals(2, ws.size)
        assertEquals(64000, ws[1].size)
        assertEquals(a[64000 + 5], ws[1][5], 0f)
        assertEquals(a[64000 + 3], ws[1][16000 + 3], 0f)   // хвост 1 с повторён по кругу
        assertEquals(6, OnDeviceVoice.windows(FloatArray(16000 * 60) { 0.1f }).size)
    }

    @Test fun medianIsLikeNumpy() {
        assertEquals(0.3, OnDeviceVoice.median(doubleArrayOf(0.9, 0.1, 0.3)), 1e-12)
        assertEquals(0.2, OnDeviceVoice.median(doubleArrayOf(0.1, 0.3)), 1e-12)
    }

    @Test fun resampleAndWav() {
        val sr = 48000
        val sine = FloatArray(sr * 2) { Math.sin(2 * Math.PI * 440 * it / sr).toFloat() * 0.5f }
        val r = OnDeviceVoice.resample(sine, sr)
        assertEquals(32000, r.size)
        assertEquals(0.5, r.maxOrNull()!!.toDouble(), 0.03)
        // WAV 16 кГц моно без передискретизации
        val pcm = ByteBuffer.allocate(44 + 32000).order(ByteOrder.LITTLE_ENDIAN)
        pcm.put("RIFF".toByteArray()).putInt(36 + 32000).put("WAVE".toByteArray()).put("fmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16).put("data".toByteArray()).putInt(32000)
        for (i in 0 until 16000) pcm.putShort((Math.sin(2 * Math.PI * 300 * i / 16000) * 8000).toInt().toShort())
        val w = OnDeviceVoice.parseWav(pcm.array())!!
        assertEquals(16000, w.size)
        assertEquals(8000 / 32768.0, w.maxOrNull()!!.toDouble(), 0.01)
    }

    /** JPEG -> ARGB через javax.imageio (JDK; в android.jar его нет, поэтому через рефлексию). */
    private fun argb(name: String): Triple<IntArray, Int, Int> {
        val im = Class.forName("javax.imageio.ImageIO").getMethod("read", File::class.java).invoke(null, File(res, name))!!
        val c = im.javaClass
        val w = c.getMethod("getWidth").invoke(im) as Int
        val h = c.getMethod("getHeight").invoke(im) as Int
        val get = c.getMethod("getRGB", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        val px = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) px[y * w + x] = get.invoke(im, x, y) as Int
        return Triple(px, w, h)
    }

    @Test fun imagePreprocessMatchesHfProcessorAndModelMatchesPython() {
        val exp = org.json.JSONArray(File(res, "image_expected.json").readText())
        for (i in 0 until exp.length()) {
            val e = exp.getJSONObject(i)
            val (px, w, h) = argb(e.getString("file"))
            assertEquals(e.getInt("w"), w); assertEquals(e.getInt("h"), h)
            val t = OnDeviceImage.tensorData(OnDeviceImage.resizePil(px, w, h))
            if (e.has("tensor")) {
                val ref = f32(e.getString("tensor"))
                assertEquals(ref.size, t.size)
                var mx = 0f
                for (k in ref.indices) mx = maxOf(mx, Math.abs(ref[k] - t[k]))
                assertTrue("tensor diff $mx (${e.getString("src")})", mx < 0.02f)
            }
            val p = OnDeviceImage.probAi(image!!, t)
            assertEquals("p ${e.getString("src")}", e.getDouble("p"), p, 0.02)
        }
    }

    @Test fun imageSeparatesAiFromRealPhotos() {
        val exp = org.json.JSONArray(File(res, "image_expected.json").readText())
        for (i in 0 until 5) {
            val e = exp.getJSONObject(i)
            val (px, w, h) = argb(e.getString("file"))
            val p = OnDeviceImage.probAi(image!!, OnDeviceImage.tensorData(OnDeviceImage.resizePil(px, w, h)))
            val ai = e.getString("src").startsWith("ai_")
            assertEquals(e.getString("src"), ai, p >= 0.5)
        }
    }

    @Test fun c2paMetadataRaisesScore() {
        val bytes = File(res, "i0.jpg").readBytes()
        val m = OnDeviceImage.metadata(bytes, null, null)
        assertTrue(m.c2pa)
        assertTrue(m.c2paAi)
        val j = OnDeviceImage.buildResult(0.2, m, "image")
        assertTrue(j.getInt("score") >= 95)
        assertEquals("red", j.getString("level"))
        assertTrue(j.getBoolean("offline_local"))
        assertFalse(j.getBoolean("only_main_server"))
    }

    @Test fun buildResultLevelsAndTexts() {
        val none = OnDeviceImage.Meta()
        val g = OnDeviceImage.buildResult(0.10, none, "image")
        assertEquals("green", g.getString("level")); assertEquals(10, g.getInt("score"))
        val y = OnDeviceImage.buildResult(0.50, OnDeviceImage.Meta(camera = "Apple iPhone 14"), "image")
        assertEquals("yellow", y.getString("level")); assertEquals(45, y.getInt("score"))   // −5 за данные камеры, как на сервере
        val r = OnDeviceImage.buildResult(0.9, none, "video", listOf(0.9, 0.2))
        assertEquals("red", r.getString("level")); assertEquals(2, r.getInt("frames_checked"))
        assertTrue(r.getJSONArray("reasons_kk").length() >= 3)
    }

    @Test fun lowRamAndOomMessagesAreHonest() {
        S.lang = "ru"
        val m = OnDeviceAi.message(OnDeviceAi.Unavailable("low_ram", 300, 700))
        assertTrue(m, m.contains("300") && m.contains("700") && m.contains("памяти"))
        assertTrue(OnDeviceAi.message(OnDeviceAi.Unavailable("oom")).contains("памяти"))
        S.lang = "kk"
        assertTrue(OnDeviceAi.message(OnDeviceAi.Unavailable("oom")).contains("жад"))
        S.lang = "ru"
    }

    @Test fun fallbackUsesServerWhenUpAndPhoneWhenDown() {
        val serverOk = JSONObject().put("level", "green").put("risk", 5)
        val local = JSONObject().put("offline_local", true)
        assertEquals(serverOk, OfflineFallback.run({ serverOk }, true) { local })
        assertEquals(local, OfflineFallback.run({ throw java.net.UnknownHostException("x") }, true) { local })
        val onlyMain = JSONObject().put("only_main_server", true)
        assertEquals(local, OfflineFallback.run({ onlyMain }, true) { local })
        // телефон не смог (мало памяти) — показываем честное сообщение запасного сервера или ошибку
        assertEquals(onlyMain, OfflineFallback.run({ onlyMain }, true) { throw OfflineFallback.LocalFailure("low") })
        try { OfflineFallback.run({ throw java.io.IOException("down") }, true) { throw OfflineFallback.LocalFailure("low") }; throw AssertionError() }
        catch (e: OfflineFallback.LocalFailure) { assertEquals("low", e.msg) }
        // нехватка памяти на телефоне — честное сообщение про память, а не ошибка сервера
        try { OfflineFallback.run({ throw java.io.IOException("down") }, true) { throw OfflineFallback.LocalFailure("oom", OutOfMemoryError()) }; throw AssertionError() }
        catch (e: OfflineFallback.LocalFailure) { assertEquals("oom", e.msg) }
        try { OfflineFallback.run({ throw java.io.IOException("down") }, true) { throw OfflineFallback.LocalFailure("m", OnDeviceAi.Unavailable("low_ram", 1, 2)) }; throw AssertionError() }
        catch (e: OfflineFallback.LocalFailure) { assertEquals("m", e.msg) }
        // моделей в сборке нет — как в 2.5.6
        try { OfflineFallback.run({ throw java.io.IOException("down") }, false) { local }; throw AssertionError() } catch (e: java.io.IOException) { }
        assertNotNull(OfflineFallback.run({ onlyMain }, false) { local })
    }

    @Test fun onnxruntimeTelemetryIsRemovedFromManifest() {
        val m = File("src/main/AndroidManifest.xml").readText()
        assertTrue(m.contains("ai.onnxruntime.TelemetryInitializer"))
        val k = m.indexOf("ai.onnxruntime.TelemetryInitializer")
        assertTrue("провайдер телеметрии должен быть вырезан", m.substring(k, m.indexOf("/>", k)).contains("tools:node=\"remove\""))
    }
}
