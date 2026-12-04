package kz.shield.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * История входящих звонков: локальный JSON-файл, не больше LIMIT записей, новые сверху.
 * Каждая функция ловит ЛЮБОЙ Throwable: запись истории не имеет права ронять службу проверки звонка.
 */
object CallHistory {
    const val LIMIT = 500
    private const val NAME = "call_history.json"
    private val lock = Any()

    /**
     * @param kind call / hidden / demo / manual / unknown_num
     * @param source blacklist / whitelist / server / contact / ai / hidden / receiver / pending / error / manual
     * @param level red / yellow / green / unknown
     * @param server статус ответа сервера (см. Api.statusCode)
     * @param crash "" | fatal (процесс упал) | handled (ошибка поймана защитой) | interrupted
     */
    data class Entry(
        val id: Long, val time: Long, val number: String, val kind: String, val source: String,
        val level: String, val server: String, val auto: Boolean, val crash: String,
        val processing: Boolean, val note: String, val session: String = "",
        val geo: String = "", val direction: String = "", val contactName: String = "",
    ) {
        fun toJson() = JSONObject().put("id", id).put("t", time).put("n", number).put("k", kind).put("s", source)
            .put("l", level).put("sv", server).put("a", auto).put("c", crash).put("p", processing)
            .put("note", note).put("ses", session).put("geo", geo).put("dir", direction)
            .put("cn", contactName)
        companion object {
            fun from(o: JSONObject) = Entry(
                o.getLong("id"), o.getLong("t"), o.optString("n"), o.optString("k", "call"), o.optString("s", "pending"),
                o.optString("l", "unknown"), o.optString("sv", "skipped"), o.optBoolean("a"), o.optString("c"),
                o.optBoolean("p"), o.optString("note"), o.optString("ses"),
                // Старые записи без geo/dir/cn читаются как пустые — данные не теряются.
                o.optString("geo"), o.optString("dir"), o.optString("cn"),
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
            for (i in 0 until arr.length()) {
                try { out.add(Entry.from(arr.getJSONObject(i))) } catch (_: Throwable) { /* битая запись пропускается */ }
            }
            out.sortByDescending { it.time } // новые сверху (сортировка устойчивая: при равном времени порядок записи сохраняется)
            out
        } catch (_: Throwable) {
            // файл повреждён: сохраняем как .bad и начинаем с чистого листа
            try { f.renameTo(File(f.parentFile, "$NAME.bad")) } catch (_: Throwable) { }
            mutableListOf()
        }
    }

    private fun save(c: Context, list: List<Entry>) {
        val arr = JSONArray()
        list.take(LIMIT).forEach { arr.put(it.toJson()) }
        val f = file(c)
        val tmp = File(f.parentFile, "$NAME.tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(f)) { f.writeText(arr.toString()); tmp.delete() }
    }

    private var seq = 0L
    private fun newId(): Long = System.currentTimeMillis() * 1000 + (seq++ % 1000)

    /** Все записи, новые сверху. */
    fun all(c: Context): List<Entry> = try {
        synchronized(lock) { load(c) }
    } catch (_: Throwable) { emptyList() }

    fun get(c: Context, id: Long): Entry? = all(c).firstOrNull { it.id == id }

    fun count(c: Context) = all(c).size

    fun clear(c: Context) {
        try { synchronized(lock) { file(c).delete() } } catch (_: Throwable) { }
    }

    /** Добавляет запись сверху. Возвращает её или null, если записать не удалось. */
    fun add(
        c: Context, number: String, kind: String = "call", source: String = "pending", level: String = "unknown",
        server: String = "skipped", auto: Boolean = false, crash: String = "", processing: Boolean = false,
        note: String = "", session: String = "", time: Long = System.currentTimeMillis(),
        geo: String = "", direction: String = "",
    ): Entry? = try {
        synchronized(lock) {
            val e = Entry(newId(), time, number, kind, source, level, server, auto, crash, processing, note, session, geo, direction)
            val list = load(c)
            list.add(0, e)
            save(c, list)
            e
        }
    } catch (_: Throwable) { null }

    private fun mutate(c: Context, id: Long, f: (Entry) -> Entry) {
        try {
            synchronized(lock) {
                val list = load(c)
                val i = list.indexOfFirst { it.id == id }
                if (i >= 0) { list[i] = f(list[i]); save(c, list) }
            }
        } catch (_: Throwable) { }
    }

    /**
     * Начало обработки звонка. Если за последние 30 с системный сигнал (PhoneStateReceiver) уже создал запись —
     * используем её, чтобы один звонок не давал две строки. Возвращает id (или -1).
     */
    fun begin(c: Context, number: String, kind: String): Long = try {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val list = load(c)
            val i = list.indexOfFirst { it.source == "receiver" && now - it.time < 30_000 && (it.number.isEmpty() || it.number == number) }
            if (i >= 0) {
                val e = list[i].copy(number = number, kind = kind, source = "pending", processing = true, note = "",
                    geo = list[i].geo.ifEmpty { NumberPrefix.line(number) })
                list[i] = e; save(c, list); e.id
            } else {
                val e = Entry(newId(), now, number, kind, "pending", "unknown", "skipped", false, "", true, "", geo = NumberPrefix.line(number))
                list.add(0, e); save(c, list); e.id
            }
        }
    } catch (_: Throwable) { -1L }

    /** Итог обработки звонка. */
    fun finish(c: Context, id: Long, level: String, source: String, server: String, auto: Boolean = false, note: String = "",
               geo: String? = null, direction: String? = null, contactName: String? = null) {
        if (id < 0) return
        mutate(c, id) {
            it.copy(
                level = level, source = source, server = server, auto = auto, processing = false, note = note,
                geo = geo?.ifEmpty { it.geo } ?: it.geo.ifEmpty { NumberPrefix.line(it.number) },
                direction = direction?.ifEmpty { it.direction } ?: it.direction,
                contactName = contactName?.ifEmpty { it.contactName } ?: it.contactName,
            )
        }
    }

    fun setDirection(c: Context, id: Long, direction: String) {
        if (id < 0 || direction.isEmpty()) return
        mutate(c, id) { if (it.direction.isEmpty()) it.copy(direction = direction) else it }
    }

    /** Обработка звонка оборвалась пойманным исключением. */
    fun mark(c: Context, id: Long, t: Throwable) {
        if (id < 0) { handled(c, "screening", t); return }
        mutate(c, id) {
            it.copy(processing = false, crash = "handled", source = "error",
                note = "${t.javaClass.simpleName}: ${t.message ?: ""}".take(300))
        }
    }

    /** Системный сигнал «звонок» без нашей проверки. Дубли за 20 с не создаются. */
    fun onRinging(c: Context, number: String) {
        try {
            synchronized(lock) {
                val now = System.currentTimeMillis()
                val list = load(c)
                val dup = list.any { now - it.time < 20_000 && (number.isEmpty() || it.number == number || it.number.isEmpty()) }
                if (dup) return
                val e = Entry(
                    newId(), now, number, if (number.isEmpty()) "unknown_num" else "call", "receiver", "unknown",
                    "skipped", false, "", false, "", geo = NumberPrefix.line(number), direction = "in",
                )
                list.add(0, e); save(c, list)
            }
        } catch (_: Throwable) { }
    }

    /** ИИ-анализ разговора («Проверить разговор»): одна запись на сессию. */
    fun upsertSession(c: Context, session: String, number: String, level: String, server: String, note: String = "") {
        try {
            synchronized(lock) {
                val list = load(c)
                val i = list.indexOfFirst { it.session == session && session.isNotEmpty() }
                if (i >= 0) {
                    val old = list[i]
                    // тревога не понижается: red > yellow > green > unknown
                    val lv = if (rank(level) >= rank(old.level)) level else old.level
                    list[i] = old.copy(level = lv, server = server, note = note.ifEmpty { old.note })
                } else {
                    list.add(0, Entry(newId(), System.currentTimeMillis(), number, "call", "ai", level, server, false, "", false, note, session))
                }
                save(c, list)
            }
        } catch (_: Throwable) { }
    }

    private fun rank(l: String) = when (l) { "red" -> 3; "yellow" -> 2; "green" -> 1; else -> 0 }

    /** Запись о проверке вручную/демо. */
    fun record(c: Context, number: String, kind: String, v: NumberCheck.Verdict, note: String = "", direction: String = "") =
        add(c, number, kind, v.source, v.level, v.serverStatus, false, note = note, geo = NumberPrefix.line(number), direction = direction)

    /** Процесс упал: все звонки, обрабатывавшиеся в этот момент, получают пометку «сбой». */
    fun markFatal(c: Context, text: String) {
        try {
            synchronized(lock) {
                val list = load(c)
                var changed = false
                for (i in list.indices) if (list[i].processing) {
                    list[i] = list[i].copy(processing = false, crash = "fatal", source = "error", note = text.take(300)); changed = true
                }
                if (changed) save(c, list)
            }
        } catch (_: Throwable) { }
    }

    /** При старте: записи, «зависшие» в обработке дольше минуты, — процесс был убит системой. */
    fun recoverStale(c: Context) {
        try {
            synchronized(lock) {
                val now = System.currentTimeMillis()
                val list = load(c)
                var changed = false
                for (i in list.indices) if (list[i].processing && now - list[i].time > 60_000) {
                    list[i] = list[i].copy(processing = false, crash = "interrupted", source = "error"); changed = true
                }
                if (changed) save(c, list)
            }
        } catch (_: Throwable) { }
    }

    /** Ошибка, пойманная защитой в пути звонка. Приложение продолжает работу; запись видна в истории. */
    fun handled(c: Context, where: String, t: Throwable, number: String = "") {
        add(c, number, "call", "error", "unknown", "skipped", crash = "handled", note = "$where: ${t.javaClass.simpleName}: ${t.message ?: ""}".take(300))
    }

    // ---------- показ ----------
    private val fmt = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale.US)
    private val fmtShort = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US)
    fun timeFull(t: Long): String = synchronized(fmt) { fmt.format(java.util.Date(t)) }
    fun timeShort(t: Long): String = synchronized(fmtShort) { fmtShort.format(java.util.Date(t)) }

    fun numberText(e: Entry): String = when {
        e.number.isNotEmpty() -> e.number
        e.kind == "hidden" -> S.t("h_hidden")
        e.kind == "demo" -> S.t("h_demo")
        else -> S.t("h_nonum")
    }

    fun sourceText(e: Entry): String = when (e.source) {
        "blacklist" -> S.t("src_blacklist"); "whitelist" -> S.t("src_whitelist"); "server" -> S.t("src_server")
        "contact" -> S.t("src_contact"); "ai" -> S.t("src_ai"); "hidden" -> S.t("src_hidden")
        "receiver" -> S.t("src_receiver"); "pending" -> S.t("src_pending"); "manual" -> S.t("src_manual")
        else -> S.t("src_error")
    }

    fun directionText(code: String): String = when (code) {
        "in" -> S.t("dir_in"); "out" -> S.t("dir_out"); "manual" -> S.t("dir_manual")
        else -> S.t("dir_unknown")
    }

    fun serverText(code: String): String = when {
        code == "ok" -> S.t("srv_ok"); code == "skipped" -> S.t("srv_skipped"); code == "timeout" -> S.t("srv_timeout")
        code == "not_set" -> S.t("srv_not_set"); code == "ssl" -> S.t("srv_ssl"); code == "dns" -> S.t("srv_dns")
        code == "notjson" -> S.t("srv_notjson")
        code.startsWith("http:") -> S.f("srv_http", code.removePrefix("http:"))
        code.startsWith("error:") -> S.f("srv_error", code.removePrefix("error:"))
        else -> S.t("srv_none")
    }

    /** Текст для кнопки «Скопировать» (тот же, что на экране деталей). */
    fun describe(c: Context, e: Entry): String = buildString {
        appendLine("${S.t("h_time")}: ${timeFull(e.time)}")
        appendLine("${S.t("h_number")}: ${numberText(e)}")
        appendLine("${S.t("h_source")}: ${sourceText(e)}")
        appendLine("${S.t("h_result")}: ${NumberCheckUi.historyTitle(c, e)}")
        if (e.geo.isNotEmpty()) appendLine("${S.t("h_geo")}: ${e.geo}")
        if (e.direction.isNotEmpty()) appendLine("${S.t("h_dir")}: ${directionText(e.direction)}")
        appendLine("${S.t("h_server")}: ${serverText(e.server)}")
        appendLine("${S.t("h_auto")}: ${if (e.auto) S.t("h_yes") else S.t("h_no")}")
        if (e.number.isNotEmpty()) appendLine("${S.t("h_label")}: ${Labels.title(Labels.get(c, e.number))}")
        if (e.source == "contact" || e.contactName.isNotEmpty()) appendLine("${S.t("h_contact")}: ${ContactsLookup.title(e.contactName.ifEmpty { null })}")
        if (e.crash.isNotEmpty()) appendLine("${S.t("h_crash")}: ${e.crash}")
        if (e.note.isNotEmpty()) appendLine("${S.t("h_note")}: ${e.note}")
    }.trim()
}
