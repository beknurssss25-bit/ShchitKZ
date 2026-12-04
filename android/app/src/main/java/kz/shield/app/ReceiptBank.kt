package kz.shield.app

import org.json.JSONObject

/**
 * 2.5.8: банк чека в ответе сервера (/check-receipt): поле "bank" = "kaspi" | "halyk" | null (или fields.bank).
 * Официальные домены банков для кнопки «Открыть официальную проверку» — как на сервере (receipt_checker.BANK_DOMAINS).
 * Неизвестные значения и отсутствие поля — просто без метки банка (ответ показывается как раньше).
 */
object ReceiptBank {
    val OFFICIAL = mapOf("kaspi" to listOf("kaspi.kz"), "halyk" to listOf("halykbank.kz", "homebank.kz"))

    /** "kaspi" | "halyk" | null — по официальному домену (сам домен или его поддомен). */
    fun bankOfHost(host: String?): String? {
        val h = host?.lowercase()?.trimEnd('.') ?: return null
        if (h.isEmpty()) return null
        return OFFICIAL.entries.firstOrNull { (_, ds) -> ds.any { h == it || h.endsWith(".$it") } }?.key
    }

    /** Ссылка ведёт на официальный домен Kaspi или Halyk/Homebank (https/http, стандартный порт). */
    fun isOfficialUrl(url: String?): Boolean {
        val u = url?.trim().orEmpty()
        if (u.isEmpty() || u == "null" || !u.startsWith("http", ignoreCase = true)) return false
        val port = try { java.net.URI(u.replace(" ", "%20")).port } catch (_: Exception) { return false }
        if (port != -1 && port != 443 && port != 80) return false
        return bankOfHost(KaspiLink.host(u)) != null
    }

    /** Банк из ответа сервера; неизвестное значение — null. */
    fun of(j: JSONObject): String? {
        val b = j.optString("bank").ifEmpty { j.optJSONObject("fields")?.optString("bank").orEmpty() }.lowercase()
        return b.takeIf { it in OFFICIAL.keys }
    }
}
