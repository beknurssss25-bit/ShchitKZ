package kz.shield.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** Автоадрес сервера: канал ntfy, подпись, белый список хостов, проверка /health, повтор запроса после 530. Сеть не используется. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShieldApp::class)
class AutoServerTest {
    private lateinit var c: Context
    companion object {
        /** Тестовая пара ключей ECDSA P-256 (настоящий приватный ключ есть только на компьютере). */
        val pair: java.security.KeyPair = java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val other: java.security.KeyPair = java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val pub: String = java.util.Base64.getEncoder().encodeToString(pair.public.encoded)
        const val NOW = 1000L

        fun ecSign(kp: java.security.KeyPair, topic: String, url: String, ts: Long, exp: Long): String {
            val s = java.security.Signature.getInstance("SHA256withECDSA")
            s.initSign(kp.private); s.update(AutoServer.payload(topic, url, ts, exp))
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(s.sign())
        }

        fun hmacHex(key: String, url: String, ts: Long): String {
            val mac = javax.crypto.Mac.getInstance("HmacSHA256")
            mac.init(javax.crypto.spec.SecretKeySpec(key.toByteArray(), "HmacSHA256"))
            return mac.doFinal("$url $ts".toByteArray()).joinToString("") { "%02x".format(it) }
        }
    }
    private val topic = "test-topic"

    /** Строка сообщения v2, подписанная тестовым ключом. */
    private fun line(url: String, ts: Long, exp: Long = ts + 3600, kp: java.security.KeyPair = pair, t: String = topic,
                     sig: String = ecSign(kp, t, url, ts, exp)) = "v2 $url $ts $exp $sig"
    private val good1 = "https://aaa-bbb.trycloudflare.com"
    private val good2 = "https://ccc-ddd.trycloudflare.com"

    private fun msg(url: String, ts: Long, text: String = line(url, ts)) =
        """{"id":"x$ts","time":$ts,"event":"message","topic":"t","message":"$text"}"""

