package kz.shield.app

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import org.json.JSONException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Клиент сервера «Щит KZ». Без сторонних библиотек: HttpURLConnection + org.json. Вызывать НЕ из UI-потока. */
object Api {
    /** Адрес сервера не задан — вызывающий код показывает локальную проверку / карточку «настройте сервер». */
    class ServerNotSetException : IllegalStateException("server not set")

    private fun base(c: Context): String {
        val u = Prefs.serverUrl(c)
        if (u.isEmpty()) throw ServerNotSetException()
        return u
    }

    /**
     * Выполняет запрос к серверу.
     * Порядок адресов: ручной, туннель ntfy, запасной Hugging Face Space.
     * refresh=true (экраны): перед запросом сверяем канал ntfy (если давно не сверяли).
     *   При сетевой ошибке, 5xx/530, 404/410 или мёртвом /health пробуем следующие адреса (с проверкой /health)
     *   и запоминаем первый рабочий. Канал ntfy при этом читается ещё раз.
     * refresh=false (входящий звонок): канал ntfy не читаем (дедлайн), но уже известные запасные
     *   адреса (кэш туннеля, Space) пробуем, если текущий не ответил.
     * Поле ручного адреса не затирается.
     */
    private fun <T> req(c: Context, refresh: Boolean, block: (String) -> T): T {
        if (refresh && AutoServer.enabled(c)) AutoServer.refreshIfStale(c)
        if (refresh) try { Servers.preferPrimary(c) } catch (_: Throwable) { }
        val used = try { base(c) } catch (e: ServerNotSetException) {
            if (refresh && AutoServer.enabled(c)) AutoServer.refreshBlocking(c)?.let {
                Servers.remember(c, it)
                return block(it)
            }
            Servers.active(c)?.let { return tryOne(c, it, block) }
            throw e
        }
        try {
            val r = block(used)
            Servers.remember(c, used)
            return r
        } catch (e: Exception) {
            if (!retryable(e)) throw e
            return failover(c, used, refresh, block, e)
        }
    }

    private fun <T> tryOne(c: Context, url: String, block: (String) -> T): T {
        val r = block(url)
        Servers.remember(c, url)
        return r
    }

    private fun <T> failover(c: Context, failed: String, refresh: Boolean, block: (String) -> T, first: Exception): T {
        var last = first
        for (cand in Servers.remaining(c, failed, refreshNtfy = refresh)) {
            if (!Servers.isHealthy(cand.url)) continue
            try {
                return tryOne(c, cand.url, block)
            } catch (e: Exception) {
                if (!retryable(e)) throw e
                last = e
            }
        }
        throw last
    }

    private fun retryable(e: Throwable): Boolean {
        if (e is ServerNotSetException) return false
        if (e is IOException) {
            val m = e.message ?: ""
            // 404/410: запасной хост мёртв (пустой Space) — перечитываем канал и пробуем туннель.
            if (m.startsWith("HTTP 404") || m.startsWith("HTTP 410") || m.startsWith("HTTP 408") || m.startsWith("HTTP 429"))
                return true
            if (m.startsWith("HTTP 4") && !m.contains("не JSON")) return false
            return true
        }
        return false
    }

    /** Короткий машинный код статуса для истории звонков: ok не здесь, а в вызывающем коде. */
    fun statusCode(e: Throwable): String {
        var cause: Throwable? = e
        val seen = HashSet<Throwable>()
        while (cause != null && seen.add(cause)) {
            when (cause) {
                is ServerNotSetException -> return "not_set"
                is SocketTimeoutException -> return "timeout"
                is java.util.concurrent.TimeoutException -> return "timeout"
                is UnknownHostException -> return "dns"
                is SSLException -> return "ssl"
                is IOException -> {
                    val m = cause.message ?: ""
                    if (m.contains("не JSON")) return "notjson"
                    if (m.startsWith("HTTP ")) return "http:" + m.removePrefix("HTTP ").take(3)
                }
            }
            cause = cause.cause
        }
        return "error:" + e.javaClass.simpleName
    }

