package kz.shield.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 2.5.3: главный сценарий — выбрать фото / скриншот / PDF чека и нажать «Проверить чек»: файл целиком уходит на
 * /check-receipt (у настоящих чеков QR-кода обычно нет). Ссылка на чек и сканер QR — необязательные кнопки ниже.
 * Проверка чека: ссылка, фото, скриншот или PDF (в том числе «Поделиться» / «Открыть»).
 * Ссылки идут через ReceiptCheck (/check-receipt-url), если в QR на фото/странице PDF есть ссылка — тоже.
 * PDF на устройстве рисуется через PdfRenderer (превью + QR); файл целиком уходит на /check-receipt,
 * где сервер читает встроенный текст (поля суммы, ФИО, номера) или, если текста нет, OCR страниц.
 * Каждый результат сохраняется в «История → Чеки». Экстры: text+source; receipt_id; ACTION_SEND/VIEW с файлом.
 *
 * Распознавание кириллицы — на сервере (Tesseract rus+kaz / текст PDF).
 * QR читается на устройстве (ZXing) и дублируется на сервере. Это эвристика, не ответ банка.
 */
class ReceiptCheckActivity : AppCompatActivity() {

    private lateinit var resultBox: LinearLayout
    private lateinit var preview: ImageView
    private lateinit var linkInput: EditText
    private lateinit var clipBox: LinearLayout
    private var clipOffered = false
    private var photoUri: Uri? = null
    private val triggers = mutableListOf<android.view.View>()

