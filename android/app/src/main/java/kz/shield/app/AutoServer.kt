package kz.shield.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Автоматический адрес сервера (основной способ получить адрес).
 * Включён по умолчанию; не действует, если вы вписали свой адрес вручную (кроме старого *.trycloudflare.com).
 *
 * Компьютер (tunnel/addr_publisher.py) публикует адрес туннеля в открытый канал ntfy.sh (случайный topic):
 *     v2 <https-адрес> <ts> <exp> <подпись>
 * подпись = base64url(DER ECDSA P-256 / SHA-256) над строкой "shield-kz-addr|v2|<topic>|<адрес>|<ts>|<exp>".
 * Приватный ключ есть только на компьютере, в APK — только ПУБЛИЧНЫЙ ключ (BuildConfig.ADDR_PUBKEY), поэтому
 * разбор APK не позволяет подписать свой адрес (так было со старым HMAC v1, он больше не принимается).
 * Защита от повтора: подпись живёт не дольше 1 часа; сообщение с истёкшим exp, из будущего или старше уже принятого (ts) отвергается.
 * Плюс белый список хостов (*.trycloudflare.com, *.hf.space) и проверка /health.
 */
object AutoServer {
    const val REFRESH_MIN = 3L
    private const val NTFY = "https://ntfy.sh"

    data class Msg(val url: String, val ts: Long)

    /** Канал и ПУБЛИЧНЫЙ ключ из сборки (android/channel.properties). В тестах подменяются. */
    @Volatile var topic: String = BuildConfig.ADDR_TOPIC
    @Volatile var pubKey: String = BuildConfig.ADDR_PUBKEY
    /** Текущее время, unix-секунды. В тестах подменяется. */
    @Volatile var clock: () -> Long = { System.currentTimeMillis() / 1000 }

    /** Максимальный срок жизни подписи (exp - ts): 1 час, публикатор переподписывает каждые 5 минут. И допуск на часы. */
    const val MAX_TTL = 3600L
    const val CLOCK_SKEW = 3600L

    /** Получение тела канала (NDJSON ntfy). В тестах подменяется — сеть не нужна. */
    @Volatile var fetcher: (String) -> String = { defaultFetch(it) }
    /** Проверка адреса: GET <адрес>/health. В тестах подменяется. */
    @Volatile var prober: (String) -> Boolean = { defaultProbe(it) }
    /** Проверка допустимости адреса. В тестах можно ослабить для localhost. */
    @Volatile var hostValidator: (String) -> String? = { normalizeAllowed(it) }

