package kz.shield.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat

/** Кнопки «Мошенник» / «Проверенный» в уведомлении о звонке. */
class LabelActionReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        try {
            val number = intent.getStringExtra("number") ?: return
            val label = try { Label.valueOf(intent.getStringExtra("label") ?: "") } catch (_: Exception) { return }
            val n = Labels.set(c, number, label) ?: return
            if (label == Label.SCAM) {
                // Как и кнопка «Чёрный список»: номер уходит в общую базу.
                Ui.bg({ Api.report(c, n) }) { }
            }
            try { NotificationManagerCompat.from(c).cancel(Notifier.ID_ALERT) } catch (_: Throwable) { }
            Toast.makeText(c, S.t(if (label == Label.SCAM) "lbl_set_blocked" else "lbl_set_trusted"), Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            try { CallHistory.handled(c, "LabelAction", t) } catch (_: Throwable) { }
        }
    }
}
