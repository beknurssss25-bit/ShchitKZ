package kz.shield.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

object Notifier {
    const val CH_ALERT = "alerts"
    const val CH_MONITOR = "monitor"
    const val ID_ALERT = 1001
    const val ID_MONITOR = 1002
    const val ID_POSTCALL = 1003
    const val ID_RECEIPT = 1004
    val VIBRATION = longArrayOf(0, 400, 200, 400, 200, 800)

    fun createChannels(c: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_ALERT, "Предупреждения о мошенниках", NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true); vibrationPattern = VIBRATION
        })
        nm.createNotificationChannel(NotificationChannel(CH_MONITOR, "Проверка звонка", NotificationManager.IMPORTANCE_LOW))
    }

    fun alertIntent(c: Context, number: String, level: String, reasons: ArrayList<String>, relative: Boolean = false): Intent =
        Intent(c, AlertActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("number", number); putExtra("level", level)
            putStringArrayListExtra("reasons", reasons); putExtra("relative", relative)
        }

    /** Уведомление о входящем звонке. Для жёлтого/красного — full-screen intent (экран поверх всего). */
    fun callAlert(c: Context, number: String, level: String, reasons: ArrayList<String>) {
        val pi = PendingIntent.getActivity(c, 1, alertIntent(c, number, level, reasons),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val title = S.t("lvl_$level")
        val b = NotificationCompat.Builder(c, CH_ALERT)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle("$title — ${number.ifEmpty { S.t("number_unknown") }}")
            .setContentText(reasons.firstOrNull() ?: S.t("speaker_tip"))
            .setStyle(NotificationCompat.BigTextStyle().bigText((reasons + S.t("advice_short")).joinToString("\n")))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setColor(Ui.levelColor(level))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setTimeoutAfter(10 * 60 * 1000)
            .addAction(0, S.t("check_call"), pi)
        // Кнопки меток прямо в уведомлении: на Android 14 полноэкранное окно может не показаться, а метка нужна сразу.
        // 2.5.8: метка «Мошенник» / «Проверенный» / «Неизвестный номер» и кнопка «Заблокировать» (номер — в чёрный список приложения;
        // сбрасываются только такие номера и только при следующих звонках)
        b.setSubText(callTag(c, number, level))
        if (number.isNotEmpty() && Labels.get(c, number) == Label.NONE) {
            b.addAction(0, S.t("block_btn"), labelPi(c, number, Label.SCAM))
            b.addAction(0, S.t("lbl_trusted"), labelPi(c, number, Label.TRUSTED))
        }
        if (level == "red" || level == "yellow") b.setFullScreenIntent(pi, true).setVibrate(VIBRATION)
        notify(c, ID_ALERT, b)
    }

    /**
     * Нейтральное heads-up «Проверка номера…» (тот же ID_ALERT).
     * Индикатор прогресса неопределённый, секундомер от момента начала проверки.
     * Без полноэкранного окна и без вибрации: это не вердикт.
     */
    fun callChecking(c: Context, number: String, startMs: Long) {
        val reasons = arrayListOf(S.t("num_checking_sub"))
        val pi = PendingIntent.getActivity(
            c, 1,
            alertIntent(c, number, "checking", reasons)
                .putExtra("checking", true)
                .putExtra("checkStart", startMs)
                .putExtra("geo", NumberPrefix.line(number)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val shown = number.ifEmpty { S.t("number_unknown") }
        val geo = NumberPrefix.line(number)
        val sub = listOf(S.t("num_checking_sub"), geo).filter { it.isNotBlank() }.joinToString(" | ")
        val b = NotificationCompat.Builder(c, CH_ALERT)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(S.t("num_checking") + " — " + shown)
            .setContentText(sub)
            .setStyle(NotificationCompat.BigTextStyle().bigText(sub))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setColor(Ui.levelColor("checking"))
            .setContentIntent(pi)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(0, 0, true)
            .setUsesChronometer(true)
            .setWhen(startMs)
            .setShowWhen(true)
            .setTimeoutAfter(10 * 60 * 1000)
            .addAction(0, S.t("check_call"), pi)
        notify(c, ID_ALERT, b)
    }

    /** Итог проверки: тот же ID_ALERT, секундомер и прогресс выключаются. */
    fun callResult(c: Context, number: String, view: NumberCheckUi.Presentation, repeatMark: Boolean = false) {
        val reasons = ArrayList(view.reasons)
        val geo = NumberPrefix.line(number)
        if (geo.isNotEmpty() && geo !in reasons) reasons.add(0, geo)
        if (repeatMark) reasons.add(0, RepeatScam.badge())
        val pi = PendingIntent.getActivity(
            c, 1,
            alertIntent(c, number, view.level, reasons)
                .putExtra("checking", false)
                .putExtra("checkStart", view.checkStartMs)
                .putExtra("status", view.title)
                .putExtra("repeatMark", repeatMark)
                .putExtra("savedContact", view.savedContact)
                .putExtra("contactName", view.contactName ?: ""),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val shown = number.ifEmpty { S.t("number_unknown") }
        val title = (if (repeatMark) RepeatScam.badge() else view.title) + " — " + shown
        val first = reasons.firstOrNull() ?: view.subtitle
        val body = (listOf(view.title) + reasons + listOf(view.subtitle)).filter { it.isNotBlank() }.distinct().joinToString(" | ")
        val b = NotificationCompat.Builder(c, CH_ALERT)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(title)
            .setContentText(first)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(if (view.fullScreen) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setColor(Ui.levelColor(view.level))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setOngoing(false)
            .setProgress(0, 0, false)
            .setUsesChronometer(false)
            .setShowWhen(false)
            .setTimeoutAfter(10 * 60 * 1000)
            .addAction(0, S.t("check_call"), pi)
        // 2.5.8: метка «Мошенник» / «Проверенный» / «Неизвестный номер» и кнопка «Заблокировать» (номер — в чёрный список приложения;
        // сбрасываются только такие номера и только при следующих звонках)
        b.setSubText(callTag(c, number, view.level))
        if (number.isNotEmpty() && Labels.get(c, number) == Label.NONE) {
            b.addAction(0, S.t("block_btn"), labelPi(c, number, Label.SCAM))
            b.addAction(0, S.t("lbl_trusted"), labelPi(c, number, Label.TRUSTED))
        }
        if (view.fullScreen) b.setFullScreenIntent(pi, true)
        notify(c, ID_ALERT, b)
    }

    /** Совместимость: итог в старом вызове. */
    fun callEstimate(c: Context, number: String, level: String, reasons: ArrayList<String>, title: String, fullScreen: Boolean) {
        callResult(c, number, NumberCheckUi.Presentation(
            phase = if (level == "unknown") NumberCheckUi.Phase.FAILED else NumberCheckUi.Phase.RESULT,
            title = title, subtitle = "", reasons = reasons, level = level, fullScreen = fullScreen, vibrate = fullScreen,
        ))
    }

    /** 2.5.8: короткая метка номера для уведомления о звонке. */
    fun callTag(c: Context, number: String, level: String): String = when {
        number.isNotEmpty() && Labels.get(c, number) == Label.SCAM -> S.t("lbl_scam")
        number.isNotEmpty() && Labels.get(c, number) == Label.TRUSTED -> S.t("lbl_trusted")
        level == "red" -> S.t("lbl_scam")
        level == "green" || level == "saved" || level == "contact" -> S.t("lbl_trusted")
        else -> S.t("call_tag_unknown")
    }

    /** PendingIntent на LabelActionReceiver. Уникальный data-Uri, чтобы два действия не затирали друг друга. */
    fun labelPi(c: Context, number: String, label: Label): PendingIntent {
        val i = Intent(c, LabelActionReceiver::class.java)
            .setData(android.net.Uri.parse("shield://label/${label.name}/${android.net.Uri.encode(number)}"))
            .putExtra("number", number).putExtra("label", label.name)
        return PendingIntent.getBroadcast(c, label.ordinal, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    fun blocked(c: Context, number: String) {
        val b = NotificationCompat.Builder(c, CH_ALERT)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(S.f("blocked_notif", number))
            .setContentText(S.t("advice_short"))
            .setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true)
        notify(c, ID_ALERT, b)
    }

    fun postCall(c: Context, number: String) {
        val i = Intent(c, PostCallActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); putExtra("number", number)
        }
        val pi = PendingIntent.getActivity(c, 3, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val b = NotificationCompat.Builder(c, CH_ALERT)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(S.t("post_call_notif"))
            .setContentText(number)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi).setFullScreenIntent(pi, true).setAutoCancel(true)
        notify(c, ID_POSTCALL, b)
    }

    /** Итог проверки ссылки на чек (из СМС/уведомления). Нажатие — тот же результат на экране «Проверить чек». */
    fun receipt(c: Context, e: ReceiptStore.Entry) {
        val i = Intent(c, ReceiptCheckActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("receipt_id", e.id)
        }
        val pi = PendingIntent.getActivity(c, (e.id % 100_000).toInt() + 10, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val body = e.result().optJSONArray("reasons")?.optString(0).orEmpty()
        val b = NotificationCompat.Builder(c, CH_ALERT)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(S.t("rn_${e.level}").let { if (it == "rn_${e.level}") S.t("rn_yellow") else it })
            .setContentText(ReceiptStore.title(e))
            .setStyle(NotificationCompat.BigTextStyle().bigText(listOf(ReceiptStore.title(e), body).filter { it.isNotEmpty() }.joinToString("\n")))
            .setPriority(if (e.level == "red") NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_DEFAULT)
            .setColor(Ui.levelColor(e.level))
            .setContentIntent(pi).setAutoCancel(true)
        if (e.level == "red") b.setVibrate(VIBRATION)
        notify(c, ID_RECEIPT, b)
    }

    @Suppress("MissingPermission")
    fun notify(c: Context, id: Int, b: NotificationCompat.Builder) {
        try {
            if (NotificationManagerCompat.from(c).areNotificationsEnabled()) NotificationManagerCompat.from(c).notify(id, b.build())
        } catch (t: Throwable) {
            try { CallHistory.handled(c, "notify", t) } catch (_: Throwable) { }
        }
    }

    fun vibrate(c: Context, strong: Boolean) {
        try {
            val v: Vibrator? = if (Build.VERSION.SDK_INT >= 31) c.getSystemService(VibratorManager::class.java)?.defaultVibrator
            else @Suppress("DEPRECATION") (c.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)
            val pattern = if (strong) VIBRATION else longArrayOf(0, 300, 200, 300)
            v?.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } catch (_: Throwable) { /* нет вибромотора/разрешения — не страшно */ }
    }
}
