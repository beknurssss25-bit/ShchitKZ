package kz.shield.app

import android.content.Context

/** Метка номера. SCAM = локальный чёрный список (единое хранилище), TRUSTED = белый список. */
enum class Label { NONE, SCAM, TRUSTED }

/** Белый список «Проверенные». Не хранит дублей чёрного списка: номер может быть только в одном из двух. */
object Whitelist {
    private fun sp(c: Context) = c.getSharedPreferences("whitelist", Context.MODE_PRIVATE)
    fun all(c: Context): List<String> = stored(c).sorted()
    fun contains(c: Context, number: String): Boolean = Blacklist.normalize(number)?.let { it in stored(c) } ?: false
    internal fun put(c: Context, n: String) { sp(c).edit().putStringSet("numbers", stored(c) + n).apply() }
    internal fun drop(c: Context, n: String) { sp(c).edit().putStringSet("numbers", stored(c) - n).apply() }
    fun clear(c: Context) = sp(c).edit().remove("numbers").apply()
    private fun stored(c: Context): Set<String> = sp(c).getStringSet("numbers", emptySet())!!.toSet()
}

/**
 * Единая точка работы с метками. «Мошенник» хранится ТОЛЬКО в Blacklist, «Проверенный» — ТОЛЬКО в Whitelist.
 * Установка одной метки снимает другую, поэтому номер никогда не бывает в обоих списках.
 */
object Labels {
    private const val META = "labels_meta"
    private const val VERSION = 2

    fun get(c: Context, number: String): Label {
        if (Blacklist.normalize(number) == null) return Label.NONE
        return when {
            Blacklist.contains(c, number) -> Label.SCAM
            Whitelist.contains(c, number) -> Label.TRUSTED
            else -> Label.NONE
        }
    }

    /** Ставит метку (NONE = снять). Возвращает каноническую форму номера или null, если номер некорректный. */
    fun set(c: Context, number: String, label: Label): String? {
        val n = Blacklist.normalize(number) ?: return null
        when (label) {
            Label.SCAM -> { Whitelist.drop(c, n); Blacklist.add(c, n) }
            Label.TRUSTED -> { Blacklist.remove(c, n); Whitelist.put(c, n) }
            Label.NONE -> { Blacklist.remove(c, n); Whitelist.drop(c, n) }
        }
        return n
    }

    /** Повторное нажатие на ту же метку снимает её; иначе ставит. Возвращает итоговую метку. */
    fun toggle(c: Context, number: String, label: Label): Label {
        val target = if (get(c, number) == label) Label.NONE else label
        set(c, number, target)
        return target
    }

    fun all(c: Context, label: Label): List<String> = when (label) {
        Label.SCAM -> Blacklist.all(c)
        Label.TRUSTED -> Whitelist.all(c)
        Label.NONE -> emptyList()
    }

    fun title(label: Label) = when (label) {
        Label.SCAM -> S.t("lbl_scam"); Label.TRUSTED -> S.t("lbl_trusted"); Label.NONE -> S.t("lbl_none")
    }

    /**
     * Миграция старого чёрного списка (v2.1 и раньше): записи могли храниться в «сыром» виде («8 701…», «+7 701…»).
     * Приводим к канону, убираем дубли и несуществующие номера. Идемпотентна.
     */
    fun migrate(c: Context) {
        try {
            val meta = c.getSharedPreferences(META, Context.MODE_PRIVATE)
            if (meta.getInt("v", 0) >= VERSION) return
            val bl = c.getSharedPreferences("blacklist", Context.MODE_PRIVATE)
            val raw = bl.getStringSet("numbers", emptySet())!!.toSet()
            val fixed = raw.mapNotNull { Blacklist.normalize(it) }.toSet()
            if (fixed != raw) bl.edit().putStringSet("numbers", fixed).apply()
            val wl = c.getSharedPreferences("whitelist", Context.MODE_PRIVATE)
            val trusted = wl.getStringSet("numbers", emptySet())!!.toSet()
            if (trusted.any { it in fixed }) wl.edit().putStringSet("numbers", trusted - fixed).apply()
            meta.edit().putInt("v", VERSION).apply()
        } catch (_: Throwable) { /* миграция не должна ронять приложение */ }
    }
}
