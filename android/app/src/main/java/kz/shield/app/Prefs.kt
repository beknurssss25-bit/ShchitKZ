package kz.shield.app

import android.content.Context
import java.util.UUID

/** Настройки и локальные данные (SharedPreferences, только на устройстве). */
object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("shield", Context.MODE_PRIVATE)

    /**
     * Эффективный адрес сервера без конечного /.
     * Порядок: ручной адрес, затем туннель из канала ntfy, затем запасной Hugging Face Space.
     * Если уже запомнен последний рабочий адрес и он ещё в этом списке — возвращается он
     * (чтобы не стучаться в только что упавший туннель). Ручное поле при этом не затирается.
     */
    fun serverUrl(c: Context): String = Servers.active(c) ?: ""

    /** Пусто или старый временный туннель: адрес, который приложение вправе заменить само. */
    fun isAutoManaged(url: String) = url.isEmpty() || url.lowercase().contains(".trycloudflare.com")

    /** Адрес из настроек (ручной), либо BuildConfig.DEFAULT_SERVER (пусто), если в настройках ничего нет. */
    fun manualServerUrl(c: Context): String {
        val raw = sp(c).getString("server", null) ?: BuildConfig.DEFAULT_SERVER
        // Старый сохранённый http-адрес вне локальной сети (до 2.4.5) больше не используется: только https.
        return ServerUrl.normalize(raw) ?: ""
    }

    /**
     * Один раз при первом запуске v2.2: пустой адрес или старый туннель *.trycloudflare.com сбрасывается,
     * чтобы приложение взяло новейший адрес из канала. Любой другой ручной адрес остаётся как есть.
     */
    fun migrateServer(c: Context) {
        try {
            val s = sp(c)
            if (s.getBoolean("srv_mig22", false)) return
            val raw = s.getString("server", null)
            val e = s.edit().putBoolean("srv_mig22", true)
            if (raw != null && (raw.isBlank() || raw.lowercase().contains("trycloudflare.com"))) e.remove("server")
            e.apply()
        } catch (_: Throwable) { }
    }

    /** «Адрес сервера автоматически» (канал ntfy): по умолчанию включено. */
    fun autoServer(c: Context) = sp(c).getBoolean("auto_server", true)
    fun setAutoServer(c: Context, v: Boolean) = sp(c).edit().putBoolean("auto_server", v).apply()
    internal fun rawSp(c: Context) = sp(c)

    /**
     * Сохраняет адрес, если он синтаксически верен (или пустой = сбросить).
     * Проверка соединения сюда не входит — она отдельная.
     * @return false, если строка не похожа на адрес.
     */
    fun setServerUrl(c: Context, v: String): Boolean {
        val n = ServerUrl.normalize(v) ?: return false
        if (n.isEmpty()) sp(c).edit().remove("server").apply()
        else sp(c).edit().putString("server", n).apply()
        // Настоящий ручной адрес становится активным сразу. Временный туннель
        // не перекрывает уже найденный в канале адрес.
        when {
            n.isEmpty() -> Servers.clearActive(c)
            !isAutoManaged(n) -> Servers.remember(c, n)
            AutoServer.cached(c) == null -> Servers.remember(c, n)
        }
        return true
    }

    /** true, если адрес не задан, либо на настоящем телефоне оставлен адрес эмулятора. */
    fun serverIsPlaceholder(c: Context): Boolean {
        val u = serverUrl(c)
        if (u.isEmpty()) return true
        val emulator = android.os.Build.FINGERPRINT.startsWith("generic") ||
            android.os.Build.MODEL.contains("Emulator") || android.os.Build.MODEL.contains("sdk_gphone")
        return !emulator && (u.contains("10.0.2.2") || u.contains("localhost") || u.contains("127.0.0.1"))
    }

    fun lang(c: Context): String = sp(c).getString("lang", "ru")!!
    fun setLang(c: Context, v: String) { sp(c).edit().putString("lang", v).apply(); S.lang = v }

    /** 2.5.0: «Голос во время звонка» — по умолчанию ВЫКЛЮЧЕНО (микрофон + отправка кусков на сервер только с согласия). */
    fun voiceGuard(c: Context) = sp(c).getBoolean("voice_guard", false)
    fun setVoiceGuard(c: Context, v: Boolean) = sp(c).edit().putBoolean("voice_guard", v).apply()

    /** 2.5.11: «Автопроверка на громкой связи» — по умолчанию ВЫКЛЮЧЕНО, пока человек не ответит на вопрос при запуске. */
    fun autoSpeaker(c: Context) = sp(c).getBoolean("auto_speaker", false)
    fun setAutoSpeaker(c: Context, v: Boolean) = sp(c).edit().putBoolean("auto_speaker", v).apply()
    fun autoSpeakerAsked(c: Context) = sp(c).getBoolean("auto_speaker_asked", false)
    fun setAutoSpeakerAsked(c: Context) = sp(c).edit().putBoolean("auto_speaker_asked", true).apply()

    fun autoBlock(c: Context) = sp(c).getBoolean("auto_block", false)
    fun setAutoBlock(c: Context, v: Boolean) = sp(c).edit().putBoolean("auto_block", v).apply()

    fun familyWord(c: Context): String = sp(c).getString("family_word", "")!!
    fun setFamilyWord(c: Context, v: String) = sp(c).edit().putString("family_word", v.trim()).apply()

    fun firstRunDone(c: Context) = sp(c).getBoolean("first_run", false)
    fun setFirstRunDone(c: Context) = sp(c).edit().putBoolean("first_run", true).apply()

    /** Анонимный идентификатор устройства: чтобы одна жалоба с телефона считалась один раз. */
    fun deviceId(c: Context): String {
        val s = sp(c)
        return s.getString("device_id", null) ?: UUID.randomUUID().toString().also { s.edit().putString("device_id", it).apply() }
    }

    // Последний проверенный входящий звонок — для вопроса «добавить в чёрный список?» после разговора
    fun saveLastCall(c: Context, number: String, level: String) =
        sp(c).edit().putString("last_number", number).putString("last_level", level)
            .putLong("last_time", System.currentTimeMillis()).putBoolean("last_prompted", false).apply()
    fun lastNumber(c: Context): String = sp(c).getString("last_number", "")!!
    fun lastLevel(c: Context): String = sp(c).getString("last_level", "green")!!
    fun lastTime(c: Context): Long = sp(c).getLong("last_time", 0)
    fun lastPrompted(c: Context) = sp(c).getBoolean("last_prompted", true)
    fun setLastPrompted(c: Context) = sp(c).edit().putBoolean("last_prompted", true).apply()
}