    private val cameraPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) launchCamera() else Toast.makeText(this, S.t("perm_camera"), Toast.LENGTH_LONG).show()
    }
    private val takePicture = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) photoUri?.let { setChosen(it, "photo") }
    }
    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { setChosen(it, "photo") }
    }
    /** Необязательный сканер QR (вторичная кнопка): ссылка на чек из QR-кода. */
    private val scanQr = registerForActivityResult(com.journeyapps.barcodescanner.ScanContract()) { r ->
        r.contents?.let { handleQr(it) }
    }
    private var chosen: Uri? = null
    private var chosenSource = "photo"
    private lateinit var chosenLabel: android.widget.TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = Ui.page(this, S.t("m_receipt"))
        // 2.5.3: главный сценарий — фото / скриншот / PDF → «Проверить чек». QR не нужен.
        col.addView(Ui.callout(this, "info", R.drawable.ic_receipt, S.t("rc2_intro"), true))
        col.addView(Ui.button(this, S.t("rc2_pick"), Ui.GREY, R.drawable.ic_receipt) {
            pickFile.launch(arrayOf("image/*", "application/pdf"))
        }.also { triggers += it })
        col.addView(Ui.button(this, S.t("receipt_photo"), Ui.GREY, R.drawable.ic_camera) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                launchCamera()
            else cameraPerm.launch(Manifest.permission.CAMERA)
        }.also { triggers += it })
        chosenLabel = Ui.caption(this, "").apply { visibility = android.view.View.GONE }
        col.addView(chosenLabel)
        preview = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(-1, Ui.dp(this@ReceiptCheckActivity, 180)).apply {
                topMargin = Ui.dp(this@ReceiptCheckActivity, 8); bottomMargin = Ui.dp(this@ReceiptCheckActivity, 8)
            }
            visibility = android.view.View.GONE
            background = Ui.rounded(this@ReceiptCheckActivity, Ui.SURFACE, 16, Ui.STROKE)
        }
        col.addView(preview)
        col.addView(Ui.button(this, S.t("rc2_check"), Ui.BLUE, R.drawable.ic_verified) { checkChosen() }.also { triggers += it })
        resultBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(resultBox)

        // Дополнительно (необязательно): ссылка на чек из СМС и сканер QR.
        col.addView(Ui.label(this, S.t("rc2_extra")))
        col.addView(Ui.label(this, S.t("rc_link_label")))
        linkInput = Ui.input(this, S.t("rc_link_hint")).apply {
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, _, _ -> checkLink(text.toString(), "manual"); true }
        }
        col.addView(linkInput)
        val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = Ui.lp(this@ReceiptCheckActivity) }
        row.addView(Ui.button(this, S.t("rc_paste"), Ui.GREY, R.drawable.ic_copy) {
            val clip = clipText()
            if (clip.isBlank()) Toast.makeText(this, S.t("rc_clip_empty"), Toast.LENGTH_SHORT).show()
            else linkInput.setText(KaspiLink.extract(clip) ?: clip.trim())
        })
        row.addView(Ui.button(this, S.t("rc2_check_link"), Ui.BLUE, R.drawable.ic_link) {
            checkLink(linkInput.text.toString(), "manual")
        }.also { triggers += it })
        col.addView(row)
        clipBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(clipBox)
        col.addView(Ui.button(this, S.t("rc2_qr"), Ui.GREY, R.drawable.ic_qr) {
            scanQr.launch(MainActivity.qrOptions())
        }.also { triggers += it })
        handleIntent(intent)
    }

    /** Файл выбран (галерея / PDF / камера): показываем имя, проверка — по кнопке «Проверить чек». */
    internal fun setChosen(uri: Uri, source: String) {
        chosen = uri; chosenSource = source
        val name = try { ReceiptFile.filename(contentResolver, uri, "") } catch (_: Throwable) { "" }
        chosenLabel.text = S.f("rc2_chosen", name.ifBlank { uri.lastPathSegment ?: "" })
        chosenLabel.visibility = android.view.View.VISIBLE
        resultBox.removeAllViews()
    }

    /** Кнопка «Проверить чек»: выбранный файл уходит на сервер (QR не нужен). */
    internal fun checkChosen() {
        val u = chosen
        if (u == null) {
            resultBox.removeAllViews()
            resultBox.addView(Ui.callout(this, "yellow", R.drawable.ic_receipt, S.t("rc2_none"), true))
            return
        }
        onFile(u, chosenSource)
    }

    private fun handleQr(text: String) {
        val link = KaspiLink.extract(text)
        if (link != null) { linkInput.setText(link); checkLink(text, "qr") }
        else { resultBox.removeAllViews(); resultBox.addView(Ui.caption(this, S.t("rc2_qr_none"))) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        i ?: return
        val id = i.getLongExtra("receipt_id", -1L)
        if (id > 0) {
            val e = ReceiptStore.get(this, id)
            resultBox.removeAllViews()
            if (e == null) resultBox.addView(Ui.caption(this, S.t("hist_gone")))
            else {
                if (e.url.isNotEmpty()) linkInput.setText(e.url)
                resultBox.addView(Ui.caption(this, S.f("rc_saved_at", CallHistory.timeShort(e.time), ReceiptStore.sourceText(e.source))).apply {
                    setPadding(Ui.dp(this@ReceiptCheckActivity, 4), Ui.dp(this@ReceiptCheckActivity, 8), 0, 0)
                })
                showResult(e.result(), url = e.url.isNotEmpty())
            }
            return
        }
        val text = i.getStringExtra("text") ?: i.getStringExtra(Intent.EXTRA_TEXT)
        if (!text.isNullOrBlank() && KaspiLink.extract(text) != null) {
            val src = i.getStringExtra("source") ?: if (i.action == Intent.ACTION_SEND) "share" else "manual"
            linkInput.setText(KaspiLink.extract(text) ?: text.trim())
            checkLink(text, src)
            return
        }
        val uri = sharedUri(i)
        if (uri != null) {
            val src = i.getStringExtra("source")
                ?: if (i.action == Intent.ACTION_SEND || i.action == Intent.ACTION_VIEW || i.action == Intent.ACTION_SEND_MULTIPLE) "share" else "photo"
            onFile(uri, src)
        }
    }

    @Suppress("DEPRECATION")
    private fun sharedUri(i: Intent): Uri? {
        val stream = if (Build.VERSION.SDK_INT >= 33)
            i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else
            i.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
        return stream ?: i.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri ?: i.data
    }

    /** Чтение буфера разрешено только экрану в фокусе (Android 10+), поэтому — здесь, а не в onCreate. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || clipOffered || intent?.hasExtra("text") == true || intent?.hasExtra("receipt_id") == true) return
        clipOffered = true
        val url = KaspiLink.candidate(clipText()) ?: return
        if (ReceiptStore.recent(this, url) != null) return
        clipBox.removeAllViews()
        clipBox.addView(Ui.callout(this, "info", R.drawable.ic_copy, S.f("rc_clip_offer", KaspiLink.host(url)), true) {
            clipBox.removeAllViews()
            linkInput.setText(url)
            checkLink(url, "clipboard")
        })
    }

    private fun clipText(): String = try {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
    } catch (_: Throwable) { "" }

    /** Ссылка → сервер (или вердикт по домену без сети) → результат → история. */
    fun checkLink(text: String, source: String) {
        if (text.isBlank()) { linkInput.error = S.t("rc_link_empty"); return }
        if (KaspiLink.extract(text) == null) { linkInput.error = S.t("rc_no_link"); return }
        linkInput.error = null
        Run.withStatus(resultBox, ProgressLogic.LINK, *triggers.toTypedArray(), work = { ReceiptCheck.run(this, text, source) }) { r ->
            if (isFinishing || isDestroyed) return@withStatus
            resultBox.removeAllViews()
            r.onSuccess { (j, e) ->
                if (j.has("net_error")) resultBox.addView(Ui.caption(this, S.f("net_error", j.optString("net_error"))))
                showResult(j, url = true)
                if (e != null) resultBox.addView(Ui.caption(this, S.t("rc_saved")).apply {
                    setPadding(Ui.dp(this@ReceiptCheckActivity, 4), Ui.dp(this@ReceiptCheckActivity, 6), 0, 0)
                })
            }.onFailure { err -> Run.showError(resultBox, err) { checkLink(text, source) } }
        }
    }

    private fun launchCamera() {
        val dir = File(cacheDir, "receipts").apply { mkdirs() }
        val file = File(dir, "shot_${System.currentTimeMillis()}.jpg")
        photoUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        takePicture.launch(photoUri)
    }

    /** Что подготовили в фоне: превью, QR и ответ сервера (или ошибка — тогда локальная проверка). */
    private class Outcome(val preview: Bitmap?, val qr: String?, val linkQr: Boolean, val json: JSONObject?,
                          val error: Throwable?, val bad: Boolean = false, val src: String = "photo")

    /**
     * 2.5.2: статус «Проверка запущена… → Загрузка… → Распознавание чека…» появляется сразу (и при «Поделиться»);
     * чтение файла, рендер PDF, QR и запрос — в фоне. Без QR сервер всё равно разбирает чек (жёлтый вердикт).
     */
    private fun onFile(uri: Uri, source: String) {
        chosen = uri; chosenSource = source
        Run.withStatus(resultBox, ProgressLogic.RECEIPT, *triggers.toTypedArray(), work = { prepare(uri, source) }) { r ->
            if (isFinishing || isDestroyed) return@withStatus
            val o = r.getOrElse { Outcome(null, null, false, null, it) }
            if (o.preview != null) { preview.setImageBitmap(o.preview); preview.visibility = android.view.View.VISIBLE }
            if (o.bad) { resultBox.removeAllViews(); resultBox.addView(Ui.caption(this, S.t("rc_bad_file"))); return@withStatus }
            if (o.linkQr && o.qr != null) { linkInput.setText(KaspiLink.extract(o.qr)); checkLink(o.qr, "qr"); return@withStatus }
            resultBox.removeAllViews()
            val j = o.json ?: run {
                // 2.5.6: сервер недоступен — честная ошибка и «повторить». Никакой локальной проверки чека
                // (в т.ч. по QR не с официального домена): без сервера чек проверить нельзя.
                resultBox.addView(Ui.callout(this, "yellow", R.drawable.ic_warning, S.t("rc2_srv_down"), true))
                // 2.5.7: без интернета читаем то, что можно на телефоне: ссылка из QR (не с официального домена) — проверка адреса локальными правилами
                o.qr?.takeIf { it.startsWith("http", ignoreCase = true) && o.error != null }?.let { q ->
                    resultBox.addView(Ui.caption(this, S.t("rc_offline_qr")).apply { setPadding(Ui.dp(this@ReceiptCheckActivity, 4), Ui.dp(this@ReceiptCheckActivity, 6), 0, 0) })
                    resultBox.addView(Ui.resultCard(this, LocalAnalyzer.url(q), "link"))
                }
                resultBox.addView(Ui.button(this, S.t("retry_check"), Ui.BLUE, R.drawable.ic_verified) { onFile(uri, source) })
                return@withStatus
            }
            showResult(j)
            ReceiptStore.add(this, o.src, j)?.let {
                resultBox.addView(Ui.caption(this, S.t("rc_saved")).apply { setPadding(Ui.dp(this@ReceiptCheckActivity, 4), Ui.dp(this@ReceiptCheckActivity, 6), 0, 0) })
            }
        }
    }

    /** Фоновая часть: файл → (PDF: страницы + QR) / (картинка: битмап + QR) → сервер. */
    private fun prepare(uri: Uri, source: String): Outcome {
        val bytes = ReceiptFile.readBytes(contentResolver, uri) ?: return Outcome(null, null, false, null, null, bad = true)
        val mime = ReceiptFile.mimeOf(contentResolver, uri, bytes)
        if (mime == ReceiptFile.PDF || ReceiptFile.isPdf(bytes)) {
            val pages = ReceiptFile.renderPages(this, uri)
            var qr: String? = null
            for (page in pages) {
                qr = decodeQr(page)
                if (qr != null && KaspiLink.candidate(qr) != null) break
            }
            // 2.5.6: по ссылочному пути — только ссылки на чеки и похожие на них; чужой QR уходит на сервер вместе с файлом
            val link = qr != null && KaspiLink.candidate(qr) != null
            val src = if (source in ReceiptStore.SOURCES && source != "photo") source else "pdf"
            if (link) return Outcome(pages.firstOrNull(), qr, true, null, null, src = src)
            val name = ReceiptFile.filename(contentResolver, uri, ReceiptFile.PDF)
            return try {
                Outcome(pages.firstOrNull(), qr, false, Api.checkReceipt(this, bytes, qr ?: "", name, ReceiptFile.PDF), null, src = src)
            } catch (e: Exception) { Outcome(pages.firstOrNull(), qr, false, null, e, src = src) }
        }
        val bmp = loadBitmap(uri) ?: return Outcome(null, null, false, null, null, bad = true)
        val qr = decodeQr(bmp)
        val src = if (source in ReceiptStore.SOURCES) source else "photo"
        if (qr != null && KaspiLink.candidate(qr) != null) return Outcome(bmp, qr, true, null, null, src = src)
        return try {
            Outcome(bmp, qr, false, Api.checkReceipt(this, toJpeg(bmp), qr ?: ""), null, src = src)
        } catch (e: Exception) { Outcome(bmp, qr, false, null, e, src = src) }
    }

    private fun onImage(uri: Uri, source: String = "photo") = onFile(uri, source)

    /** Для тестов и демо: картинка уже в памяти. */
    internal fun onBitmap(bmp: Bitmap) {
        preview.setImageBitmap(bmp)
        preview.visibility = android.view.View.VISIBLE
        // 2.5.6: как onFile — на сервер (ссылка на чек из QR уйдёт по ссылочному пути), без локального «нет QR».
        val dir = File(cacheDir, "receipts").apply { mkdirs() }
        val f = File(dir, "bmp_${System.currentTimeMillis()}.jpg")
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        onFile(Uri.fromFile(f), "photo")
    }

    internal fun showResult(j: JSONObject, url: Boolean = false) {
        resultBox.addView(if (url) Ui.resultCard(this, j, "receipt") else Ui.resultCard(this, j, "receipt", Ui.receiptFileTitle(j)))
        val fieldsObj = j.optJSONObject("fields")
        // 2.5.2: чек без QR — честный жёлтый заголовок «Чек без QR: проверьте поступление в приложении банка»
        if (!url && j.optBoolean("no_qr") && j.optString("level") != "red")
            resultBox.addView(Ui.callout(this, "yellow", R.drawable.ic_receipt,
                S.t(if (j.optBoolean("clean_noqr")) "rfile_noqr_hint" else "rc_noqr_title"), true))
        // 2.5.8: метка банка из ответа сервера (Kaspi / Halyk — частичный разбор); нет поля или неизвестный банк — без метки
        if (!url) when (ReceiptBank.of(j)) {
            "halyk" -> resultBox.addView(Ui.callout(this, "yellow", R.drawable.ic_receipt, S.t("rc_bank_halyk"), true))
            "kaspi" -> resultBox.addView(Ui.caption(this, S.t("rc_bank_kaspi")).apply { setPadding(Ui.dp(this@ReceiptCheckActivity, 4), Ui.dp(this@ReceiptCheckActivity, 6), 0, 0) })
        }
        val hasFields = fieldsObj != null && listOf("amount_raw", "date_raw", "receipt_number", "recipient", "merchant", "sender")
            .any { k -> fieldsObj.optString(k).isNotEmpty() && fieldsObj.optString(k) != "null" }
        if (url || hasFields) fieldsCard(j)
        // Для ссылок причины (вместе с оговоркой) уже в карточке результата — не повторяем их ниже.
        val findings = if (url) null else j.optJSONArray("findings")
        if (findings != null && findings.length() > 0) {
            resultBox.addView(Ui.label(this, S.t(if (url) "rc_findings" else "receipt_fields")))
            val card = Ui.card(this, Ui.SURFACE)
            for (i in 0 until findings.length()) {
                val f = findings.optJSONObject(i) ?: continue
                val st = f.optString("status")
                val color = Ui.levelColor(st)
                card.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, Ui.dp(this@ReceiptCheckActivity, 4), 0, Ui.dp(this@ReceiptCheckActivity, 4))
                    addView(android.view.View(this@ReceiptCheckActivity).apply {
                        background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(color) }
                        layoutParams = LinearLayout.LayoutParams(Ui.dp(this@ReceiptCheckActivity, 8), Ui.dp(this@ReceiptCheckActivity, 8)).apply {
                            topMargin = Ui.dp(this@ReceiptCheckActivity, 7); rightMargin = Ui.dp(this@ReceiptCheckActivity, 10)
                        }
                    })
                    addView(Ui.body(this@ReceiptCheckActivity, f.optString("text")).apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
                })
            }
            resultBox.addView(card)
        }
        val official = j.optString("official_url")
        // 2.5.8: официальная ссылка — Kaspi или Halyk/Homebank (как на сервере); прочие адреса кнопку не получают
        if (official.isNotEmpty() && official != "null" && ReceiptBank.isOfficialUrl(official)) {
            resultBox.addView(Ui.button(this, S.t("receipt_open"), Ui.BLUE, R.drawable.ic_link) {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(official)))
            })
        }
        if (!url) resultBox.addView(Ui.callout(this, "yellow", R.drawable.ic_receipt, j.optString("disclaimer").ifEmpty { S.t("receipt_intro") }, true))
    }

    /** «Данные чека»: только то, что реально прочитано со страницы банка. Ничего не прочитано — так и пишем. */
    private fun fieldsCard(j: JSONObject) {
        val f = j.optJSONObject("fields") ?: JSONObject()
        val rows = listOf("amount_raw" to "rc_f_amount", "date_raw" to "rc_f_date", "receipt_number" to "rc_f_number",
            "recipient" to "rc_f_recipient", "merchant" to "rc_f_merchant", "shop_name" to "rc_f_shop",
            "seller_bin" to "rc_f_bin", "buyer" to "rc_f_buyer", "sender" to "rc_f_sender", "payment_method" to "rc_f_paid")
            .mapNotNull { (k, label) -> f.optString(k).takeIf { it.isNotEmpty() && it != "null" }?.let { S.t(label) to it } }
        val host = j.optString("host").takeIf { it.isNotEmpty() && it != "null" }
        resultBox.addView(Ui.label(this, S.t("rc_data")))
        val card = Ui.card(this, Ui.SURFACE)
        fun line(k: String, v: String, bold: Boolean = true) = card.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, Ui.dp(this@ReceiptCheckActivity, 3), 0, Ui.dp(this@ReceiptCheckActivity, 3))
            addView(Ui.caption(this@ReceiptCheckActivity, k).apply { layoutParams = LinearLayout.LayoutParams(Ui.dp(this@ReceiptCheckActivity, 116), -2) })
            addView(Ui.text(this@ReceiptCheckActivity, v, 15f, bold).apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        })
        if (host != null) line(S.t("rc_f_site"), host)
        rows.forEach { (k, v) -> line(k, v) }
        // 2.5.2: позиции бумажного чека (без QR)
        f.optJSONArray("items")?.takeIf { it.length() > 0 }?.let { items ->
            val names = (0 until minOf(items.length(), 6)).mapNotNull { items.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotEmpty() } }
            line(S.t("rc_f_items"), names.joinToString(", ") + if (items.length() > 6) "…" else "", false)
        }
        if (rows.isEmpty()) card.addView(Ui.caption(this, S.t(if (j.optString("verdict") == "lookalike") "rc_f_none_fake" else "rc_f_none")).apply {
            setPadding(0, Ui.dp(this@ReceiptCheckActivity, 4), 0, 0)
        })
        resultBox.addView(card)
    }

    private fun loadBitmap(uri: Uri): Bitmap? = try {
        val raw = if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            @Suppress("DEPRECATION")
            MediaStore.Images.Media.getBitmap(contentResolver, uri)
        }
        scale(raw, 1600)
    } catch (e: Exception) {
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }?.let { scale(it, 1600) }
    }

    private fun scale(src: Bitmap, max: Int): Bitmap {
        val w = src.width; val h = src.height
        val m = maxOf(w, h)
        if (m <= max) return src
        val k = max.toFloat() / m
        return Bitmap.createScaledBitmap(src, (w * k).toInt(), (h * k).toInt(), true)
    }

    private fun toJpeg(bmp: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        return out.toByteArray()
    }

    internal fun decodeQr(bmp: Bitmap): String? = try {
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        val source = RGBLuminanceSource(bmp.width, bmp.height, px)
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        val hints = mapOf(
            com.google.zxing.DecodeHintType.TRY_HARDER to true,
            com.google.zxing.DecodeHintType.POSSIBLE_FORMATS to listOf(com.google.zxing.BarcodeFormat.QR_CODE),
        )
        MultiFormatReader().decode(bitmap, hints).text?.trim()
    } catch (_: Exception) { null }
}