    private val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "auto-server").apply { isDaemon = true } }
    private val running = AtomicBoolean(false)

    // ---------- проверки ----------
    /** @return нормализованный https-адрес или null, если хост/схема не разрешены. */
    fun normalizeAllowed(raw: String): String? {
        val uri = try { URI(raw.trim()) } catch (_: Exception) { return null }
        if (uri.scheme?.lowercase() != "https") return null
        if (uri.userInfo != null || uri.query != null || uri.fragment != null) return null
        val host = uri.host?.lowercase() ?: return null
        if (uri.port != -1 && uri.port != 443) return null
        val path = uri.path ?: ""
        if (path.isNotEmpty() && path != "/") return null
        val ok = listOf(".trycloudflare.com", ".hf.space").any { suf ->
            host.endsWith(suf) && host.length > suf.length &&
                host.removeSuffix(suf).all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '.' } &&
                !host.removeSuffix(suf).startsWith(".") && !host.removeSuffix(suf).contains("..")
        }
        return if (ok) "https://$host" else null
    }

    fun payload(topic: String, url: String, ts: Long, exp: Long): ByteArray =
        "shield-kz-addr|v2|$topic|$url|$ts|$exp".toByteArray(Charsets.UTF_8)

    @Volatile private var keyCache: Pair<String, PublicKey>? = null

    private fun publicKey(b64: String): PublicKey? = try {
        keyCache?.takeIf { it.first == b64 }?.second ?: KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(b64.trim())))
            .also { keyCache = b64 to it }
    } catch (_: Throwable) { null }

    /** Проверка подписи ECDSA P-256 (SHA256withECDSA, DER, base64url без =). */
    fun verify(pubB64: String, data: ByteArray, sigB64Url: String): Boolean = try {
        val pk = publicKey(pubB64)
        if (pk == null) false else {
            val sig = Base64.getUrlDecoder().decode(sigB64Url.trimEnd('='))
            Signature.getInstance("SHA256withECDSA").run { initVerify(pk); update(data); verify(sig) }
        }
    } catch (_: Throwable) { false }

    /**
     * Разбор одного сообщения «v2 url ts exp sig». Без публичного ключа ничего не принимается.
     * Старый формат v1 (HMAC) не принимается вовсе.
     */
    fun parseMessage(text: String, topic: String = this.topic, pub: String = pubKey, now: Long = clock()): Msg? {
        if (pub.isBlank()) return null
        val p = text.trim().split(' ').filter { it.isNotEmpty() }
        if (p.size != 5 || p[0] != "v2") return null
        val ts = p[2].toLongOrNull() ?: return null
        val exp = p[3].toLongOrNull() ?: return null
        if (exp < ts || exp - ts > MAX_TTL) return null
        if (now > exp + CLOCK_SKEW / 6 || ts > now + CLOCK_SKEW) return null // истекло / из будущего
        if (!verify(pub, payload(topic, p[1], ts, exp), p[4])) return null
        val url = hostValidator(p[1]) ?: return null
        return Msg(url, ts)
    }

    /** Из тела ответа ntfy (одна JSON-строка на сообщение) берёт самое свежее валидное сообщение. */
    fun parseBest(body: String, topic: String = this.topic, pub: String = pubKey, now: Long = clock()): Msg? {
        var best: Msg? = null
        for (line in body.lineSequence()) {
            val l = line.trim()
            if (l.isEmpty()) continue
            val m = try {
                val o = JSONObject(l)
                if (o.optString("event") != "message") null else parseMessage(o.optString("message"), topic, pub, now)
            } catch (_: Throwable) { null }
            if (m != null && (best == null || m.ts > best.ts)) best = m
        }
        return best
    }

    // ---------- сеть ----------
    private fun defaultFetch(topic: String): String {
        // Юнит-тесты (Robolectric) не ходят в реальную сеть: сеть подменяется через fetcher.
        if (android.os.Build.FINGERPRINT == "robolectric") throw java.io.IOException("no network in unit tests")
        val conn = URL("$NTFY/$topic/json?poll=1&since=all").openConnection() as HttpURLConnection
        conn.connectTimeout = 6000; conn.readTimeout = 8000
        try {
            if (conn.responseCode !in 200..299) throw java.io.IOException("ntfy HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally { try { conn.disconnect() } catch (_: Exception) { } }
    }

    private fun defaultProbe(base: String): Boolean = try {
        val conn = URL("$base/health").openConnection() as HttpURLConnection
        conn.connectTimeout = 6000; conn.readTimeout = 8000
        try {
            conn.responseCode == 200 && conn.inputStream.bufferedReader().use { it.readText() }.trim().startsWith("{")
        } finally { try { conn.disconnect() } catch (_: Exception) { } }
    } catch (_: Throwable) { false }

    // ---------- состояние ----------
    fun enabled(c: Context) = Prefs.autoServer(c) && topic.isNotEmpty() && pubKey.isNotEmpty()

    /** Последний принятый адрес из канала (или null). Подпись/хост проверены при приёме и проверяются снова. */
    fun cached(c: Context): String? = try {
        Prefs.rawSp(c).getString("auto_url", null)?.let { hostValidator(it) }
    } catch (_: Throwable) { null }

    /** Только для тестов: вернуть настоящий (по умолчанию) получатель канала. */
    internal fun tearDownDefaultFetcherForTest() { fetcher = { defaultFetch(it) } }

    /** Время последней ПОПЫТКИ чтения канала (удачной или нет): чтобы не ждать сеть перед каждым запросом. */
    private fun lastTry(c: Context): Long = Prefs.rawSp(c).getLong("auto_try", 0)

    /** Перед запросом с экрана: если адрес давно не сверяли (>30 с), сверяем с каналом. Блокирующий вызов. */
    fun refreshIfStale(c: Context): String? {
        if (!enabled(c)) return null
        if (System.currentTimeMillis() - lastTry(c) < 30_000) return null
        return refreshBlocking(c)
    }

    fun lastChecked(c: Context): Long = Prefs.rawSp(c).getLong("auto_checked", 0)

    private fun accept(c: Context, m: Msg) {
        Prefs.rawSp(c).edit().putString("auto_url", m.url).putLong("auto_ts", m.ts).apply()
    }

    private fun touch(c: Context) { Prefs.rawSp(c).edit().putLong("auto_checked", System.currentTimeMillis()).apply() }

    /**
     * Читает канал и, если там новый рабочий адрес, принимает его. Блокирующий вызов (не из UI-потока).
     * @param failed адрес, на котором только что случилась сетевая ошибка (null — плановое обновление).
     * @return рабочий адрес или null, если ничего нового/рабочего нет.
     */
    fun refreshBlocking(c: Context, failed: String? = null): String? {
        if (!enabled(c)) return null
        Prefs.rawSp(c).edit().putLong("auto_try", System.currentTimeMillis()).apply()
        return try {
            val body = fetcher(topic)
            touch(c)
            val m = parseBest(body) ?: return null
            // Защита от повтора: не возвращаемся к адресу, подписанному раньше уже принятого.
            if (m.ts < Prefs.rawSp(c).getLong("auto_ts", 0)) return null
            val cur = cached(c)
            when {
                m.url == cur && m.url != failed -> { accept(c, m); m.url }
                !prober(m.url) -> null
                else -> { accept(c, m); m.url }
            }
        } catch (_: Throwable) { null }
    }

    /** Обновление в фоне, не блокирует вызывающего. onDone вызывается в фоновом потоке. */
    fun refreshAsync(c: Context, onDone: ((String?) -> Unit)? = null) {
        val app = c.applicationContext
        if (!enabled(app) || !running.compareAndSet(false, true)) return
        try {
            pool.execute {
                try {
                    val r = refreshBlocking(app)
                    try { onDone?.invoke(r) } catch (_: Throwable) { }
                } finally { running.set(false) }
            }
        } catch (_: Throwable) { running.set(false) }
    }

    /**
     * 2.5.5: плановая/по возобновлению проверка: перечитать канал и, если сидим на запасном, вернуться на основной.
     * Работает и без автоадреса (ручной адрес ↔ Space). onDone — в фоновом потоке.
     */
    fun recheckAsync(c: Context, onDone: ((String?) -> Unit)? = null) {
        val app = c.applicationContext
        if (!running.compareAndSet(false, true)) return
        try {
            pool.execute {
                try {
                    if (enabled(app)) refreshBlocking(app)
                    val r = Servers.preferPrimary(app, force = true)
                    try { onDone?.invoke(r) } catch (_: Throwable) { }
                } catch (_: Throwable) {
                } finally { running.set(false) }
            }
        } catch (_: Throwable) { running.set(false) }
    }

    /** Старт при запуске процесса и повтор каждые REFRESH_MIN минут. */
    fun startPeriodic(c: Context) {
        val app = c.applicationContext
        val h = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                try { recheckAsync(app) } catch (_: Throwable) { }
                h.postDelayed(this, REFRESH_MIN * 60_000)
            }
        }
        h.post(tick)
    }

    /** Строка для настроек: что сейчас используется. */
    fun statusLine(c: Context): String {
        val u = cached(c) ?: return S.t("auto_none")
        return u.removePrefix("https://")
    }
}
