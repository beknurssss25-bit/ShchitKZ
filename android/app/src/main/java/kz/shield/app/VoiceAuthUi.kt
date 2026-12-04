package kz.shield.app

import android.app.Activity
import android.widget.LinearLayout
import org.json.JSONObject

/**
 * 2.5.2: карточка «Голос: настоящий или ИИ?» для голосовых и видео.
 * Сервер (/check-voice-note, /check-media для видео) отдаёт voice_auth:
 *   {label: real|ai|unsure|na, label_ru, label_kk, ai_percent, language, disclaimer_ru, disclaimer_kk}.
 * Старые серверы без voice_auth: метка выводится из voice_fake_score (как в 2.5.1, но с «не уверено»).
 */
object VoiceAuthUi {
    data class View(val label: String, val title: String, val percent: Int?, val level: String, val disclaimer: String)

    fun parse(j: JSONObject): View? {
        val kk = S.lang == "kk"
        val va = j.optJSONObject("voice_auth")
        if (va != null) {
            val label = va.optString("label", "na")
            val pct = if (va.isNull("ai_percent")) null else va.optInt("ai_percent", -1).takeIf { it >= 0 }
            val title = va.optString(if (kk) "label_kk" else "label_ru").takeIf { it.isNotEmpty() && it != "null" } ?: titleFor(label)
            val disc = va.optString(if (kk) "disclaimer_kk" else "disclaimer_ru").takeIf { it.isNotEmpty() && it != "null" } ?: S.t("va_disclaimer")
            return View(label, title, pct, levelFor(label), disc)
        }
        if (!j.has("voice_fake_score")) return null
        val vf = if (j.isNull("voice_fake_score")) -1 else j.optInt("voice_fake_score", -1)
        if (vf < 0) return View("na", S.t("va_na"), null, "unknown", S.t("va_disclaimer"))
        val label = if (vf >= 80) "ai" else if (vf <= 30) "real" else "unsure"
        return View(label, titleFor(label), vf, levelFor(label), S.t("va_disclaimer"))
    }

    fun titleFor(label: String) = S.t(when (label) { "real" -> "va_real"; "ai" -> "va_ai"; "unsure" -> "va_unsure"; else -> "va_na" })
    fun levelFor(label: String) = when (label) { "real" -> "green"; "ai" -> "red"; "unsure" -> "yellow"; else -> "unknown" }

    fun addCard(a: Activity, box: LinearLayout, j: JSONObject) {
        val v = parse(j) ?: return
        box.addView(Ui.label(a, S.t("va_title")))
        val card = Ui.card(a, when (v.level) { "red" -> Ui.RED; "yellow" -> Ui.YELLOW; "green" -> Ui.GREEN; else -> Ui.SURFACE })
        card.addView(Ui.text(a, v.title, 17f, true, if (v.level == "unknown") Ui.INK else Ui.levelColor(v.level)))
        if (v.percent != null) {
            card.addView(Ui.text(a, S.f("va_pct", v.percent), 15f, false, Ui.INK).apply { setPadding(0, Ui.dp(a, 4), 0, 0) })
            card.addView(Ui.riskBar(a, v.percent, Ui.levelColor(if (v.level == "unknown") "yellow" else v.level), Ui.STROKE))
        }
        card.addView(Ui.caption(a, v.disclaimer).apply { setPadding(0, Ui.dp(a, 6), 0, 0) })
        card.contentDescription = v.title + (v.percent?.let { ", " + S.f("va_pct", it) } ?: "")
        box.addView(card)
    }
}
