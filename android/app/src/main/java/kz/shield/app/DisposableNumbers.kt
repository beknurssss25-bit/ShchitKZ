package kz.shield.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Метка «Одноразовый номер»: ТОЛЬКО отображение ответа сервера (поле disposable в /check-number, 2.4.7).
 * Приложение ничего не решает само: если сервер не прислал disposable.is_disposable=true, метки нет.
 * Последний ответ сервера по номеру запоминается (не больше LIMIT номеров), чтобы метку видно в истории и на экране звонка.
 * Любая ошибка здесь тихо игнорируется: метка не имеет права ронять проверку звонка.
 */
object DisposableNumbers {
    private const val PREFS = "disposable_numbers"
    private const val LIMIT = 300

    data class Info(val confidence: Int, val reasonsRu: List<String>, val reasonsKk: List<String>, val time: Long = 0L) {
        fun reasons(): List<String> = (if (S.lang == "kk" && reasonsKk.isNotEmpty()) reasonsKk else reasonsRu)
        /** Короткая строка для уведомления и экрана: «Одноразовый номер: <первая причина>». */
        fun line(): String = S.t("lbl_disposable") + (reasons().firstOrNull()?.let { ": $it" } ?: "")
    }

    /** Разбор ответа /check-number. null — сервер не назвал номер одноразовым (или поля нет: старый сервер). */
    fun parse(j: JSONObject?): Info? = try {
        val d = j?.optJSONObject("disposable")
        if (d != null && d.optBoolean("is_disposable", false)) {
            Info(d.optInt("confidence", 0).coerceIn(0, 100), strings(d.optJSONArray("reasons")), strings(d.optJSONArray("reasons_kk")))
        } else null
    } catch (_: Throwable) { null }

    /** Запоминает последний ответ сервера по номеру: одноразовый — сохранить, иначе — убрать. */
    fun remember(c: Context, number: String, j: JSONObject?) {
        try {
            val n = Blacklist.normalize(number) ?: return
            val info = parse(j)
            val sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val ed = sp.edit()
            if (info == null) {
                if (j?.has("disposable") == true) ed.remove(n) else return  // старый сервер без поля: ничего не меняем
            } else {
                val o = JSONObject().put("t", System.currentTimeMillis()).put("c", info.confidence)
                    .put("ru", JSONArray(info.reasonsRu)).put("kk", JSONArray(info.reasonsKk))
                ed.putString(n, o.toString())
                val all = sp.all
                if (all.size >= LIMIT) {
                    all.entries.sortedBy { (it.value as? String)?.let { s -> try { JSONObject(s).optLong("t") } catch (_: Throwable) { 0L } } ?: 0L }
                        .take(all.size - LIMIT + 1).forEach { if (it.key != n) ed.remove(it.key) }
                }
            }
            ed.apply()
        } catch (_: Throwable) { }
    }

    fun get(c: Context, number: String): Info? = try {
        val n = Blacklist.normalize(number)
        val s = if (n == null) null else c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(n, null)
        if (s == null) null else JSONObject(s).let { Info(it.optInt("c"), strings(it.optJSONArray("ru")), strings(it.optJSONArray("kk")), it.optLong("t")) }
    } catch (_: Throwable) { null }

    fun clear(c: Context) { try { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply() } catch (_: Throwable) { } }

    private fun strings(a: JSONArray?): List<String> = if (a == null) emptyList() else (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() }
}
