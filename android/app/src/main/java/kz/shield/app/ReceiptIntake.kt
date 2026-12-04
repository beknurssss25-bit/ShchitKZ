package kz.shield.app

/**
 * Общий конвейер для входящей ссылки на чек (из «Поделиться» и тестов):
 * только ссылки на чеки и похожие на них, без дублей за 10 минут, результат в историю.
 * Приём СМС и чтение уведомлений в v2.3.1 убраны: Play Protect блокировал установку
 * из-за RECEIVE_SMS и NotificationListenerService («доступ к данным деликатного характера»).
 */
object ReceiptIntake {
    private val inflight = HashSet<String>()

    /** Блокирующий вызов. Возвращает новую запись истории или null (не чек / дубль / ошибка). */
    fun handle(c: android.content.Context, text: String, source: String): ReceiptStore.Entry? {
        val url = KaspiLink.candidate(text) ?: return null
        synchronized(inflight) { if (!inflight.add(url)) return null }
        try {
            if (ReceiptStore.recent(c, url) != null) return null
            val (_, e) = ReceiptCheck.run(c, url, source)
            if (e != null) Notifier.receipt(c, e)
            return e
        } catch (_: Throwable) {
            return null
        } finally {
            synchronized(inflight) { inflight.remove(url) }
        }
    }
}
