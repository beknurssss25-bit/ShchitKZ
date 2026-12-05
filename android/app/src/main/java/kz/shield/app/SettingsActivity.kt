package kz.shield.app

import android.Manifest
import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.LinearLayout
import android.provider.Settings
import android.widget.CompoundButton
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.materialswitch.MaterialSwitch

class SettingsActivity : AppCompatActivity() {
    private var statusLine: android.widget.TextView? = null
    private var autoSpkSwitch: MaterialSwitch? = null
    private val micLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) {
            Prefs.setAutoSpeaker(this, false)
            autoSpkSwitch?.isChecked = false
            Toast.makeText(this, S.t("perm_mic"), Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        render()
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        statusLine?.text = S.f("auto_now", Servers.statusLine(this))
        refreshStatus()
    }

    /** Перечитать канал и обновить строку «Сейчас используется», если текущий сервер не отвечает. */
    private fun refreshStatus() {
        if (!Prefs.autoServer(this)) return
        val app = applicationContext
        Ui.bg({ Servers.revalidate(app); Servers.statusLine(app) }) { r ->
            r.onSuccess { line -> statusLine?.text = S.f("auto_now", line) }
        }
    }

    private fun render() {
        val col = Ui.page(this, S.t("settings_title"))
        col.addView(Ui.label(this, S.t("server_url")))
        val url = Ui.input(this, S.t("server_hint_short")).apply { setText(Prefs.manualServerUrl(this@SettingsActivity)) }
        col.addView(url)
        col.addView(Ui.caption(this, S.t("server_hint")))
        col.addView(Ui.button(this, S.t("save"), Ui.BLUE, R.drawable.ic_check) {
            // Сохранение не проверяет сеть — только синтаксис адреса.
            if (Prefs.setServerUrl(this, url.text.toString())) {
                url.setText(Prefs.manualServerUrl(this))
                Toast.makeText(this, S.t("saved"), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, S.t("server_invalid"), Toast.LENGTH_LONG).show()
            }
        })
        val connBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var testBtn: android.view.View? = null
        testBtn = Ui.button(this, S.t("test_conn"), Ui.GREY) {
            if (!Prefs.setServerUrl(this, url.text.toString())) {
                Toast.makeText(this, S.t("server_invalid"), Toast.LENGTH_LONG).show()
                return@button
            }
            url.setText(Prefs.manualServerUrl(this))
            if (Prefs.serverUrl(this).isEmpty() && !AutoServer.enabled(this)) {
                Toast.makeText(this, S.t("server_not_set"), Toast.LENGTH_LONG).show()
                return@button
            }
            // 2.5.2: «Подключение к серверу…» со спиннером и секундами, кнопка заблокирована
            Run.withStatus(connBox, ProgressLogic.SERVER, testBtn, work = { Api.health(this) }) { r ->
                if (isFinishing || isDestroyed) return@withStatus
                val msg = r.fold(
                    onSuccess = { S.t("conn_ok") },
                    onFailure = { e ->
                        if (e is Api.ServerNotSetException) S.t("server_not_set")
                        else S.f("conn_fail", Api.describe(e))
                    }
                )
                connBox.removeAllViews()
                connBox.addView(ConnStatus.callout(this, r))
                Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
                statusLine?.text = S.f("auto_now", Servers.statusLine(this))
            }
        }
        col.addView(testBtn)
        col.addView(connBox)

        // Автоадрес из канала (ntfy): включён по умолчанию; адрес, вписанный вручную, главнее.
        val auto = MaterialSwitch(this).apply {
            text = S.t("auto_server"); textSize = 15f; setTextColor(Ui.INK); isChecked = Prefs.autoServer(this@SettingsActivity)
            setOnCheckedChangeListener { _: CompoundButton, v: Boolean ->
                Prefs.setAutoServer(this@SettingsActivity, v)
                if (v) AutoServer.refreshAsync(this@SettingsActivity)
            }
        }
        col.addView(Ui.card(this, Ui.SURFACE).apply {
            addView(auto)
            addView(Ui.caption(this@SettingsActivity, S.t("auto_server_sub")).apply { setPadding(0, Ui.dp(this@SettingsActivity, 6), 0, 0) })
            addView(Ui.caption(this@SettingsActivity, S.f("auto_now", Servers.statusLine(this@SettingsActivity))).apply {
                setPadding(0, Ui.dp(this@SettingsActivity, 4), 0, 0)
                statusLine = this
            })
        })

        col.addView(Ui.label(this, S.t("lang_label")))
        col.addView(Ui.langSwitch(this) { code -> Prefs.setLang(this, code); render() }.apply { layoutParams = android.widget.LinearLayout.LayoutParams(-2, -2) })
        col.addView(Ui.label(this, S.t("sec_calls")))

        val sw = MaterialSwitch(this).apply {
            text = S.t("auto_block"); textSize = 15f; setTextColor(Ui.INK); isChecked = Prefs.autoBlock(this@SettingsActivity)
            setOnCheckedChangeListener { _: CompoundButton, v: Boolean -> Prefs.setAutoBlock(this@SettingsActivity, v) }
        }
        // 2.5.8: автосброс по базе спама убран — сбрасываются только номера, заблокированные пользователем
        if (false) col.addView(Ui.card(this, Ui.SURFACE).apply { addView(sw) })
        val vg = MaterialSwitch(this).apply {
            text = S.t("vg_setting"); textSize = 15f; setTextColor(Ui.INK); isChecked = Prefs.voiceGuard(this@SettingsActivity)
            setOnCheckedChangeListener { _: CompoundButton, v: Boolean ->
                Prefs.setVoiceGuard(this@SettingsActivity, v)
                if (!v) VoipVoiceGuardService.stop(this@SettingsActivity)
            }
        }
        col.addView(Ui.card(this, Ui.SURFACE).apply {
            addView(vg)
            addView(Ui.caption(this@SettingsActivity, S.t("vg_setting_sub")).apply { setPadding(0, Ui.dp(this@SettingsActivity, 6), 0, 0) })
            addView(Ui.button(this@SettingsActivity, S.t("m_vg"), Ui.GREY, R.drawable.ic_mic) { startActivity(Intent(this@SettingsActivity, VoiceGuardActivity::class.java)) })
        })

        // 2.5.11: автопроверка на громкой связи (включить/выключить позже; первый раз спрашиваем при запуске приложения)
        val asp = MaterialSwitch(this).apply {
            text = S.t("auto_spk_setting"); textSize = 15f; setTextColor(Ui.INK); isChecked = Prefs.autoSpeaker(this@SettingsActivity)
            setOnCheckedChangeListener { _: CompoundButton, v: Boolean ->
                Prefs.setAutoSpeaker(this@SettingsActivity, v)
                Prefs.setAutoSpeakerAsked(this@SettingsActivity)
                if (v && ContextCompat.checkSelfPermission(this@SettingsActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
        autoSpkSwitch = asp
        col.addView(Ui.card(this, Ui.SURFACE).apply {
            addView(asp)
            addView(Ui.caption(this@SettingsActivity, S.t("auto_spk_setting_sub")).apply { setPadding(0, Ui.dp(this@SettingsActivity, 6), 0, 0) })
        })

        if (Build.VERSION.SDK_INT >= 29) col.addView(Ui.button(this, S.t("role_btn"), Ui.BLUE, R.drawable.ic_verified) {
            try {
                val rm = getSystemService(RoleManager::class.java)
                if (rm == null) Toast.makeText(this, S.t("role_unavailable"), Toast.LENGTH_LONG).show()
                else startActivity(rm.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING))
            } catch (t: Throwable) {
                Toast.makeText(this, S.t("role_unavailable"), Toast.LENGTH_LONG).show()
            }
        })
        if (Build.VERSION.SDK_INT >= 34) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm != null && !nm.canUseFullScreenIntent()) col.addView(Ui.button(this, S.t("fsi_btn"), Ui.GREY, R.drawable.ic_warning) {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
            })
        }
        col.addView(Ui.button(this, S.t("m_setup"), Ui.GREY, R.drawable.ic_verified) { startActivity(Intent(this, PhoneSetupActivity::class.java)) })
        col.addView(Ui.button(this, S.t("bl_title"), Ui.GREY, R.drawable.ic_scam) { startActivity(Intent(this, BlacklistActivity::class.java)) })
        col.addView(Ui.label(this, S.t("privacy_title")))
        col.addView(Ui.caption(this, S.t("privacy_text")))
        col.addView(Ui.label(this, S.t("offline_matrix_title")))
        col.addView(Ui.caption(this, S.t("offline_matrix_text")))
        col.addView(Ui.label(this, S.t("ai_about_title")))
        col.addView(Ui.caption(this, S.t("ai_about_text")))
        col.addView(Ui.caption(this, S.t("app") + "  v" + BuildConfig.VERSION_NAME).apply { setPadding(Ui.dp(this@SettingsActivity, 4), Ui.dp(this@SettingsActivity, 16), 0, 0) })
    }
}
