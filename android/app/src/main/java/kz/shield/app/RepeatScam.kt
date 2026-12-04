package kz.shield.app

import android.content.Context

/**
 * Визуальная пометка: номер получил итоговую метку «Мошенник» не меньше
 * [THRESHOLD] раз за последние [WINDOW_MS]. Никакой блокировки, сброса или
 * глушения звонка здесь нет — только значок на экране, в уведомлении, в истории и в карточке.
 */
object RepeatScam {
    const val THRESHOLD = 3
    const val WINDOW_MS = 24L * 60L * 60L * 1000L

    fun count(c: Context, number: String, now: Long = System.currentTimeMillis()): Int {
        val key = NumberRisk.normalize(number) ?: return 0
        return try {
            CallHistory.all(c).count { e ->
                !e.processing && e.crash.isEmpty() && e.level == "red" &&
                    now - e.time in 0..WINDOW_MS &&
                    (NumberRisk.normalize(e.number) == key)
            }
        } catch (_: Throwable) { 0 }
    }

    /**
     * @param currentIsScam текущий итог ещё может быть не записан в историю — тогда его тоже считаем.
     * @param currentId если текущая запись уже в истории, не прибавляем её второй раз.
     */
    fun marked(
        c: Context,
        number: String,
        now: Long = System.currentTimeMillis(),
        currentIsScam: Boolean = false,
        currentId: Long = -1L,
    ): Boolean {
        val n = count(c, number, now)
        val currentAlready = currentId >= 0 && CallHistory.get(c, currentId)?.let { it.level == "red" && now - it.time <= WINDOW_MS } == true
        val total = n + if (currentIsScam && !currentAlready) 1 else 0
        return total >= THRESHOLD
    }

    fun badge(): String = S.t("scam_times_badge")
}
