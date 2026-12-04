package kz.shield.app

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

class AdviceActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = Ui.page(this, S.t("advice_title"))
        col.addView(Ui.callout(this, "red", R.drawable.ic_phone, S.t("advice_short"), true))
        // Правила: «1. текст» — по пунктам, каждый в своей строке с номером
        val items = S.t("advice_body").split("\n\n").filter { it.isNotBlank() }
        val card = Ui.card(this, Ui.SURFACE)
        items.forEachIndexed { i, raw ->
            val txt = raw.replace(Regex("^\\d+\\.\\s*"), "")
            card.addView(android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                setPadding(0, Ui.dp(this@AdviceActivity, 8), 0, Ui.dp(this@AdviceActivity, 8))
                addView(Ui.text(this@AdviceActivity, (i + 1).toString(), 14f, true, Ui.ON_PRIMARY).apply {
                    gravity = android.view.Gravity.CENTER
                    background = Ui.rounded(this@AdviceActivity, Ui.PRIMARY, 14)
                    layoutParams = android.widget.LinearLayout.LayoutParams(Ui.dp(this@AdviceActivity, 28), Ui.dp(this@AdviceActivity, 28)).apply { rightMargin = Ui.dp(this@AdviceActivity, 14) }
                })
                addView(Ui.body(this@AdviceActivity, txt).apply { layoutParams = android.widget.LinearLayout.LayoutParams(0, -2, 1f) })
            })
        }
        col.addView(card)
    }
}
