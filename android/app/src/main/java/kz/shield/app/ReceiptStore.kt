package kz.shield.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * История проверенных чеков (ссылки, QR, фото): локальный JSON, новые сверху, не больше LIMIT.
 * Хранится полный ответ проверки, чтобы показать тот же результат повторно без сети.
 * Любая ошибка ловится: история не должна ронять приём СМС или экран проверки.
 */
object ReceiptStore {
    const val LIMIT = 300
    private const val NAME = "receipts.json"
    private val lock = Any()
    /** sms / push / share / clipboard / qr / photo / pdf / manual */
    val SOURCES = listOf("sms", "push", "share", "clipboard", "qr", "photo", "pdf", "manual")

    data class Entry(
        val id: Long, val time: Long, val source: String, val url: String, val host: String,
        val verdict: String, val level: String, val amount: String, val date: String, val number: String,
        val recipient: String, val sender: String, val fetch: String, val offline: Boolean, val json: String,
    ) {
        fun result(): JSONObject = try { JSONObject(json) } catch (_: Throwable) { JSONObject().put("level", level) }
        fun toJson() = JSONObject().put("id", id).put("t", time).put("src", source).put("url", url).put("host", host)
            .put("v", verdict).put("l", level).put("amt", amount).put("d", date).put("num", number)
            .put("to", recipient).put("from", sender).put("f", fetch).put("off", offline).put("j", json)
        companion object {
            fun from(o: JSONObject) = Entry(
                o.getLong("id"), o.getLong("t"), o.optString("src", "manual"), o.optString("url"), o.optString("host"),
                o.optString("v"), o.optString("l", "unknown"), o.optString("amt"), o.optString("d"), o.optString("num"),
                o.optString("to"), o.optString("from"), o.optString("f"), o.optBoolean("off"), o.optString("j", "{}"),
            )
        }
    }

    private fun file(c: Context) = File(c.applicationContext.filesDir, NAME)

    private fun load(c: Context): MutableList<Entry> {
        val f = file(c)
        if (!f.exists()) return mutableListOf()
        return try {
            val arr = JSONArray(f.readText())
            val out = ArrayList<Entry>(arr.length())
            for (i in 0 until arr.length()) try { out.add(Entry.from(arr.getJSONObject(i))) } catch (_: Throwable) { }
            out.sortByDescending { it.time }
            out
        } catch (_: Throwable) {
            try { f.renameTo(File(f.parentFile, "$NAME.bad")) } catch (_: Throwable) { }
            mutableListOf()
        }
    }

    private fun save(c: Context, list: List<Entry>) {
        val arr = JSONArray(); list.take(LIMIT).forEach { arr.put(it.toJson()) }
        val f = file(c); val tmp = File(f.parentFile, "$NAME.tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(f)) { f.writeText(arr.toString()); tmp.delete() }
    }

    private var seq = 0L
    private fun newId(): Long = System.currentTimeMillis() * 1000 + (seq++ % 1000)

    private fun s(o: JSONObject?, k: String): String = o?.optString(k)?.takeIf { it.isNotEmpty() && it != "null" } ?: ""

    /** Сохраняет результат проверки. Возвращает запись (или null, если записать не удалось). */
    fun add(c: Context, source: String, result: JSONObject, now: Long = System.currentTimeMillis()): Entry? = try {
        val f = result.optJSONObject("fields")
        val e = Entry(
            newId(), now, if (source in SOURCES) source else "manual",
            s(result, "url"), s(result, "host"), s(result, "verdict"), result.optString("level", "unknown"),
            s(f, "amount_raw"), s(f, "date_raw"), s(f, "receipt_number"), s(f, "recipient"), s(f, "sender"),
            s(result.optJSONObject("fetch"), "status"), result.optBoolean("offline"),
            result.toString().let { if (it.length > 60_000) "{}" else it },
        )
        synchronized(lock) { val l = load(c); l.add(0, e); save(c, l) }
        e
    } catch (_: Throwable) { null }

    fun all(c: Context): List<Entry> = try { synchronized(lock) { load(c) } } catch (_: Throwable) { emptyList() }
    fun get(c: Context, id: Long): Entry? = all(c).firstOrNull { it.id == id }
    fun clear(c: Context) { try { synchronized(lock) { file(c).delete() } } catch (_: Throwable) { } }

    /** Был ли этот же адрес сохранён из того же источника недавно (защита от дублей СМС + уведомление). */
    fun recent(c: Context, url: String, withinMs: Long = 10 * 60_000L, now: Long = System.currentTimeMillis()): Entry? =
        all(c).firstOrNull { it.url == url && now - it.time in 0..withinMs }

    fun sourceText(source: String) = S.t("rsrc_$source").let { if (it == "rsrc_$source") source else it }

    /** Короткая строка для списка: «15 000 ₸ · Айгерим С.» или хост. */
    fun title(e: Entry): String = listOf(e.amount, e.recipient.ifEmpty { e.sender }).filter { it.isNotEmpty() }
        .joinToString(" · ").ifEmpty { e.host.ifEmpty { S.t("rc_photo_title") } }
}

/** Единый конвейер проверки ссылки на чек: сервер → иначе вердикт по домену. Всегда сохраняет в историю. */
object ReceiptCheck {
    /** Блокирующий вызов (не из UI-потока). */
    fun run(c: Context, text: String, source: String): Pair<JSONObject, ReceiptStore.Entry?> {
        val url = KaspiLink.extract(text)
        val j = if (url == null) KaspiLink.offline(text) else try {
            // На сервер уходит только адрес (не весь текст СМС). Сервер сам не открывает чужие и поддельные сайты.
            Api.checkReceiptUrl(c, url, source)
        } catch (t: Throwable) {
            KaspiLink.offline(url).put("net_error", t.javaClass.simpleName)
        }
        val e = if (url == null) null else ReceiptStore.add(c, source, j)
        return j to e
    }
}
