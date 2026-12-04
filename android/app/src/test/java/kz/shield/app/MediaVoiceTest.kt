package kz.shield.app

import android.content.Context
import android.content.Intent
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 2.4.6: «Проверить фото/видео», «Голосовое сообщение», настройка Samsung/Xiaomi. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShieldApp::class)
class MediaVoiceTest {
    private lateinit var c: Context
    private val savedProber = AutoServer.prober

    @Before fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        S.lang = "ru"; Prefs.setLang(c, "ru")
        Servers.spaceUrl = Servers.defaultSpaceUrl()
    }

    @After fun tearDown() {
        AutoServer.prober = savedProber
        Servers.spaceUrl = Servers.defaultSpaceUrl()
        Prefs.setServerUrl(c, "")
        S.lang = "ru"
    }

    private fun texts(v: android.view.View): List<String> = v.allViews().filterIsInstance<TextView>().map { it.text.toString() }

    @Test fun sniffDetectsTypesBySignature() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 0)
        assertEquals("image", MediaFile.sniff(jpeg))
        assertEquals("image", MediaFile.sniff("\u0089PNG\r\n\u001a\n".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("audio", MediaFile.sniff("OggS\u0000\u0002".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("audio", MediaFile.sniff("ID3\u0004".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("audio", MediaFile.sniff("\u0000\u0000\u0000\u0020ftypM4A ".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("video", MediaFile.sniff("\u0000\u0000\u0000\u0018ftypmp42".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("audio", MediaFile.sniff("\u0000\u0000\u0000\u0018ftypmp42".toByteArray(Charsets.ISO_8859_1), "audio/mp4"))
        assertEquals("audio", MediaFile.sniff(ByteArray(8), "application/ogg"))
        assertEquals("audio", MediaFile.sniff(ByteArray(8), "", "PTT-20261203-WA0001.opus"))
        assertEquals("audio", MediaFile.sniff(ByteArray(8), "", "voice.oga"))
        assertEquals("unknown", MediaFile.sniff(ByteArray(8), "text/plain", "a.txt"))
    }

    @Test fun safeNameKeepsExtensionAndStripsHeaders() {
        assertEquals("PTT-1.opus", MediaFile.safeName("PTT-1.opus", "voice.ogg"))
        assertEquals("voice.ogg", MediaFile.safeName("", "voice.ogg"))
        assertFalse(MediaFile.safeName("a\r\nb\".jpg", "x").contains("\n"))
    }

    @Test fun shareFiltersRouteMediaAndVoice() {
        fun target(action: String, mime: String): List<String> =
            c.packageManager.queryIntentActivities(Intent(action).setType(mime).addCategory(Intent.CATEGORY_DEFAULT), 0)
                .map { it.activityInfo.name.substringAfterLast('.') }
        assertTrue(target(Intent.ACTION_SEND, "image/jpeg").contains("MediaCheckActivity"))
        assertTrue(target(Intent.ACTION_SEND, "video/mp4").contains("MediaCheckActivity"))
        assertTrue(target(Intent.ACTION_SEND, "audio/ogg").contains("VoiceNoteActivity"))
        assertTrue(target(Intent.ACTION_SEND, "audio/mpeg").contains("VoiceNoteActivity"))
        assertTrue(target(Intent.ACTION_SEND, "application/ogg").contains("VoiceNoteActivity"))
        assertTrue(target(Intent.ACTION_VIEW, "audio/ogg").contains("VoiceNoteActivity"))
        // чек по-прежнему принимает картинки и PDF
        assertTrue(target(Intent.ACTION_SEND, "application/pdf").contains("ReceiptCheckActivity"))
        assertFalse(target(Intent.ACTION_SEND, "application/pdf").contains("MediaCheckActivity"))
    }

    @Test fun newStringsExistInRussianAndKazakh() {
        val keys = listOf("m_media", "m_media_sub", "m_voice", "m_voice_sub", "media_intro", "media_pick", "media_red", "media_green",
            "media_yellow", "voice_intro", "voice_pick", "voice_red", "voice_fake_score", "voice_phrases_label", "voice_transcript_label",
            "cat_sms_code", "cat_relative", "srv_error", "m_setup", "setup_samsung_1", "setup_samsung_2", "setup_xiaomi_1", "setup_xiaomi_2")
        for (k in keys) {
            S.lang = "ru"; val ru = S.t(k)
            S.lang = "kk"; val kk = S.t(k)
            assertNotEquals("нет RU: $k", k, ru)
            assertNotEquals("нет KK: $k", k, kk)
            if (k != "setup_samsung_title" && k != "setup_xiaomi_title") assertNotEquals("KK = RU: $k", ru, kk)
        }
        S.lang = "ru"
        assertTrue(S.t("setup_samsung_1").contains("Smart Call"))
        assertTrue(S.t("setup_samsung_2").contains("никогда не переходят в спящий режим"))
    }

    @Test fun levelTitlesForMediaAndVoice() {
        assertEquals(S.t("media_red"), Ui.levelTitle("red", "media"))
        assertEquals(S.t("voice_green"), Ui.levelTitle("green", "voice"))
    }

    @Test fun mainScreenHasBothNewButtons() {
        Prefs.setFirstRunDone(c)
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val t = texts(a.window.decorView)
        assertTrue(t.contains(S.t("m_media")))
        assertTrue(t.contains(S.t("m_voice")))
        assertTrue(t.contains(S.t("m_setup")))
    }

    private val mediaRed = JSONObject().put("kind", "image").put("risk", 100).put("score", 100).put("level", "red")
        .put("verdict_ru", "Похоже, это фото сделано нейросетью или подделано (100 из 100)").put("verdict_kk", "Бұл фото нейрожелімен жасалған (100/100)")
        .put("reasons_ru", JSONArray().put("В метаданных (C2PA) прямо записано, что файл создан нейросетью (Grok Imagine)"))
        .put("reasons_kk", JSONArray().put("Метадеректерде (C2PA) файлды нейрожелі жасағаны тікелей жазылған"))
        .put("model_available", true).put("only_main_server", false)
        .put("disclaimer_ru", "Это оценка нейросети, а не доказательство.").put("disclaimer_kk", "Бұл нейрожелінің бағасы ғана, дәлел емес.")

    @Test fun mediaResultShowsLevelReasonsAndDisclaimer() {
        val a = Robolectric.buildActivity(MediaCheckActivity::class.java).setup().get()
        a.showResult(mediaRed)
        val t = texts(a.window.decorView)
        assertTrue(t.contains(S.t("media_red")))
        assertTrue(t.any { it.contains("C2PA") })
        assertTrue(t.any { it.contains("не доказательство") })
        assertTrue(t.contains(S.t("media_pick")))
    }

    @Test fun mediaResultInKazakh() {
        S.lang = "kk"
        val a = Robolectric.buildActivity(MediaCheckActivity::class.java).setup().get()
        a.showResult(mediaRed)
        val t = texts(a.window.decorView)
        assertTrue(t.contains(S.t("media_red")))
        assertTrue(t.any { it.contains("Метадеректерде") })
        assertTrue(t.any { it.contains("дәлел емес") })
    }

    @Test fun mediaOnlyMainServerShowsPoliteMessage() {
        val a = Robolectric.buildActivity(MediaCheckActivity::class.java).setup().get()
        a.showResult(JSONObject().put("level", "yellow").put("risk", 30).put("only_main_server", true)
            .put("message_ru", "Проверка фото и видео нейросетью работает только на основном сервере.")
            .put("reasons_ru", JSONArray()))
        assertTrue(texts(a.window.decorView).any { it.contains("только на основном сервере") })
    }

    @Test fun voiceResultShowsTranscriptPhrasesAndScore() {
        val j = JSONObject().put("available", true).put("risk", 100).put("level", "red")
            .put("reasons_ru", JSONArray().put("Просят назвать код из СМС — банк НИКОГДА этого не делает"))
            .put("transcript", "Здравствуйте, это служба безопасности банка. Срочно назовите код из СМС.")
            .put("matched_phrases", JSONArray().put(JSONObject().put("category", "sms_code").put("phrase", "назовите код")))
            .put("voice_fake_score", 91).put("duration_sec", 13.1)
        val a = Robolectric.buildActivity(VoiceNoteActivity::class.java).setup().get()
        a.showResult(j)
        val t = texts(a.window.decorView)
        assertTrue(t.contains(S.t("voice_red")))
        assertTrue(t.any { it.contains("служба безопасности") })
        assertTrue(t.any { it.contains("«назовите код»") && it.contains(S.t("cat_sms_code")) })
        // 2.5.2: вместо «Голос ИИ: 91» — понятная метка + процент + оговорка
        assertTrue(t.contains(S.t("va_ai")))
        assertTrue(t.contains(S.f("va_pct", 91)))
        assertTrue(t.contains(S.t("va_disclaimer")))
    }

    @Test fun voiceUnavailableShowsMessage() {
        val a = Robolectric.buildActivity(VoiceNoteActivity::class.java).setup().get()
        a.showResult(JSONObject().put("available", false).put("only_main_server", true)
            .put("message_ru", "Проверка голосовых работает только на основном сервере."))
        assertTrue(texts(a.window.decorView).any { it.contains("только на основном сервере") })
    }

    @Test fun phoneSetupScreenShowsSamsungAndXiaomi() {
        val a = Robolectric.buildActivity(PhoneSetupActivity::class.java).setup().get()
        val t = texts(a.window.decorView)
        assertTrue(t.contains(S.t("setup_samsung_title").uppercase()) || t.contains(S.t("setup_samsung_title")))
        assertTrue(t.any { it.contains("Smart Call") })
        assertTrue(t.any { it.contains("Автозапуск") })
    }

    @Test fun backupOnlyAnswerFallsBackToMainServer() {
        TestServer(200, """{"only_main_server":true,"level":"yellow","message_ru":"только на основном сервере"}""").use { backup ->
            TestServer(200, """{"only_main_server":false,"model_available":true,"level":"red","risk":97}""").use { main ->
                Prefs.setAutoServer(c, false)
                AutoServer.prober = { true }
                assertTrue(Prefs.setServerUrl(c, backup.url))
                Servers.spaceUrl = main.url
                val j = Api.checkMedia(c, byteArrayOf(1, 2, 3), "x.jpg", "image/jpeg")
                assertEquals("red", j.optString("level"))
                assertEquals(1, backup.hits.get())
                assertEquals(1, main.hits.get())
            }
        }
    }

    @Test fun backupOnlyAnswerKeptWhenNoOtherServer() {
        TestServer(200, """{"available":false,"only_main_server":true,"message_ru":"только на основном сервере"}""").use { backup ->
            Prefs.setAutoServer(c, false)
            AutoServer.prober = { true }
            assertTrue(Prefs.setServerUrl(c, backup.url))
            Servers.spaceUrl = ""
            val j = Api.checkVoiceNote(c, byteArrayOf(1, 2, 3), "v.opus", "audio/ogg")
            assertTrue(j.optBoolean("only_main_server"))
        }
    }
}
