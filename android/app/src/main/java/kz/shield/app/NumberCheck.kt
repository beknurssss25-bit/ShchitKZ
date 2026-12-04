package kz.shield.app

import android.content.Context

/**
 * Проверка номера: СНАЧАЛА локальные метки (чёрный/белый список), без обращения к серверу.
 * Сервер вызывается только если номера нет в списке (и номер не пустой).
 */
object NumberCheck {
    /**
     * @param source кто принял решение: blacklist / whitelist / server / hidden / ai
     * @param serverStatus ok / skipped / timeout / not_set / http:530 / ... (см. Api.statusCode)
     * @param trusted номер помечен «Проверенный»: показывается зелёным, сервер не спрашивали, не сбрасывается
     */
    data class Verdict(
        val level: String, val reasons: ArrayList<String>, val blacklisted: Boolean,
        val trusted: Boolean = false, val source: String = "server", val serverStatus: String = "ok",
    )

    /**
     * @param remote вызывается ТОЛЬКО если локальная проверка не дала ответа.
     *   Передавайте сюда запрос к серверу; в тестах — заглушку, чтобы убедиться, что она не вызвана.
     */
    fun evaluate(c: Context, number: String, remote: () -> Verdict): Verdict {
        localOnly(c, number)?.let { return it }
        return remote()
    }

    /**
     * Только локальная проверка.
     * red + blacklisted, если номер в чёрном списке; yellow, если номер скрыт; null — нужно идти на сервер.
     */
    fun localOnly(c: Context, number: String): Verdict? {
        if (number.isNotEmpty()) {
            when (Labels.get(c, number)) {
                Label.SCAM -> return Verdict("red", arrayListOf(S.t("bl_local_reason")), true, false, "blacklist", "skipped")
                Label.TRUSTED -> return Verdict("green", arrayListOf(S.t("trusted_reason")), false, true, "whitelist", "skipped")
                Label.NONE -> {}
            }
        }
        if (number.isEmpty()) {
            return Verdict("yellow", arrayListOf(S.t("number_hidden")), false, false, "hidden", "skipped")
        }
        return null
    }
}
