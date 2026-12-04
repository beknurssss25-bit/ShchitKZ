package kz.shield.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * 2.4.6: пошаговая настройка телефона для Samsung (One UI, в т.ч. Galaxy S25 на Android 17) и Xiaomi (HyperOS/MIUI).
 * 2.4.9: доступ к контактам — чтобы сохранённый номер сразу показывался как «Номер сохранён».
 */
class PhoneSetupActivity : AppCompatActivity() {

    private val contactsLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        render()
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        val col = Ui.page(this, S.t("m_setup"))
        col.addView(Ui.callout(this, "info", R.drawable.ic_settings, S.t("setup_intro"), true))
        col.addView(Ui.caption(this, S.f("setup_your_phone", "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")).apply {
            setPadding(Ui.dp(this@PhoneSetupActivity, 4), 0, 0, Ui.dp(this@PhoneSetupActivity, 4))
        })
        val contactsOk = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        col.addView(Ui.callout(this, if (contactsOk) "green" else "info", R.drawable.ic_group, S.t("setup_contacts"), true))
        if (contactsOk) {
            col.addView(Ui.caption(this, S.t("setup_contacts_ok")).apply { setPadding(Ui.dp(this@PhoneSetupActivity, 4), 0, 0, Ui.dp(this@PhoneSetupActivity, 8)) })
        } else {
            col.addView(Ui.button(this, S.t("setup_contacts_btn"), Ui.BLUE, R.drawable.ic_group) {
                contactsLauncher.launch(Manifest.permission.READ_CONTACTS)
            })
        }
        val order = if (vendor() == "xiaomi") listOf("xiaomi", "samsung") else listOf("samsung", "xiaomi")
        for (v in order) {
            col.addView(Ui.label(this, S.t("setup_${v}_title")))
            val card = Ui.card(this, Ui.SURFACE)
            for (i in 1..4) card.addView(Ui.body(this, S.t("setup_${v}_$i")).apply {
                setPadding(0, Ui.dp(this@PhoneSetupActivity, 4), 0, Ui.dp(this@PhoneSetupActivity, 4))
            })
            col.addView(card)
        }
        col.addView(Ui.button(this, S.t("setup_open_default"), Ui.BLUE, R.drawable.ic_verified) {
            open(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        })
        col.addView(Ui.button(this, S.t("setup_open_battery"), Ui.GREY, R.drawable.ic_settings) {
            open(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        })
        col.addView(Ui.button(this, S.t("setup_open_app"), Ui.GREY, R.drawable.ic_settings) {
            open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        })
        col.addView(Ui.caption(this, S.t("setup_note")).apply { setPadding(Ui.dp(this@PhoneSetupActivity, 4), Ui.dp(this@PhoneSetupActivity, 8), 0, 0) })
    }

    /** Открыть экран настроек; если на прошивке его нет — общие настройки приложения. */
    private fun open(i: Intent) {
        try { startActivity(i) } catch (_: Throwable) {
            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
        }
    }

    companion object {
        fun vendor(): String {
            val m = (Build.MANUFACTURER ?: "").lowercase() + " " + (Build.BRAND ?: "").lowercase()
            return when {
                "samsung" in m -> "samsung"
                listOf("xiaomi", "redmi", "poco").any { it in m } -> "xiaomi"
                else -> "other"
            }
        }
    }
}
