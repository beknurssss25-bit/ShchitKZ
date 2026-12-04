package kz.shield.app

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat

/**
 * 2.5.0: полноэкранное красное предупреждение при уверенном вердикте «ИИ-голос» (один раз за звонок).
 * Крупно: «Возможно мошенник, бросайте трубку», мелко: вероятностная оценка. Кнопка «Понятно» закрывает.
 * Без вибрации, без звука, без автоматического сброса звонка.
 */
class VoiceWarnActivity : AppCompatActivity() {
    companion object {
        /** Уведомление с полноэкранным намерением; если право на полноэкранные окна не выдано — система покажет heads-up. Без вибрации и звука. */
        fun buildNotification(c: Context): NotificationCompat.Builder {
            val pi = PendingIntent.getActivity(c, 12, Intent(c, VoiceWarnActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return NotificationCompat.Builder(c, VoipVoiceGuardService.CH_WARN)
                .setSmallIcon(R.drawable.ic_stat_shield)
                .setContentTitle(S.t("vg_ai"))
                .setContentText(S.t("vg_ai_warn"))
                .setStyle(NotificationCompat.BigTextStyle().bigText(S.t("vg_ai_warn") + "\n" + S.t("vg_disclaimer")))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setColor(Ui.RED)
                .setSilent(true)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val red = Ui.RED
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setBackgroundColor(red)
            val p = Ui.dp(this@VoiceWarnActivity, 28); setPadding(p, p, p, p)
            layoutParams = ViewGroup.LayoutParams(-1, -1)
        }
        col.addView(TextView(this).apply {
            text = S.t("vg_ai_warn"); textSize = 34f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD); id = R.id.vg_warn_text
        })
        col.addView(TextView(this).apply {
            text = S.t("vg_disclaimer"); textSize = 13f; setTextColor(0xFFFFE5E5.toInt()); gravity = Gravity.CENTER
            setPadding(0, Ui.dp(this@VoiceWarnActivity, 24), 0, Ui.dp(this@VoiceWarnActivity, 32))
        })
        col.addView(TextView(this).apply {
            text = S.t("vg_ok"); textSize = 20f; setTextColor(red); gravity = Gravity.CENTER; id = R.id.vg_warn_ok
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            background = Ui.rounded(this@VoiceWarnActivity, Color.WHITE, 16)
            val h = Ui.dp(this@VoiceWarnActivity, 16); setPadding(h * 3, h, h * 3, h)
            isClickable = true; isFocusable = true
            setOnClickListener { dismiss() }
        })
        setContentView(col)
    }

    private fun dismiss() {
        try { getSystemService(NotificationManager::class.java)?.cancel(VoipVoiceGuardService.ID_WARN) } catch (_: Throwable) { }
        finish()
    }
}