    private fun open(url: String, timeoutMs: Int): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs; readTimeout = timeoutMs
            setRequestProperty("Accept", "application/json")
        }

    private fun read(conn: HttpURLConnection): JSONObject {
        val code = try { conn.responseCode } catch (e: Exception) {
            try { conn.disconnect() } catch (_: Exception) {}
            throw e
        }
        val stream = try {
            if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
        } catch (_: Exception) {
            try { conn.errorStream } catch (_: Exception) { null }
        }
        val body = try { stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "" } catch (_: Exception) { "" }
        try { conn.disconnect() } catch (_: Exception) {}
        if (code !in 200..299) throw IOException("HTTP $code")
        val trimmed = body.trim()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            throw IOException("HTTP $code, не JSON")
        }
        return try { JSONObject(trimmed) } catch (e: JSONException) { throw IOException("HTTP $code, не JSON") }
    }

    /** Короткий текст ошибки для тоста «Проверить соединение» и сетевых карточек. */
    fun describe(e: Throwable): String {
        var cause: Throwable? = e
        val seen = HashSet<Throwable>()
        while (cause != null && seen.add(cause)) {
            when (cause) {
                is ServerNotSetException -> return "сервер не задан"
                is SocketTimeoutException -> return "таймаут"
                is UnknownHostException -> return "нет такого хоста"
                is SSLException -> return "ошибка SSL"
                is IOException -> {
                    val m = cause.message ?: ""
                    if (m.startsWith("HTTP ")) return m
                    if (m.contains("не JSON")) return m
                }
            }
            cause = cause.cause
        }
        return e.javaClass.simpleName
    }

    private fun postJson(c: Context, path: String, body: JSONObject, timeoutMs: Int = 8000): JSONObject = req(c, true) { b ->
        val conn = open(b + path, timeoutMs)
        conn.requestMethod = "POST"; conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        read(conn)
    }

    fun health(c: Context): JSONObject = req(c, true) { b -> read(open("$b/health", 5000)) }

    /** refresh=false — путь входящего звонка: без чтения канала и без повторов, только сохранённый адрес. */
    fun checkNumber(c: Context, phone: String, timeoutMs: Int = 2500, refresh: Boolean = true): JSONObject =
        req(c, refresh) { b -> read(open(b + "/check-number?phone=" + URLEncoder.encode(phone, "UTF-8"), timeoutMs)) }

    /** Getcontact через сервер (JoJ /gc200/gc), таймаут 3 с, без обновления канала ntfy. */
    fun checkGetcontact(c: Context, phone: String, timeoutMs: Int = 3000): JSONObject =
        req(c, false) { b -> read(open(b + "/check-getcontact?phone=" + URLEncoder.encode(phone, "UTF-8"), timeoutMs)) }

    fun report(c: Context, phone: String, category: String = "user_block"): JSONObject =
        postJson(c, "/report", JSONObject().put("phone", phone).put("reporter_id", Prefs.deviceId(c)).put("category", category))

    fun checkText(c: Context, text: String): JSONObject =
        postJson(c, "/check-text", JSONObject().put("text", text).put("lang", S.lang))

    /** Ссылка на чек Kaspi: сервер сам открывает только официальные адреса Kaspi (см. /check-receipt-url). */
    fun checkReceiptUrl(c: Context, url: String, source: String): JSONObject =
        postJson(c, "/check-receipt-url", JSONObject().put("url", url).put("lang", S.lang).put("source", source), 20000)

    fun checkUrl(c: Context, url: String): JSONObject =
        postJson(c, "/check-url", JSONObject().put("url", url).put("lang", S.lang), 15000)

    /** Отправка 5-секундного WAV-фрагмента. Сервер копит расшифровку по session_id. */
    fun analyzeAudio(c: Context, wav: ByteArray, sessionId: String, phone: String): JSONObject = req(c, true) { b ->
        val boundary = "----shield" + System.currentTimeMillis()
        val conn = open(b + "/analyze-audio", 60000)
        conn.requestMethod = "POST"; conn.doOutput = true
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        val out = ByteArrayOutputStream()
        fun field(name: String, value: String) {
            out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
        }
        field("session_id", sessionId); field("phone", phone); field("lang", S.lang)
        out.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"chunk.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
        out.write(wav)
        out.write("\r\n--$boundary--\r\n".toByteArray())
        conn.setFixedLengthStreamingMode(out.size())
        conn.outputStream.use { out.writeTo(it) }
        read(conn)
    }


    /** multipart/form-data: поля + один файл. */
    private fun multipart(url: String, timeoutMs: Int, fields: Map<String, String>, data: ByteArray, filename: String, mime: String): JSONObject {
        val boundary = "----shield" + System.currentTimeMillis()
        val conn = open(url, timeoutMs)
        conn.requestMethod = "POST"; conn.doOutput = true
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        val out = ByteArrayOutputStream()
        for ((k, v) in fields) out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n".toByteArray())
        val safeName = filename.replace(Regex("[\\r\\n\"]"), "_").ifBlank { "file.bin" }
        val safeMime = mime.ifBlank { "application/octet-stream" }.replace(Regex("[\\r\\n]"), "")
        out.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$safeName\"\r\nContent-Type: $safeMime\r\n\r\n".toByteArray())
        out.write(data)
        out.write("\r\n--$boundary--\r\n".toByteArray())
        conn.setFixedLengthStreamingMode(out.size())
        conn.outputStream.use { out.writeTo(it) }
        return read(conn)
    }

    /**
     * Запрос к функции, которая есть только на основном сервере (нейросети фото/голоса).
     * Если ответил запасной сервер с only_main_server=true — перечитываем канал и пробуем другие живые адреса
     * (туннель). Не получилось — возвращаем вежливый ответ запасного сервера как есть.
     */
    private fun preferMain(c: Context, block: (String) -> JSONObject): JSONObject {
        var usedBase = ""
        val first = req(c, true) { b -> usedBase = b; block(b) }
        if (!first.optBoolean("only_main_server")) return first
        for (cand in Servers.remaining(c, usedBase, refreshNtfy = true)) {
            if (cand.url == usedBase || !Servers.isHealthy(cand.url)) continue
            try {
                val j = block(cand.url)
                if (!j.optBoolean("only_main_server")) { Servers.remember(c, cand.url); return j }
            } catch (_: Exception) { }
        }
        return first
    }

    /** 2.4.6: фото или видео — сделано нейросетью / дипфейк? (оценка 0-100 + метаданные). */
    fun checkMedia(c: Context, data: ByteArray, filename: String, mime: String): JSONObject = preferMain(c) { b ->
        multipart("$b/check-media", 120000, mapOf("lang" to S.lang), data, filename, mime)
    }

    /** 2.4.6: голосовое из WhatsApp/Telegram (.opus/.ogg/.oga/.m4a/.mp3/.wav) — голос ИИ и фразы мошенников. */
    fun checkVoiceNote(c: Context, data: ByteArray, filename: String, mime: String): JSONObject = preferMain(c) { b ->
        multipart("$b/check-voice-note", 180000, mapOf("lang" to S.lang), data, filename, mime)
    }

    /**
     * 2.5.0: один кусок (3–4 с, WAV 16 кГц) голоса во время звонка -> оценка «похож на ИИ». Только основной сервер
     * (на запасном моделей нет — приходит only_main_server). Кусок нигде не сохраняется.
     */
    fun scoreVoiceChunk(c: Context, wav: ByteArray): JSONObject = preferMain(c) { b ->
        multipart("$b/voice-live/score", 15000, mapOf("lang" to S.lang), wav, "chunk.wav", "audio/wav")
    }

    /** Фото/скрин или PDF чека + распознанный на устройстве QR (если получилось). */
    fun checkReceipt(c: Context, data: ByteArray, qrText: String, filename: String = "receipt.jpg", mime: String = "image/jpeg"): JSONObject = req(c, true) { b ->
        val boundary = "----shield" + System.currentTimeMillis()
        val conn = open(b + "/check-receipt", 60000)
        conn.requestMethod = "POST"; conn.doOutput = true
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        val out = ByteArrayOutputStream()
        fun field(name: String, value: String) {
            out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
        }
        val safeName = filename.replace(Regex("[\\r\\n\"]"), "_").ifBlank { if (mime == "application/pdf") "receipt.pdf" else "receipt.jpg" }
        val safeMime = mime.ifBlank { "application/octet-stream" }
        field("qr_text", qrText); field("lang", S.lang); field("client_id", Prefs.deviceId(c))
        out.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$safeName\"\r\nContent-Type: $safeMime\r\n\r\n".toByteArray())
        out.write(data)
        out.write("\r\n--$boundary--\r\n".toByteArray())
        conn.setFixedLengthStreamingMode(out.size())
        conn.outputStream.use { out.writeTo(it) }
        read(conn)
    }
}
