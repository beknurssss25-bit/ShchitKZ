package kz.shield.app

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject

/**
 * 2.4.6 «Проверить фото/видео»: сделано ли нейросетью (ИИ-лицо, поддельный документ, дипфейк-видео).
 * Файл уходит на сервер БЕЗ перекодирования (метаданные C2PA/EXIF важны). Сервер: /check-media.
 * Открывается с главного экрана и через «Поделиться» фото/видео из WhatsApp, Telegram, галереи.
 * Результат — оценка 0-100, уровень, объяснения на русском/казахском и оговорка «это оценка».
 */
class MediaCheckActivity : AppCompatActivity() {

    private lateinit var resultBox: LinearLayout
    private lateinit var preview: ImageView
    private var pickBtn: View? = null

    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { onFile(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = Ui.page(this, S.t("m_media"))
        col.addView(Ui.callout(this, "info", R.drawable.ic_camera, S.t("media_intro"), true))
        pickBtn = Ui.button(this, S.t("media_pick"), Ui.BLUE, R.drawable.ic_camera) {
            pick.launch(arrayOf("image/*", "video/*"))
        }
        col.addView(pickBtn)
        col.addView(Ui.caption(this, S.t("media_hint")).apply { setPadding(Ui.dp(this@MediaCheckActivity, 4), 0, 0, 0) })
        preview = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(-1, Ui.dp(this@MediaCheckActivity, 200)).apply {
                topMargin = Ui.dp(this@MediaCheckActivity, 8); bottomMargin = Ui.dp(this@MediaCheckActivity, 8)
            }
            visibility = View.GONE
            background = Ui.rounded(this@MediaCheckActivity, Ui.SURFACE, 16, Ui.STROKE)
        }
        col.addView(preview)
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

    private class BadFile(val key: String) : Exception(key)
    private class Prepared(val kind: String, val data: ByteArray, val fname: String, val mime: String)

    /** 2.5.2: статус «Проверка запущена…» сразу (в том числе при «Поделиться»), чтение файла — в фоне. */
    private fun onFile(uri: Uri) {
        var prep: Prepared? = null
        var stRef: ProgressStatus? = null
        val st = Run.withStatus(resultBox, ProgressLogic.IMAGE, pickBtn, work = {
            val cr = contentResolver
            val mime = MediaFile.mime(cr, uri)
            val name = MediaFile.displayName(cr, uri)
            val data = MediaFile.read(cr, uri, MediaFile.MAX_VIDEO) ?: throw BadFile("media_too_big")
            val kind = MediaFile.sniff(data.copyOfRange(0, minOf(64, data.size)), mime, name ?: "")
            if (kind != "image" && kind != "video") throw BadFile("media_bad_file")
            if (kind == "image" && data.size > MediaFile.MAX_IMAGE) throw BadFile("media_too_big")
            val p = Prepared(kind, data, MediaFile.safeName(name, if (kind == "video") "video.mp4" else "photo.jpg"),
                mime.ifBlank { if (kind == "video") "video/mp4" else "image/jpeg" })
            prep = p
            runOnUiThread { if (!isFinishing) showPreview(kind, data, uri) }
            OfflineFallback.media(this, p.kind, p.data, { Api.checkMedia(this, p.data, p.fname, p.mime) }) { k -> runOnUiThread { stRef?.stage(k) } }
        }) { r -> handle(r, prep) }
        stRef = st
        // видео: этапы «Анализ кадров видео…» вместо «Анализ фото…»
        val m = MediaFile.mime(contentResolver, uri)
        if (m.startsWith("video")) st.start(ProgressLogic.VIDEO)
    }

    /** 2.5.1: «Проверить ещё раз» — тот же файл. */
    private fun send(kind: String, data: ByteArray, fname: String, sendMime: String) {
        val p = Prepared(kind, data, fname, sendMime)
        var stRef: ProgressStatus? = null
        stRef = Run.withStatus(resultBox, if (kind == "video") ProgressLogic.VIDEO else ProgressLogic.IMAGE, pickBtn,
            work = {
                OfflineFallback.media(this, kind, data, { Api.checkMedia(this, data, fname, sendMime) }) { k -> runOnUiThread { stRef?.stage(k) } }
            }) { r -> handle(r, p) }
    }

    private fun handle(r: Result<JSONObject>, p: Prepared?) {
        if (isFinishing || isDestroyed) return
        resultBox.removeAllViews()
        r.onSuccess {
            showResult(it)
            if (p != null && it.optBoolean("only_main_server")) addRetry(p.kind, p.data, p.fname, p.mime)
        }.onFailure {
            if (it is BadFile) { message(S.t(it.key)); return }
            if (it is OfflineFallback.LocalFailure) { message(it.msg); if (p != null) addRetry(p.kind, p.data, p.fname, p.mime); return }
            resultBox.addView(Ui.callout(this, "yellow", R.drawable.ic_warning, S.f("st_failed", Api.describe(it)), true))
            if (p != null) addRetry(p.kind, p.data, p.fname, p.mime)
        }
    }

    private fun addRetry(kind: String, data: ByteArray, fname: String, sendMime: String) {
        resultBox.addView(Ui.button(this, S.t("retry_check"), Ui.BLUE, R.drawable.ic_camera) { send(kind, data, fname, sendMime) })
    }

    private fun showPreview(kind: String, data: ByteArray, uri: Uri) {
        val bmp: Bitmap? = try {
            if (kind == "image") {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(data, 0, data.size, o)
                var s = 1
                while (maxOf(o.outWidth, o.outHeight) / s > 1200) s *= 2
                BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = s })
            } else {
                val mmr = MediaMetadataRetriever()
                try { mmr.setDataSource(this, uri); mmr.getFrameAtTime(0) } finally { try { mmr.release() } catch (_: Throwable) { } }
            }
        } catch (_: Throwable) { null }
        if (bmp != null) { preview.setImageBitmap(bmp); preview.visibility = View.VISIBLE } else preview.visibility = View.GONE
    }

    /** Для тестов и демо: показать готовый ответ сервера. */
    internal fun showResult(j: JSONObject) {
        val kk = S.lang == "kk"
        if (j.optBoolean("offline_local")) resultBox.addView(Ui.callout(this, "info", R.drawable.ic_help, S.t("local_label") + ". " + S.t("local_why"), true))
        val card = JSONObject(j.toString())
        // Заголовок карточки — «фото/видео», а не «звонок»; причины уже на нужном языке.
        card.put("reasons", j.optJSONArray(if (kk) "reasons_kk" else "reasons_ru") ?: j.optJSONArray("reasons"))
        resultBox.addView(Ui.resultCard(this, card, "media"))
        val verdict = j.optString(if (kk) "verdict_kk" else "verdict_ru")
        if (verdict.isNotEmpty() && verdict != "null") resultBox.addView(Ui.body(this, verdict).apply {
            setPadding(Ui.dp(this@MediaCheckActivity, 4), Ui.dp(this@MediaCheckActivity, 4), 0, Ui.dp(this@MediaCheckActivity, 4))
        })
        if (j.optBoolean("only_main_server")) {
            val m = j.optString(if (kk) "message_kk" else "message_ru")
            if (m.isNotEmpty() && m != "null") resultBox.addView(Ui.callout(this, "info", R.drawable.ic_help, m, false))
        }
        // 2.5.2: видео — подлинность голоса в звуковой дорожке (если сервер её оценил)
        if (j.has("voice_auth")) VoiceAuthUi.addCard(this, resultBox, j)
        val frames = j.optInt("frames_checked", 0)
        if (frames > 0) resultBox.addView(Ui.caption(this, S.f("media_frames", frames)).apply {
            setPadding(Ui.dp(this@MediaCheckActivity, 4), 0, 0, Ui.dp(this@MediaCheckActivity, 4))
        })
        val disc = j.optString(if (kk) "disclaimer_kk" else "disclaimer_ru").takeIf { it.isNotEmpty() && it != "null" } ?: S.t("media_disclaimer")
        resultBox.addView(Ui.callout(this, "yellow", R.drawable.ic_warning, disc, false))
    }
}