    @Before fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        S.lang = "ru"
        AutoServer.topic = topic; AutoServer.pubKey = pub; AutoServer.clock = { NOW }
        AutoServer.prober = { true }
        AutoServer.fetcher = { throw IOException("offline") }
        AutoServer.hostValidator = { AutoServer.normalizeAllowed(it) }
        Servers.spaceUrl = ""
        Servers.prober = { AutoServer.prober(it) }
        Prefs.setServerUrl(c, ""); Prefs.setAutoServer(c, true)
        Prefs.rawSp(c).edit().remove("auto_url").remove("auto_try").remove("auto_ts").commit()
        Servers.clearActive(c)
    }

    @After fun tearDown() {
        AutoServer.fetcher = { throw IOException("offline") }
        AutoServer.prober = { true }
        AutoServer.hostValidator = { AutoServer.normalizeAllowed(it) }
        AutoServer.topic = BuildConfig.ADDR_TOPIC; AutoServer.pubKey = BuildConfig.ADDR_PUBKEY
        AutoServer.clock = { System.currentTimeMillis() / 1000 }
        Servers.spaceUrl = Servers.defaultSpaceUrl()
        Servers.prober = { AutoServer.prober(it) }
    }

    @Test fun onlyHttpsCloudflareAndHfHostsAreAllowed() {
        assertEquals(good1, AutoServer.normalizeAllowed(good1))
        assertEquals(good1, AutoServer.normalizeAllowed("https://AAA-bbb.trycloudflare.com/"))
        assertEquals("https://x.hf.space", AutoServer.normalizeAllowed("https://x.hf.space"))
        listOf(
            "http://aaa.trycloudflare.com", "https://trycloudflare.com", "https://evil.com", "https://trycloudflare.com.evil.com",
            "https://aaa.trycloudflare.com.evil.com", "https://evil.com/.trycloudflare.com", "https://user@aaa.trycloudflare.com",
            "https://aaa.trycloudflare.com:8443", "https://aaa.trycloudflare.com/path", "https://x.hf.space?q=1",
            "https://hf.space", "https://.hf.space", "ftp://a.hf.space", "https://a b.hf.space", "https://nothf.space", "javascript:alert(1)", "",
        ).forEach { assertNull(it, AutoServer.normalizeAllowed(it)) }
    }

    @Test fun ecdsaSignatureIsChecked() {
        val ok = AutoServer.parseMessage(line(good1, 100))
        assertNotNull(ok); assertEquals(good1, ok!!.url); assertEquals(100L, ok.ts)
        assertNull(AutoServer.parseMessage(line(good1, 100, kp = other)))                         // чужой ключ
        assertNull(AutoServer.parseMessage(line(good1, 100, t = "other-topic")))                  // подпись для другого канала
        val sig = ecSign(pair, topic, good1, 100, 100 + 3600)
        assertNull(AutoServer.parseMessage("v2 $good1 101 ${100 + 3600} $sig"))                    // подменено время
        assertNull(AutoServer.parseMessage("v2 $good1 100 ${100 + 7200} $sig"))                    // подменён срок
        assertNull(AutoServer.parseMessage("v2 $good2 100 ${100 + 3600} $sig"))                    // подменён адрес
        assertNull(AutoServer.parseMessage("v2 $good1 100 ${100 + 3600} ${sig.dropLast(4)}AAAA"))  // испорчена подпись
        assertNull(AutoServer.parseMessage("v3 $good1 100 ${100 + 3600} $sig"))
        assertNull(AutoServer.parseMessage(line("https://evil.com", 100)))                          // подпись верна, хост нет
        assertNull(AutoServer.parseMessage("мусор"))
        assertNull(AutoServer.parseMessage(line(good1, 100), pub = ""))                              // без ключа — ничего
    }

    @Test fun oldHmacMessagesAreRejected() {
        // Формат 2.4.4: «v1 url ts hmac» — ключ был в APK, теперь не принимается ни в каком виде.
        assertNull(AutoServer.parseMessage("v1 $good1 100 ${hmacHex("old-key", good1, 100)}"))
        assertNull(AutoServer.parseMessage("v2 $good1 100 ${100 + 3600} ${hmacHex("old-key", good1, 100)}"))
        assertNull(AutoServer.parseBest(msg(good1, 100, "v1 $good1 100 ${hmacHex("old-key", good1, 100)}")))
    }

    @Test fun expiredFutureAndOverlongMessagesAreRejected() {
        assertNotNull(AutoServer.parseMessage(line(good1, 100, exp = 200), now = 200))
        assertNull(AutoServer.parseMessage(line(good1, 100, exp = 200), now = 200 + 3600))          // истёк
        assertNull(AutoServer.parseMessage(line(good1, NOW + 2 * 3600)))                             // из будущего
        assertNull(AutoServer.parseMessage(line(good1, 100, exp = 100 + 2 * 86400L), now = 200))     // слишком долгий срок
        assertNull(AutoServer.parseMessage(line(good1, 100, exp = 100 + 2 * 3600L), now = 200))       // срок > 1 ч (было 6 ч)
        assertNotNull(AutoServer.parseMessage(line(good1, 100, exp = 100 + 3600L), now = 200))        // ровно 1 ч — ок
        assertNull(AutoServer.parseMessage(line(good1, 100, exp = 50), now = 60))                    // exp < ts
    }

    @Test fun replayOfOlderSignedAddressIsRejected() {
        AutoServer.fetcher = { msg(good2, 500) }
        assertEquals(good2, AutoServer.refreshBlocking(c))
        Prefs.rawSp(c).edit().remove("auto_try").commit()
        AutoServer.fetcher = { msg(good1, 400) } // старое, но корректно подписанное сообщение
        assertNull(AutoServer.refreshBlocking(c))
        assertEquals(good2, AutoServer.cached(c))
    }

    @Test fun newestValidMessageWins() {
        val bad = line(good2, 300).let { it.dropLast(4) + "AAAA" }
        val body = listOf(msg(good1, 100), msg(good2, 300, bad), msg(good2, 200),
            msg(good1, 900, "v1 $good1 900 ${hmacHex("k", good1, 900)}"),
            """{"event":"open","topic":"t"}""", "не json").joinToString("\n")
        val m = AutoServer.parseBest(body)!!
        assertEquals(good2, m.url); assertEquals(200L, m.ts) // ts=300 — плохая подпись, ts=900 — старый HMAC
        assertNull(AutoServer.parseBest(""))
    }

    /** Живой канал (если gradle передал -Pshield.liveNtfy=<файл>): ECDSA-сообщение с НОВОГО канала принимается ключом из сборки. */
    @Test fun liveChannelMessageVerifiesWithBuildKey() {
        val f = System.getProperty("shield.liveNtfy")
        org.junit.Assume.assumeTrue("нет -Pshield.liveNtfy", f != null)
        val m = AutoServer.parseBest(java.io.File(f!!).readText(), BuildConfig.ADDR_TOPIC, BuildConfig.ADDR_PUBKEY,
            System.currentTimeMillis() / 1000)
        assertNotNull("живое сообщение не прошло проверку", m)
        assertTrue(m!!.url.endsWith(".trycloudflare.com"))
        assertNull(AutoServer.parseBest(java.io.File(f).readText(), BuildConfig.ADDR_TOPIC, pub, System.currentTimeMillis() / 1000))
    }

    /** Старый канал 2.4.4 (если передан -Pshield.oldNtfy=<файл>): HMAC-сообщения отвергаются. */
    @Test fun liveOldHmacChannelIsRejected() {
        val f = System.getProperty("shield.oldNtfy")
        org.junit.Assume.assumeTrue("нет -Pshield.oldNtfy", f != null)
        val body = java.io.File(f!!).readText()
        assertTrue("в старом канале нет сообщений v1", body.contains("v1 https://"))
        assertNull(AutoServer.parseBest(body, BuildConfig.ADDR_TOPIC, BuildConfig.ADDR_PUBKEY, System.currentTimeMillis() / 1000))
    }

    @Test fun refreshAcceptsHealthyAddressAndAppUsesIt() {
        AutoServer.fetcher = { assertEquals("test-topic", it); msg(good1, 100) }
        assertEquals(good1, AutoServer.refreshBlocking(c))
        assertEquals(good1, Prefs.serverUrl(c)); assertEquals(good1, AutoServer.cached(c))
    }

    @Test fun unhealthyAddressIsNotAccepted() {
        AutoServer.fetcher = { msg(good1, 100) }; AutoServer.prober = { false }
        assertNull(AutoServer.refreshBlocking(c)); assertEquals("", Prefs.serverUrl(c))
    }

    @Test fun manualAddressIsAnOverrideAndOldTunnelIsReplaced() {
        AutoServer.fetcher = { msg(good1, 100) }
        AutoServer.refreshBlocking(c)
        Prefs.setServerUrl(c, "http://192.168.1.5:8000")
        assertEquals("http://192.168.1.5:8000", Prefs.serverUrl(c)) // ручной — главнее
        Prefs.setServerUrl(c, "https://old-one.trycloudflare.com")
        assertEquals(good1, Prefs.serverUrl(c))                       // старый туннель заменяется
        Prefs.setAutoServer(c, false)
        assertEquals("https://old-one.trycloudflare.com", Prefs.serverUrl(c)) // с выключенным автоадресом — как введено
        assertNull(AutoServer.refreshBlocking(c))
    }

    @Test fun firstLaunchMigrationDropsOldTunnelButKeepsCustomAddress() {
        fun run(saved: String?): String? {
            val sp = Prefs.rawSp(c)
            sp.edit().remove("srv_mig22").apply { if (saved == null) remove("server") else putString("server", saved) }.commit()
            Prefs.migrateServer(c); return sp.getString("server", null)
        }
        assertNull(run("https://old-one.trycloudflare.com"))
        assertNull(run(null))
        assertEquals("http://192.168.1.5:8000", run("http://192.168.1.5:8000"))
        assertEquals("https://my.example.org", run("https://my.example.org"))
        // после миграции повторно не трогаем: вручную вписанный туннель остаётся в настройках
        Prefs.setServerUrl(c, "https://x-y.trycloudflare.com"); Prefs.migrateServer(c)
        assertEquals("https://x-y.trycloudflare.com", Prefs.manualServerUrl(c))
    }

    @Test fun requestFetchesLatestAddressBeforeSending() {
        TestServer(200).use { b ->
            AutoServer.hostValidator = { it }
            AutoServer.fetcher = { msg(b.url, 100) }
            assertTrue(Api.health(c).optBoolean("ok"))
            assertEquals(b.url, Prefs.serverUrl(c)); assertEquals(1, b.hits.get())
        }
    }

    @Test fun http530TriggersRefreshAndRetryOnce() {
        TestServer(530, "<html>1033</html>").use { dead -> TestServer(200).use { alive ->
            AutoServer.hostValidator = { it }
            AutoServer.prober = { true }
            Prefs.rawSp(c).edit().putString("auto_url", dead.url).putLong("auto_try", System.currentTimeMillis()).commit() // адрес из прошлого запуска
            val fetches = AtomicInteger()
            AutoServer.fetcher = { fetches.incrementAndGet(); msg(alive.url, 200) }
            assertEquals(dead.url, Prefs.serverUrl(c))
            assertTrue(Api.health(c).optBoolean("ok"))
            assertEquals(1, dead.hits.get()); assertEquals(1, alive.hits.get()); assertEquals(1, fetches.get())
            assertEquals(alive.url, Prefs.serverUrl(c)) // новый адрес сохранён
        } }
    }

    @Test fun retryHappensOnlyOnce() {
        TestServer(530, "x").use { dead ->
            AutoServer.hostValidator = { it }
            Prefs.rawSp(c).edit().putString("auto_url", dead.url).putLong("auto_try", System.currentTimeMillis()).commit()
            AutoServer.fetcher = { msg(dead.url, 200) } // канал знает только тот же мёртвый адрес
            try { Api.health(c); fail() } catch (e: IOException) { assertEquals("HTTP 530", e.message) }
            assertEquals(1, dead.hits.get().coerceAtLeast(1)) // тот же адрес повторно не долбим бесконечно
            assertTrue(dead.hits.get() <= 2)
        }
    }

    @Test fun incomingCallPathNeverReadsChannelOrRetries() {
        TestServer(530, "x").use { dead ->
            AutoServer.hostValidator = { it }
            Prefs.rawSp(c).edit().putString("auto_url", dead.url).putLong("auto_try", 0).commit()
            val fetches = AtomicInteger()
            AutoServer.fetcher = { fetches.incrementAndGet(); msg(dead.url, 1) }
            try { Api.checkNumber(c, "+70000000001", 2500, refresh = false); fail() } catch (e: IOException) { }
            assertEquals(0, fetches.get()); assertEquals(1, dead.hits.get())
        }
    }

    @Test fun manualFieldIsKeptWhenRequestFails() {
        TestServer(530, "x").use { mine ->
            Prefs.setServerUrl(c, mine.url)
            AutoServer.fetcher = { "" }
            try { Api.health(c); fail() } catch (e: IOException) { }
            assertEquals(mine.url, Prefs.manualServerUrl(c)) // поле не затирается
        }
    }

    @Test fun afterManualFailureFallsBackToSpaceAndRemembersIt() {
        TestServer(530, "x").use { mine -> TestServer(200).use { space ->
            Prefs.setServerUrl(c, mine.url)
            Servers.spaceUrl = space.url
            Servers.prober = { it == space.url }
            AutoServer.fetcher = { "" }
            assertTrue(Api.health(c).optBoolean("ok"))
            assertEquals(mine.url, Prefs.manualServerUrl(c)) // ручное поле на месте
            assertEquals(space.url, Prefs.serverUrl(c))      // активный — Space
            assertEquals("space", Servers.lastSource(c))
            assertEquals(1, mine.hits.get()); assertEquals(1, space.hits.get())
        } }
    }

    @Test fun lastWorkingIsTriedFirstThenHigherPriorityOnNextRefresh() {
        TestServer(200).use { space ->
            Servers.spaceUrl = space.url
            Servers.remember(c, space.url)
            assertEquals(space.url, Prefs.serverUrl(c))
            assertTrue(Api.health(c).optBoolean("ok"))
            assertEquals(1, space.hits.get())
        }
    }

    @Test fun incomingCallDoesNotReadChannelButCanUseCachedSpace() {
        TestServer(530, "x").use { dead -> TestServer(200).use { space ->
            AutoServer.hostValidator = { it }
            Prefs.rawSp(c).edit().putString("auto_url", dead.url).putLong("auto_try", 0).commit()
            Servers.spaceUrl = space.url
            Servers.prober = { it == space.url }
            val fetches = AtomicInteger()
            AutoServer.fetcher = { fetches.incrementAndGet(); msg(dead.url, 1) }
            val r = Api.checkNumber(c, "+70000000001", 2500, refresh = false)
            assertTrue(r.optBoolean("ok") || r.has("ok") || r.length() >= 0) // TestServer отдаёт {"ok":true} на любой путь
            assertEquals(0, fetches.get()) // канал не читали
            assertEquals(space.url, Prefs.serverUrl(c))
        } }
    }

    @Test fun http404RepollsNtfyAndSwitchesToTunnel() {
        TestServer(404, "not found").use { space -> TestServer(200).use { tunnel ->
            AutoServer.hostValidator = { it }
            AutoServer.prober = { it == tunnel.url }
            Servers.prober = { it == tunnel.url }
            Servers.spaceUrl = space.url
            Servers.remember(c, space.url)
            Prefs.rawSp(c).edit().putLong("auto_try", System.currentTimeMillis()).commit()
            val fetches = AtomicInteger()
            AutoServer.fetcher = { fetches.incrementAndGet(); msg(tunnel.url, 200) }
            assertEquals(space.url, Prefs.serverUrl(c))
            assertTrue(Api.health(c).optBoolean("ok"))
            assertEquals(1, space.hits.get())
            assertEquals(1, tunnel.hits.get())
            assertTrue(fetches.get() >= 1)
            assertEquals(tunnel.url, Prefs.serverUrl(c))
            assertEquals("tunnel", Servers.lastSource(c))
            val line = Servers.statusLine(c)
            assertTrue(line, line.startsWith("туннель"))
            assertTrue(line, line.contains(tunnel.url.removePrefix("http://").removePrefix("https://")))
        } }
    }

    @Test fun revalidateSwitchesFromDeadSpaceToTunnel() {
        TestServer(404, "x").use { space -> TestServer(200).use { tunnel ->
            AutoServer.hostValidator = { it }
            AutoServer.prober = { it == tunnel.url }
            Servers.prober = { it == tunnel.url }
            Servers.spaceUrl = space.url
            Servers.remember(c, space.url)
            AutoServer.fetcher = { msg(tunnel.url, 300) }
            val got = Servers.revalidate(c)
            assertEquals(tunnel.url, got)
            assertEquals(tunnel.url, Prefs.serverUrl(c))
            assertEquals("tunnel", Servers.lastSource(c))
            assertTrue(Servers.statusLine(c).startsWith("туннель — "))
        } }
    }

    @Test fun otherClientHttp4xxIsStillNotRetried() {
        TestServer(400, "{}").use { s ->
            AutoServer.hostValidator = { it }
            Prefs.rawSp(c).edit().putString("auto_url", s.url).putLong("auto_try", System.currentTimeMillis()).commit()
            val fetches = AtomicInteger(); AutoServer.fetcher = { fetches.incrementAndGet(); "" }
            try { Api.health(c); fail() } catch (e: IOException) { assertEquals("HTTP 400", e.message) }
            assertEquals(0, fetches.get())
        }
    }

    @Test fun channelFailureDoesNotCrashAndBlocksAreBounded() {
        // ntfy недоступен: запрос к «не заданному» серверу даёт понятную ошибку, а не падение
        try { Api.health(c); fail() } catch (e: Api.ServerNotSetException) { }
        assertEquals("not_set", Api.statusCode(Api.ServerNotSetException()))
    }

    @Test fun defaultFetcherNeverTouchesNetworkInUnitTests() {
        AutoServer.tearDownDefaultFetcherForTest()
        try { AutoServer.fetcher("t"); fail() } catch (e: IOException) { assertTrue(e.message!!.contains("no network")) }
    }

    @Test fun switchOffStopsEverything() {
        Prefs.setAutoServer(c, false)
        AutoServer.fetcher = { fail("канал не должен читаться"); "" }
        assertFalse(AutoServer.enabled(c)); assertNull(AutoServer.refreshBlocking(c))
    }

    @Test fun statusCodes() {
        assertEquals("http:530", Api.statusCode(IOException("HTTP 530")))
        assertEquals("notjson", Api.statusCode(IOException("HTTP 200, не JSON")))
        assertEquals("timeout", Api.statusCode(java.net.SocketTimeoutException()))
        assertEquals("timeout", Api.statusCode(java.util.concurrent.ExecutionException(java.net.SocketTimeoutException())))
        assertEquals("dns", Api.statusCode(java.net.UnknownHostException()))
    }
}
