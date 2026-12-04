package kz.shield.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager

/** Резерв к TelephonyCallback / PhoneStateListener: конец звонка по системной рассылке PHONE_STATE. */
class PhoneStateReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        try {
            if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED &&
                intent.action != "android.intent.action.PHONE_STATE") return
            when (intent.getStringExtra(TelephonyManager.EXTRA_STATE)) {
                // Системный сигнал «звонит»: так в истории видно звонок, даже если проверка не запускалась.
                TelephonyManager.EXTRA_STATE_RINGING -> {
                    val n = intent.getStringExtra("incoming_number") ?: ""
                    CallHistory.onRinging(c, n)
                    // Запасной путь, если CallScreeningService не сработал: классификатор на гудке.
                    try { IncomingCallGuard.start(c, n) } catch (_: Throwable) { }
                }
                TelephonyManager.EXTRA_STATE_IDLE -> PostCallPrompt.onCallEnded(c)
            }
        } catch (t: Throwable) {
            try { CallHistory.handled(c, "PhoneStateReceiver", t) } catch (_: Throwable) { }
        }
    }
}

class MonitorStopReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        try { CallMonitorService.stop(c) } catch (_: Throwable) { }
    }
}
