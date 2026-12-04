package kz.shield.app

import android.telecom.Call
import android.telecom.CallScreeningService
import android.os.Build

/**
 * Фильтр входящих звонков (роль ROLE_CALL_SCREENING).
 * Система вызывает onScreenCall для номеров НЕ из контактов и ждёт ответ около 5 секунд.
 *
 * Ответ системе даём сразу: автосброс только по локальному чёрному списку.
 * Классификатор номера и (если оценка неясная) Getcontact /check-number идут в фоне
 * и обновляют heads-up уведомление, не блокируя onScreenCall.
 */
class ShieldScreeningService : CallScreeningService() {

    companion object {
        /** Сброс звонка: ТОЛЬКО номера, которые пользователь сам заблокировал (кнопка «Заблокировать» / чёрный список).
         *  «Проверенный» не сбрасывается НИКОГДА. База жалоб, снимок и ответ сервера звонок не отклоняют — только метка.
         *  2.5.8: флаг autoBlock больше не влияет (параметр оставлен для совместимости вызовов). */
        @Suppress("UNUSED_PARAMETER")
        fun shouldBlock(v: NumberCheck.Verdict, autoBlock: Boolean): Boolean =
            v.level == "red" && !v.trusted && v.blacklisted

        /** Направление из Call.Details (API 29+). Исходящие в эту службу почти не приходят. */
        fun directionOf(details: Call.Details): String {
            if (Build.VERSION.SDK_INT < 29) return "in"
            return when (details.callDirection) {
                Call.Details.DIRECTION_INCOMING -> "in"
                Call.Details.DIRECTION_OUTGOING -> "out"
                else -> "unknown"
            }
        }
    }

    override fun onScreenCall(details: Call.Details) {
        val responded = java.util.concurrent.atomic.AtomicBoolean(false)
        fun respond(r: CallResponse) {
            if (responded.compareAndSet(false, true)) {
                try { respondToCall(details, r) } catch (_: Throwable) { }
            }
        }
        try {
            val incoming = Build.VERSION.SDK_INT < 29 || details.callDirection == Call.Details.DIRECTION_INCOMING
            if (!incoming) { respond(CallResponse.Builder().build()); return }
            val number = details.handle?.schemeSpecificPart ?: ""
            val hid = CallHistory.begin(this, number, if (number.isEmpty()) "hidden" else "call")
            val direction = directionOf(details)
            CallHistory.setDirection(this, hid, direction)
            // Локальное решение (метки) — синхронно и сразу; сеть не ждём.
            val local = NumberCheck.localOnly(this, number)
            val block = local != null && shouldBlock(local, Prefs.autoBlock(this)) // чёрный список важнее контакта
            val resp = CallResponse.Builder()
            if (block) resp.setDisallowCall(true).setRejectCall(true).setSkipCallLog(false).setSkipNotification(false)
            respond(resp.build())
            Thread {
                try {
                    IncomingCallGuard.start(this, number, hid, direction)
                } catch (t: Throwable) {
                    try { CallHistory.mark(this, hid, t) } catch (_: Throwable) { }
                }
            }.apply { name = "shield-screen" }.start()
        } catch (t: Throwable) {
            respond(CallResponse.Builder().build())
            try { CallHistory.handled(this, "onScreenCall", t) } catch (_: Throwable) { }
        }
    }

    /**
     * Синхронный путь для тестов: тот же ответ системе и тот же Guard, сеть не откладывается.
     * Прод вызывает Guard в фоне из onScreenCall, чтобы уложиться в лимит ~5 с.
     */
    internal fun process(number: String, hid: Long, respond: (CallResponse) -> Unit) {
        val local = NumberCheck.localOnly(this, number)
        val block = local != null && shouldBlock(local, Prefs.autoBlock(this))
        val resp = CallResponse.Builder()
        if (block) resp.setDisallowCall(true).setRejectCall(true).setSkipCallLog(false).setSkipNotification(false)
        respond(resp.build())
        val prev = IncomingCallGuard.async
        IncomingCallGuard.async = false
        try {
            IncomingCallGuard.start(this, number, hid, "in")
        } finally {
            IncomingCallGuard.async = prev
        }
    }

}
