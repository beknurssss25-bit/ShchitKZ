package kz.shield.app

import android.os.Bundle
import android.text.InputType
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class FamilyActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = Ui.page(this, S.t("family_title"))
        col.addView(Ui.body(this, S.t("family_intro")))
        val input = Ui.input(this, S.t("family_hint")).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(Prefs.familyWord(this@FamilyActivity))
        }
        col.addView(input)
        col.addView(Ui.button(this, S.t("save"), Ui.BLUE, R.drawable.ic_check) {
            Prefs.setFamilyWord(this, input.text.toString())
            Toast.makeText(this, S.t("saved"), Toast.LENGTH_SHORT).show()
        })
        col.addView(Ui.label(this, S.t("family_rules_hdr")))
        val card = Ui.card(this, Ui.SURFACE)
        card.addView(Ui.body(this, S.t("family_rules").substringAfter("\n")))
        col.addView(card)
        col.addView(Ui.callout(this, "info", R.drawable.ic_group, S.t("family_card"), true))
    }
}
