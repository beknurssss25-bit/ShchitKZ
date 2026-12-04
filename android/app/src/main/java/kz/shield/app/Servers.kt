package kz.shield.app

import android.content.Context
/**
 * Порядок адресов сервера:
 *   1) адрес, вписанный вручную в Настройках;
 *   2) туннель, который приложение само нашло в канале ntfy (если автоадрес включён);
 *   3) запасной Hugging Face Space (зашит в сборку).
 *
 * При сетевой ошибке, 5xx/530 или мёртвом /health запрос повторяется на следующем адресе.
 * Последний рабочий адрес запоминается, чтобы не ходить на заведомо мёртвый первым,
 * но более приоритетный (ручной / новый туннель) проверяется при обновлении с экрана.
 */
object Servers {
    data class Candidate(val url: String, val source: String) // manual / tunnel / space

    /** Запасной Space; в юнит-тестах (Robolectric) пустой, чтобы не ходить в сеть. */
    fun defaultSpaceUrl(): String =
        if (android.os.Build.FINGERPRINT == "robolectric") "" else BuildConfig.FALLBACK_SPACE

    @Volatile var spaceUrl: String = defaultSpaceUrl()

    /** Проверка /health. В тестах обычно подменяется через AutoServer.prober. */
    @Volatile var prober: (String) -> Boolean = { defaultProbe(it) }

    private fun defaultProbe(base: String): Boolean = try {
        AutoServer.prober(base)
    } catch (_: Throwable) { false }

    fun candidates(c: Context): List<Candidate> {
        val out = ArrayList<Candidate>()
        fun add(url: String, source: String) {
            val u = url.trim().trimEnd('/')
            if (u.isNotEmpty() && out.none { it.url == u }) out.add(Candidate(u, source))
        }
        val manual = Prefs.manualServerUrl(c)
        // Настоящий ручной адрес (не временный *.trycloudflare.com) — первый.
        if (manual.isNotEmpty() && !Prefs.isAutoManaged(manual)) add(manual, "manual")
        if (Prefs.autoServer(c) && AutoServer.topic.isNotEmpty()) {
            AutoServer.cached(c)?.let { add(it, "tunnel") }
        }
        // Вписанный вручную туннель: пробуем после свежего адреса из канала.
        if (manual.isNotEmpty() && Prefs.isAutoManaged(manual)) add(manual, "manual")
        val space = spaceUrl.trim().trimEnd('/')
        if (space.isNotEmpty()) add(space, "space")
        return out
    }

    fun lastWorking(c: Context): String? =
        Prefs.rawSp(c).getString("active_url", null)?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }

    fun lastSource(c: Context): String? = Prefs.rawSp(c).getString("active_src", null)

    fun remember(c: Context, url: String) {
        val u = url.trim().trimEnd('/')
        if (u.isEmpty()) return
        val src = candidates(c).firstOrNull { it.url == u }?.source
            ?: when {
                u.contains(".trycloudflare.com", true) -> "tunnel"
                u.contains(".hf.space", true) -> "space"
                else -> "manual"
            }
        Prefs.rawSp(c).edit().putString("active_url", u).putString("active_src", src).apply()
    }

    fun clearActive(c: Context) {
        Prefs.rawSp(c).edit().remove("active_url").remove("active_src").apply()
    }

    /**
     * Адрес, с которого начинаем запрос: запомненный рабочий, если он ещё в списке,
     * иначе первый по приоритету.
     */
    fun active(c: Context): String? {
        val list = candidates(c)
        if (list.isEmpty()) return null
        val last = lastWorking(c)
        if (last != null && list.any { it.url == last }) return last
        return list.first().url
    }

    fun sourceOf(c: Context, url: String): String? = candidates(c).firstOrNull { it.url == url }?.source ?: lastSource(c)

    /** Остальные адреса после неудачи: сначала обновить ntfy (если можно), потом пройти список. */
    fun remaining(c: Context, failed: String, refreshNtfy: Boolean): List<Candidate> {
        if (refreshNtfy && AutoServer.enabled(c)) {
            try { AutoServer.refreshBlocking(c, failed) } catch (_: Throwable) { }
        }
        val skip = failed.trim().trimEnd('/')
        return candidates(c).filter { it.url != skip }
    }

    /**
     * 2.5.5: вернуться на более приоритетный адрес. Раньше «запомненный рабочий» (например, запасной Space, на который
     * перешли, пока туннель был мёртв) оставался активным навсегда, пока сам не упадёт. Теперь, если активный адрес не
     * первый в списке (ручной → туннель → Space), проверяем более приоритетные и возвращаемся на первый живой.
     * Без force не чаще раза в 45 с (быстрый путь запросов); force — плановая/ручная проверка. Блокирующий вызов.
     */
    fun preferPrimary(c: Context, force: Boolean = false): String? {
        val list = candidates(c)
        val cur = active(c) ?: return null
        val idx = list.indexOfFirst { it.url == cur }
        if (idx <= 0) return cur
        val now = System.currentTimeMillis()
        if (!force && now - Prefs.rawSp(c).getLong("prim_try", 0) < 45_000) return cur
        Prefs.rawSp(c).edit().putLong("prim_try", now).apply()
        for (cand in list.subList(0, idx)) {
            if (isHealthy(cand.url)) { remember(c, cand.url); return cand.url }
        }
        return cur
    }

    fun isHealthy(url: String): Boolean = try { prober(url) } catch (_: Throwable) { false }

    fun sourceLabel(source: String): String = when (source) {
        "manual" -> S.t("src_manual")
        "tunnel" -> S.t("src_tunnel")
        "space" -> S.t("src_space")
        else -> source
    }

    /**
     * Перечитать канал ntfy и, если текущий адрес мёртв, переключиться на следующий рабочий
     * (туннель / ручной / запасной). Блокирующий вызов, не из UI-потока.
     */
    fun revalidate(c: Context): String? {
        val cur = active(c)
        if (AutoServer.enabled(c)) {
            val failed = if (cur != null && !isHealthy(cur)) cur else null
            try { AutoServer.refreshBlocking(c, failed) } catch (_: Throwable) { }
        }
        preferPrimary(c, force = true)   // 2.5.5: ушли на запасной — вернуться на основной, когда он ожил
        val now = active(c) ?: return null
        if (isHealthy(now)) { remember(c, now); return now }
        for (cand in remaining(c, now, refreshNtfy = AutoServer.enabled(c))) {
            if (isHealthy(cand.url)) { remember(c, cand.url); return cand.url }
        }
        return now
    }

    /** Строка для Настроек: источник (туннель / ручной / запасной) и адрес. */
    fun statusLine(c: Context): String {
        val url = active(c) ?: return S.t("auto_none")
        val src = sourceOf(c, url) ?: lastSource(c) ?: ""
        val host = url.removePrefix("https://").removePrefix("http://")
        return if (src.isEmpty()) host else S.f("active_server", sourceLabel(src), host)
    }
}
