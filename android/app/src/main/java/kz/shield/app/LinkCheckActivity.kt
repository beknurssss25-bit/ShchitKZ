package kz.shield.app

import android.content.Intent
import android.os.Bundle
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import com.journeyapps.barcodescanner.ScanContract

/** Проверка ссылки: ввод вручную, «Поделиться» из любого приложения, или QR-код. */
class LinkCheckActivity : AppCompatActivity() {
    private var checkBtn: android.view.View? = null
    private lateinit var input: EditText
    private lateinit var result: LinearLayout
    private val qrLauncher = registerForActivityResult(ScanContract()) { r -> r.contents?.let { handleQr(it) } }

    companion object {
        val URL_RE = Regex("""(https?://[^\s<>"']+|(?:www\.)?[a-zA-Z0-9-]+(?:\.[a-zA-Z0-9-]+)*\.[a-zA-Z]{2,}(?:/[^\s<>"']*)?)""")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = Ui.page(this, S.t("m_link"))
        input = Ui.input(this, S.t("paste_link"))
        col.addView(input)
        checkBtn = Ui.button(this, S.t("check"), Ui.BLUE, R.drawable.ic_verified) { check(input.text.toString()) }
        col.addView(checkBtn)
        col.addView(Ui.button(this, S.t("m_qr"), Ui.GREY, R.drawable.ic_qr) { qrLauncher.launch(MainActivity.qrOptions()) })
        result = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(result)
        col.addView(Ui.callout(this, "yellow", R.drawable.ic_phone, S.t("advice_short")))

        when {
            intent?.action == Intent.ACTION_SEND -> {
                val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: ""
                // v2.3: чек Kaspi или подделка под Kaspi — на экран проверки чека, источник «Поделиться».
                if (KaspiLink.receiptLike(shared) != null) {
                    startActivity(Intent(this, ReceiptCheckActivity::class.java).putExtra("text", shared).putExtra("source", "share"))
                    finish(); return
                }
                val url = URL_RE.find(shared)?.value
                if (url != null) { input.setText(url); check(url) }
                else { startActivity(Intent(this, TextCheckActivity::class.java).putExtra("text", shared)); finish() }
            }
            intent?.hasExtra("qr") == true -> handleQr(intent.getStringExtra("qr")!!)
        }
    }

    private fun handleQr(content: String) {
        val url = URL_RE.find(content)?.value
        if (url != null) { input.setText(url); check(url) }
        else {
            result.removeAllViews()
            result.addView(Ui.body(this, S.f("qr_text", content)))
            startActivity(Intent(this, TextCheckActivity::class.java).putExtra("text", content))
        }
    }

    private fun check(url: String) {
        if (url.isBlank()) return
        // 2.5.2: «Проверка запущена… → Проверка ссылки…» + секунды, кнопка заблокирована
        Run.withStatus(result, ProgressLogic.LINK, checkBtn, work = { Api.checkUrl(this, url.trim()) }) { r ->
            if (isFinishing || isDestroyed) return@withStatus
            result.removeAllViews()
            r.onSuccess { result.addView(Ui.resultCard(this, it, "link")) }
             .onFailure {
                 result.addView(Ui.caption(this, S.f("net_error", Api.describe(it))))
                 result.addView(Ui.resultCard(this, LocalAnalyzer.url(url), "link"))
                 result.addView(Ui.button(this, S.t("retry_check"), Ui.GREY, R.drawable.ic_verified) { check(url) })
             }
        }
    }
}
