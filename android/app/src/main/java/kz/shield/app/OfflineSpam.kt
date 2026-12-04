package kz.shield.app

import android.content.Context
import org.json.JSONObject

/**
 * 2.5.7: снимок базы жалоб на номера (assets/spam_numbers.json) — работает без интернета.
 * Используется ТОЛЬКО когда сервер недоступен: свежие жалобы после даты снимка телефон не видит, и это сказано в тексте.
 * В снимке только номера, на которые жалоб не меньше порога спама (как на сервере), без данных жалобщиков.
 */
object OfflineSpam {
    data class Hit(val phone: String, val reports: Int, val threshold: Int, val categories: List<String>, val generated: String) {
        val isSpam get() = reports >= threshold
        fun level() = if (isSpam) "red" else "yellow"
        fun message(): String = S.f(if (isSpam) "snap_spam" else "snap_reports", reports, generated)
    }

    @Volatile private var cache: JSONObject? = null
    @Volatile var loader: (Context) -> JSONObject? = { c ->
        try { c.assets.open("spam_numbers.json").use { JSONObject(it.readBytes().toString(Charsets.UTF_8)) } } catch (_: Throwable) { null }
    }

    private fun data(c: Context): JSONObject? = cache ?: loader(c)?.also { cache = it }

    fun reset() { cache = null }

    /** Как serverside normalize_phone. */
    fun normalize(raw: String): String? {
        var d = raw.filter { it.isDigit() }
        if (d.length == 11 && (d[0] == '7' || d[0] == '8')) d = "7" + d.substring(1)
        else if (d.length == 10) d = "7$d"
        else if (d.length !in 7..15) return null
        return "+$d"
    }

    fun lookup(c: Context, raw: String): Hit? {
        val norm = normalize(raw) ?: return null
        val j = data(c) ?: return null
        val e = j.optJSONObject("numbers")?.optJSONObject(norm) ?: return null
        val cats = ArrayList<String>()
        e.optJSONArray("categories")?.let { a -> for (i in 0 until a.length()) cats += a.optString(i) }
        return Hit(norm, e.optInt("reports"), j.optInt("threshold", 3), cats, j.optString("generated").substringBefore(" ("))
    }

    fun generated(c: Context): String? = data(c)?.optString("generated")?.takeIf { it.isNotEmpty() }
}