/** Локальный чёрный список номеров. */
object Blacklist {
    private fun sp(c: Context) = c.getSharedPreferences("blacklist", Context.MODE_PRIVATE)
    fun all(c: Context): List<String> = stored(c).sorted()
    fun contains(c: Context, number: String): Boolean = normalize(number)?.let { it in stored(c) } ?: false

    /** Добавляет номер после нормализации. Возвращает каноническую форму или null, если номер некорректный. */
    fun add(c: Context, number: String): String? {
        val n = normalize(number) ?: return null
        sp(c).edit().putStringSet("numbers", stored(c) + n).apply()
        return n
    }

    /** Удаляет номер (в любом из форматов 8/+7/10 цифр). Возвращает каноническую форму, если он был в списке. */
    fun remove(c: Context, number: String): String? {
        val n = normalize(number) ?: return null
        val cur = stored(c)
        if (n !in cur) return null
        sp(c).edit().putStringSet("numbers", cur - n).apply()
        return n
    }

    fun clear(c: Context) = sp(c).edit().remove("numbers").apply()

    private fun stored(c: Context): Set<String> {
        Labels.migrate(c) // старые записи приводятся к канону один раз
        return sp(c).getStringSet("numbers", emptySet())!!.toSet()
    }

    /** Та же нормализация, что и на сервере: 8/7/+7/10 цифр -> +7XXXXXXXXXX. */
    fun normalize(raw: String): String? {
        var d = raw.filter { it.isDigit() }
        if (d.length == 11 && (d[0] == '8' || d[0] == '7')) d = "7" + d.substring(1)
        else if (d.length == 10) d = "7$d"
        else if (d.length !in 7..15) return null
        return "+$d"
    }
}
