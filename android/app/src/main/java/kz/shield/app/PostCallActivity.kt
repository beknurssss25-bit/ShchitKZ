package kz.shield.app

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Диалог после звонка: «Добавить этот номер в чёрный список?» — Да / Нет. */
class PostCallActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT < 27) {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        NotificationManagerCompat.from(this).cancel(Notifier.ID_POSTCALL)
        val number = intent.getStringExtra("number") ?: Prefs.lastNumber(this)
        if (number.isEmpty() || Labels.get(this, number) != Label.NONE) { finish(); return }
        confirm(this, number, onDismiss = { finish() }) {}
    }

    companion object {
        fun confirm(a: Activity, number: String, onDismiss: () -> Unit = {}, done: () -> Unit) {
            MaterialAlertDialogBuilder(a)
                .setTitle(S.t("bl_question"))
                .setMessage(number + "\n\n" + S.t("advice_short"))
                .setPositiveButton(S.t("bl_yes")) { _, _ ->
                    Labels.set(a, number, Label.SCAM) // тот же чёрный список, без дублей; снимает «Проверенный»
                    if (Prefs.serverUrl(a).isEmpty()) {
                        Toast.makeText(a.applicationContext, S.t("bl_added"), Toast.LENGTH_LONG).show()
                        done(); onDismiss()
                    } else {
                        Ui.bg({ Api.report(a, number) }) { r ->
                            val msg = if (r.isSuccess) S.t("bl_added")
                            else S.t("bl_added").substringBefore(" и ") + " (" + S.f("net_error", "—").substringBefore(".") + ")"
                            Toast.makeText(a.applicationContext, msg, Toast.LENGTH_LONG).show()
                            done(); onDismiss()
                        }
                    }
                }
                .setNeutralButton(S.t("lbl_trusted")) { _, _ ->
                    Labels.set(a, number, Label.TRUSTED)
                    Toast.makeText(a.applicationContext, S.t("lbl_set_trusted"), Toast.LENGTH_SHORT).show()
                    done(); onDismiss()
                }
                .setNegativeButton(S.t("bl_no")) { _, _ -> onDismiss() }
                .setOnCancelListener { onDismiss() }
                .show()
        }
    }
}
