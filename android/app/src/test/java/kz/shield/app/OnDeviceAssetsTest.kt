package kz.shield.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 2.5.7: загрузка модели из assets (mmap через AssetFileDescriptor, как на телефоне) и полный путь «файл голосового -> ответ». */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShieldApp::class)
class OnDeviceAssetsTest {
    private val c: Context get() = ApplicationProvider.getApplicationContext()

    private fun wav(a: FloatArray): ByteArray {
        val bb = ByteBuffer.allocate(44 + a.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray()).putInt(36 + a.size * 2).put("WAVE".toByteArray()).put("fmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16).put("data".toByteArray()).putInt(a.size * 2)
        for (x in a) bb.putShort((x * 32767f).toInt().coerceIn(-32768, 32767).toShort())
        return bb.array()
    }

    private fun f32(name: String): FloatArray {
        val b = ByteBuffer.wrap(File("src/test/resources/ondevice/$name").readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(b.remaining() / 4) { b.getFloat() }
    }

    @Test fun assetsArePresentAndUncompressed() {
        assertTrue(OnDeviceAi.hasAsset(c, OnDeviceAi.VOICE_ASSET))
        assertTrue(OnDeviceAi.hasAsset(c, OnDeviceAi.IMAGE_ASSET))
        assertTrue(OnDeviceAi.available(c))
    }

    @Test fun voiceEndToEndFromWavBytes_realAndAi() {
        OnDeviceAi.memoryProbe = { 4000 }
        val stages = ArrayList<String>()
        val real = OnDeviceVoice.analyze(c, wav(f32("v0.f32"))) { stages += it }
        assertTrue(real.getBoolean("offline_local"))
        assertEquals("real", real.getJSONObject("voice_auth").getString("label"))
        assertEquals("green", real.getString("level"))
        assertTrue(stages.contains("st_local_model") && stages.contains("st_local_voice"))
        val ai = OnDeviceVoice.analyze(c, wav(f32("v4.f32")))
        assertEquals("ai", ai.getJSONObject("voice_auth").getString("label"))
        assertEquals("red", ai.getString("level"))
        assertTrue(ai.getJSONObject("voice_auth").getInt("ai_percent") >= 90)
    }

    @Test fun imageSessionOpensFromAssets() {
        OnDeviceAi.memoryProbe = { 4000 }
        OnDeviceAi.open(c, OnDeviceAi.IMAGE_ASSET, OnDeviceAi.IMAGE_NEED_MB).use { s -> assertEquals(1, s.inputNames.size) }
        assertTrue("модель должна читаться из APK без копии во внутреннюю память", !File(c.filesDir, "models").exists())
    }

    @Test fun lowMemoryRefusesHonestlyBeforeLoading() {
        OnDeviceAi.memoryProbe = { 200 }
        try { OnDeviceAi.open(c, OnDeviceAi.VOICE_ASSET, OnDeviceAi.VOICE_NEED_MB); fail() }
        catch (e: OnDeviceAi.Unavailable) { assertEquals("low_ram", e.kind); assertEquals(200, e.freeMb) }
        try { OfflineFallback.voice(c, wav(f32("v0.f32")), { throw java.io.IOException("down") }); fail() }
        catch (e: OfflineFallback.LocalFailure) { assertTrue(e.msg.contains("200")) }
        OnDeviceAi.memoryProbe = { c -> OnDeviceAi.freeMb(c) }
    }
}
