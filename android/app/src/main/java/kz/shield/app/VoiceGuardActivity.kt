package kz.shield.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * 2.5.0 «Голос во время звонка»: согласие, запуск/остановка и живая метка.
 * Метка: «Голос: похож на настоящий» / «Не уверено» / «Возможно ИИ-голос» — по нескольким кускам, вероятностная.
 * Пока настоящей оценки нет — только нейтральное «Защита звонка активна»: никаких «недоступно», предложений
 * загрузить голосовое или записать 10 секунд (тихая повторная попытка идёт сама). Вибрации и звука нет.
 */
class VoiceGuardActivity : AppCompatActivity() {
    private lateinit var col: LinearLayout
    private var startNote: String? = null
    private val listener: (VoiceGuardBus.State) -> Unit = { render() }
    private val perm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        col = Ui.page(this, S.t("vg_title"))
        VoiceGuardBus.add(listener)
        render()
    }

    override fun onResume() { super.onResume(); render() }
    override fun onDestroy() { VoiceGuardBus.remove(listener); super.onDestroy() }

    private fun micOk() = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun render() {
        col.removeAllViews()
        col.addView(Ui.callout(this, "info", R.drawable.ic_mic, S.t("vg_intro"), false))
        val on = Prefs.voiceGuard(this)
        val running = VoipVoiceGuardService.running.get()
        if (!on) {
            col.addView(Ui.callout(this, "yellow", R.drawable.ic_warning, S.t("vg_consent"), false))
            col.addView(Ui.button(this, S.t("vg_agree"), Ui.BLUE, R.drawable.ic_check_circle) { Prefs.setVoiceGuard(this, true); render() })
        } else {
            if (running) col.addView(statusCard(VoiceGuardBus.state))
            else col.addView(Ui.callout(this, "info", R.drawable.ic_mic, S.t("vg_off"), true))
            col.addView(Ui.caption(this, S.t("vg_disclaimer")).apply { setPadding(Ui.dp(this@VoiceGuardActivity, 4), 0, 0, 0) })
            if (running) {
                col.addView(Ui.button(this, S.t("vg_stop"), Ui.GREY, R.drawable.ic_stop) { VoipVoiceGuardService.stop(this) })
            } else {
                col.addView(Ui.button(this, S.t("vg_start"), Ui.BLUE, R.drawable.ic_shield) { startGuard() })
                col.addView(Ui.caption(this, S.t("vg_start_hint")).apply { setPadding(Ui.dp(this@VoiceGuardActivity, 4), 0, 0, 0) })
                startNote?.let { col.addView(Ui.callout(this, "yellow", R.drawable.ic_warning, it, false)) }
            }
            col.addView(Ui.button(this, S.t("vg_off_btn"), Ui.GREY, R.drawable.ic_close) {
                VoipVoiceGuardService.stop(this); Prefs.setVoiceGuard(this, false); render()
            })
        }
        col.addView(Ui.caption(this, S.t("vg_limits")).apply { setPadding(Ui.dp(this@VoiceGuardActivity, 4), Ui.dp(this@VoiceGuardActivity, 8), 0, 0) })
    }

    private fun statusCard(st: VoiceGuardBus.State): LinearLayout {
        val (kind, icon) = if (VoiceGuardUi.hasRealScore(st)) when (st.level) {
            VoiceGuardLogic.Level.REAL -> "green" to R.drawable.ic_check_circle
            VoiceGuardLogic.Level.AI -> "red" to R.drawable.ic_error
            else -> "info" to R.drawable.ic_mic
        } else "info" to R.drawable.ic_shield
        val text = VoiceGuardUi.statusText(st) + if (kind == "red") "\n" + S.t("vg_ai_warn") else ""
        return Ui.callout(this, kind, icon, text, true)
    }

    private fun startGuard() {
        if (!micOk()) { perm.launch(Manifest.permission.RECORD_AUDIO); return }
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            perm.launch(Manifest.permission.POST_NOTIFICATIONS)  // уведомление нужно: оно обязательно для сервиса и несёт предупреждение
            return
        }
        startNote = null
        if (!VoipVoiceGuardService.start(this)) startNote = S.t("vg_start_fail")
        render()
    }
}
