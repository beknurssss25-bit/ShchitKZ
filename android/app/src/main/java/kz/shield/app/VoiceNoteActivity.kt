package kz.shield.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject

/**
 * 2.4.6 «Голосовое сообщение»: файл из WhatsApp (.opus/.ogg), Telegram (.oga/.ogg), .m4a, .mp3, .wav.
 * Открывается с главного экрана и через «Поделиться» голосовым из WhatsApp/Telegram.
 * Сервер (/check-voice-note) конвертирует ffmpeg и прогоняет через ТОТ ЖЕ анализ, что и звонок
 * (детектор синтетического голоса + расшифровка Whisper + фразы мошенников).
 */
class VoiceNoteActivity : AppCompatActivity() {

    private lateinit var resultBox: LinearLayout
    private var pickBtn: android.view.View? = null

    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { onFile(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = Ui.page(this, S.t("m_voice"))
        col.addView(Ui.callout(this, "info", R.drawable.ic_mic, S.t("voice_intro"), true))
        pickBtn = Ui.button(this, S.t("voice_pick"), Ui.BLUE, R.drawable.ic_mic) {
            pick.launch(arrayOf("audio/*", "application/ogg", "video/ogg", "application/octet-stream"))
        }
        col.addView(pickBtn)
        col.addView(Ui.caption(this, S.t("voice_hint")).apply { setPadding(Ui.dp(this@VoiceNoteActivity, 4), 0, 0, 0) })
        resultBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(resultBox)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        i ?: return
        sharedUri(i)?.let { onFile(it) }
    }

    @Suppress("DEPRECATION")
    private fun sharedUri(i: Intent): Uri? {
        if (i.action != Intent.ACTION_SEND && i.action != Intent.ACTION_VIEW) return null
        val stream = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else i.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
        return stream ?: i.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri ?: i.data
    }

    private fun message(text: String) {
        resultBox.removeAllViews()
        resultBox.addView(Ui.callout(this, "yellow", R.drawable.ic_warning, text, true))
    }

    /** Файл не подошёл (слишком большой / не голосовое) — понятное сообщение без кнопки повтора. */
    private class BadFile(val key: String) : Exception(key)

    /**
     * 2.5.2: статус «Проверка запущена…» появляется СРАЗУ (и при «Поделиться» из WhatsApp), чтение файла
     * и отправка идут в фоне; этапы «Загрузка… → Анализ голоса… → Расшифровка речи…» + секунды.
     */
    private fun onFile(uri: Uri) {
        var prepared: Triple<ByteArray, String, String>? = null
        var st: ProgressStatus? = null
        st = Run.withStatus(resultBox, ProgressLogic.VOICE, pickBtn, work = {
            val cr = contentResolver
            val mime = MediaFile.mime(cr, uri)
            val name = MediaFile.displayName(cr, uri)
            val data = MediaFile.read(cr, uri, MediaFile.MAX_VOICE) ?: throw BadFile("voice_too_big")
            val kind = MediaFile.sniff(data.copyOfRange(0, minOf(64, data.size)), mime, name ?: "")
            if (kind == "image" || kind == "unknown" && data.size < 1000) throw BadFile("voice_bad_file")
            val ext = when {
                mime.contains("ogg") || mime.contains("opus") -> "ogg"; mime.contains("mpeg") -> "mp3"
                mime.contains("mp4") || mime.contains("m4a") || mime.contains("aac") -> "m4a"; mime.contains("wav") -> "wav"
                else -> "ogg"
            }
            val p = Triple(data, MediaFile.safeName(name, "voice.$ext"), mime.ifBlank { "audio/ogg" })
            prepared = p
            OfflineFallback.voice(this, p.first, { Api.checkVoiceNote(this, p.first, p.second, p.third) }) { k -> runOnUiThread { st?.stage(k) } }
        }) { r -> handle(r, prepared) }
    }

    /** 2.5.1: повторная отправка того же файла («Проверить ещё раз»). */
    private fun send(data: ByteArray, fname: String, mime: String) {
        val p = Triple(data, fname, mime)
        var st: ProgressStatus? = null
        st = Run.withStatus(resultBox, ProgressLogic.VOICE, pickBtn, work = {
            OfflineFallback.voice(this, data, { Api.checkVoiceNote(this, data, fname, mime) }) { k -> runOnUiThread { st?.stage(k) } }
        }) { r -> handle(r, p) }
    }

    private fun handle(r: Result<JSONObject>, p: Triple<ByteArray, String, String>?) {
        if (isFinishing || isDestroyed) return
        resultBox.removeAllViews()
        r.onSuccess {
            showResult(it)
            if (p != null && (it.optBoolean("only_main_server") || !it.optBoolean("available", true))) addRetry(p.first, p.second, p.third)
        }.onFailure {
            if (it is BadFile) { message(S.t(it.key)); return }
            if (it is OfflineFallback.LocalFailure) { message(it.msg); if (p != null) addRetry(p.first, p.second, p.third); return }
            resultBox.addView(Ui.callout(this, "yellow", R.drawable.ic_warning, S.f("st_failed", Api.describe(it)), true))
            if (p != null) addRetry(p.first, p.second, p.third)
        }
    }

    private fun addRetry(data: ByteArray, fname: String, mime: String) {
        resultBox.addView(Ui.button(this, S.t("retry_check"), Ui.BLUE, R.drawable.ic_mic) { send(data, fname, mime) })
    }

    /** Для тестов и демо: показать готовый ответ сервера. */
    internal fun showResult(j: JSONObject) {
        val kk = S.lang == "kk"
        if (!j.optBoolean("available", true)) {
            val m = j.optString(if (kk) "message_kk" else "message_ru").takeIf { it.isNotEmpty() && it != "null" } ?: S.t("voice_only_main")
            resultBox.addView(Ui.callout(this, "info", R.drawable.ic_help, m, true))
            return
        }
        val local = j.optBoolean("offline_local")
        if (local) resultBox.addView(Ui.callout(this, "info", R.drawable.ic_help, S.t("local_label") + ". " + S.t("local_why"), true))
        val card = JSONObject(j.toString())
        card.put("reasons", j.optJSONArray(if (kk) "reasons_kk" else "reasons_ru") ?: j.optJSONArray("reasons"))
        resultBox.addView(Ui.resultCard(this, card, "voice"))

        // 2.5.2: подлинность голоса — честная метка «настоящий / возможно ИИ / не уверено» (рус/қаз)
        VoiceAuthUi.addCard(this, resultBox, j)
        if (local) {   // 2.5.7: без интернета нет расшифровки и фраз — не показываем пустые «ничего не найдено»
            resultBox.addView(Ui.caption(this, S.t("local_voice_note")).apply { setPadding(Ui.dp(this@VoiceNoteActivity, 4), Ui.dp(this@VoiceNoteActivity, 6), 0, Ui.dp(this@VoiceNoteActivity, 6)) })
            val dur0 = j.optDouble("duration_sec", 0.0)
            if (dur0 > 0) resultBox.addView(Ui.caption(this, S.f("voice_duration", dur0.toInt())).apply { setPadding(Ui.dp(this@VoiceNoteActivity, 4), 0, 0, Ui.dp(this@VoiceNoteActivity, 4)) })
            val d = j.optString(if (kk) "disclaimer_kk" else "disclaimer_ru").takeIf { it.isNotEmpty() && it != "null" } ?: S.t("voice_disclaimer")
            resultBox.addView(Ui.callout(this, "yellow", R.drawable.ic_warning, d, false))
            return
        }

        // Фразы мошенников
        val phrases = j.optJSONArray("matched_phrases")
        resultBox.addView(Ui.label(this, S.t("voice_phrases_label")))
        val pc = Ui.card(this, Ui.SURFACE)
        if (phrases != null && phrases.length() > 0) {
            for (i in 0 until phrases.length()) {
                val p = phrases.optJSONObject(i) ?: continue
                val cat = p.optString("category")
                val title = S.t("cat_$cat").let { if (it == "cat_$cat") cat else it }
                pc.addView(Ui.text(this, "«" + p.optString("phrase") + "» — " + title, 15f, false, Ui.levelColor("red")).apply {
                    setPadding(0, Ui.dp(this@VoiceNoteActivity, 3), 0, Ui.dp(this@VoiceNoteActivity, 3))
                })
            }
        } else pc.addView(Ui.caption(this, S.t("voice_phrases_none")))
        resultBox.addView(pc)

        // Расшифровка
        resultBox.addView(Ui.label(this, S.t("voice_transcript_label")))
        val t = j.optString("transcript").takeIf { it.isNotEmpty() && it != "null" }
        resultBox.addView(Ui.card(this, Ui.SURFACE).apply {
            addView(if (t != null) Ui.body(this@VoiceNoteActivity, t) else Ui.caption(this@VoiceNoteActivity, S.t("voice_transcript_none")))
            val dur = j.optDouble("duration_sec", 0.0)
            if (dur > 0) addView(Ui.caption(this@VoiceNoteActivity, S.f("voice_duration", dur.toInt())).apply {
                setPadding(0, Ui.dp(this@VoiceNoteActivity, 6), 0, 0)
            })
            if (j.optBoolean("truncated")) addView(Ui.caption(this@VoiceNoteActivity, S.t("voice_truncated")))
        })
        val disc = j.optString(if (kk) "disclaimer_kk" else "disclaimer_ru").takeIf { it.isNotEmpty() && it != "null" } ?: S.t("voice_disclaimer")
        resultBox.addView(Ui.callout(this, "yellow", R.drawable.ic_warning, disc, false))
    }
}
