package kz.shield.app

import android.os.Bundle
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity

/** Проверка текста СМС/сообщения тем же анализатором стоп-фраз и контекста, что и для звонков. */
class TextCheckActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = Ui.page(this, S.t("m_text"))
        val input = Ui.input(this, S.t("paste_text"), multiline = true)
        col.addView(input)
        val result = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var btn: android.view.View? = null
        fun check() {
            val t = input.text.toString()
            if (t.isBlank()) return
            // 2.5.2: «Проверка запущена… → Проверка текста…» + секунды; кнопка заблокирована на время проверки
            Run.withStatus(result, ProgressLogic.TEXT, btn, work = { Api.checkText(this, t) }) { r ->
                if (isFinishing || isDestroyed) return@withStatus
                result.removeAllViews()
                val j = r.getOrElse {
                    result.addView(Ui.caption(this, S.f("net_error", Api.describe(it))))
                    result.addView(Ui.button(this, S.t("retry_check"), Ui.GREY, R.drawable.ic_verified) { check() })
                    LocalAnalyzer.text(t)
                }
                result.addView(Ui.resultCard(this, j, "text"))
                if (j.optBoolean("relative_claim")) {
                    result.addView(Ui.callout(this, "info", R.drawable.ic_group, S.t("family_card"), true))
                }
                // ссылки внутри сообщения — подсказка проверить
                LinkCheckActivity.URL_RE.find(t)?.value?.let { u ->
                    result.addView(Ui.button(this, S.t("m_link") + ": " + u.take(40), Ui.GREY, R.drawable.ic_link) {
                        startActivity(android.content.Intent(this, LinkCheckActivity::class.java).putExtra("qr", u))
                    })
                }
            }
        }
        btn = Ui.button(this, S.t("check"), Ui.BLUE, R.drawable.ic_verified) { check() }
        col.addView(btn)
        col.addView(result)
        intent.getStringExtra("text")?.let { input.setText(it); check() }
    }
}
