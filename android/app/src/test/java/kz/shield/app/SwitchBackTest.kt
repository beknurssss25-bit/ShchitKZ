package kz.shield.app

import android.content.Context
import android.os.Looper
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** 2.5.5: после ухода на запасной сервер приложение само возвращается на основной (туннель), как только он ожил. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShieldApp::class)
class SwitchBackTest {
    private lateinit var c: Context
    private val topic = "test-topic"

    private fun msg(url: String, ts: Long): String {
        val exp = ts + 3600
        val l = "v2 $url $ts $exp ${AutoServerTest.ecSign(AutoServerTest.pair, topic, url, ts, exp)}"
        return """{"id":"x$ts","time":$ts,"event":"message","topic":"t","message":"$l"}"""
    }

    @Before fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        S.lang = "ru"
        AutoServer.topic = topic; AutoServer.pubKey = AutoServerTest.pub; AutoServer.clock = { AutoServerTest.NOW }
        AutoServer.hostValidator = { it }
        AutoServer.fetcher = { throw IOException("offline") }
        Servers.spaceUrl = ""
        Prefs.setServerUrl(c, ""); Prefs.setAutoServer(c, true)
        Prefs.rawSp(c).edit().remove("auto_url").remove("auto_try").remove("auto_ts").remove("prim_try").commit()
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

    @Test fun revalidateReturnsFromHealthySpaceToHealthyTunnel() {
        TestServer(200).use { space -> TestServer(200).use { tunnel ->
            AutoServer.prober = { true }; Servers.prober = { true }
            Servers.spaceUrl = space.url
            Servers.remember(c, space.url)                       // уходили на запасной, пока туннель лежал
            AutoServer.fetcher = { msg(tunnel.url, 500) }        // в канале — живой туннель
            assertEquals(space.url, Prefs.serverUrl(c))
            assertEquals(tunnel.url, Servers.revalidate(c))
            assertEquals(tunnel.url, Prefs.serverUrl(c))
            assertEquals("tunnel", Servers.lastSource(c))
        } }
    }

    @Test fun staysOnSpaceWhileTunnelStillDead() {
        TestServer(200).use { space -> TestServer(530, "x").use { dead ->
            Servers.spaceUrl = space.url
            AutoServer.prober = { it == space.url }; Servers.prober = { it == space.url }
            Servers.remember(c, space.url)
            AutoServer.fetcher = { msg(dead.url, 500) }
            assertEquals(space.url, Servers.revalidate(c))
            assertEquals("space", Servers.lastSource(c))
        } }
    }

    @Test fun screenRequestSwitchesBackWithoutManualAction() {
        TestServer(200).use { space -> TestServer(200).use { tunnel ->
            Servers.spaceUrl = space.url
            AutoServer.prober = { true }; Servers.prober = { true }
            Prefs.rawSp(c).edit().putString("auto_url", tunnel.url).putLong("auto_try", System.currentTimeMillis()).commit()
            Servers.remember(c, space.url)
            assertEquals(space.url, Prefs.serverUrl(c))
            Api.health(c)                                         // обычный запрос с экрана
            assertEquals(tunnel.url, Prefs.serverUrl(c))
            assertEquals(1, tunnel.hits.get()); assertEquals(0, space.hits.get())
        } }
    }

    @Test fun fastPathProbesPrimaryNoMoreThanEvery45s() {
        TestServer(200).use { space ->
            Servers.spaceUrl = space.url
            val probes = AtomicInteger()
            AutoServer.prober = { probes.incrementAndGet(); it == space.url }; Servers.prober = { AutoServer.prober(it) }
            Prefs.rawSp(c).edit().putString("auto_url", "https://dead-one.trycloudflare.com").putLong("auto_try", System.currentTimeMillis()).commit()
            Servers.remember(c, space.url)
            Servers.preferPrimary(c); Servers.preferPrimary(c); Servers.preferPrimary(c)
            assertEquals(1, probes.get())
            Servers.preferPrimary(c, force = true)
            assertEquals(2, probes.get())
        }
    }

    @Test fun recheckAsyncSwitchesBack() {
        TestServer(200).use { space -> TestServer(200).use { tunnel ->
            Servers.spaceUrl = space.url
            AutoServer.prober = { true }; Servers.prober = { true }
            Prefs.rawSp(c).edit().putString("auto_url", tunnel.url).putLong("auto_try", System.currentTimeMillis()).commit()
            Servers.remember(c, space.url)
            AutoServer.fetcher = { msg(tunnel.url, 600) }
            val done = java.util.concurrent.CountDownLatch(1)
            AutoServer.recheckAsync(c) { done.countDown() }
            assertTrue(done.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(tunnel.url, Prefs.serverUrl(c))
        } }
    }

    private fun texts(v: android.view.View) = v.allViews().filterIsInstance<TextView>().map { it.text.toString() }

    private fun buttons(v: android.view.View) = v.allViews().filterIsInstance<android.widget.Button>().map { it.text.toString() }

    @Test fun fallbackBannerHasRetryButtonAndRetries() {
        TestServer(200, """{"ok":true,"features":{"voice_note":false}}""").use { space ->
            Servers.spaceUrl = space.url
            AutoServer.prober = { it == space.url }; Servers.prober = { AutoServer.prober(it) }
            val a = Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
            val box = LinearLayout(a); a.setContentView(box)
            val retries = AtomicInteger()
            ConnStatus.refresh(a, box) { retries.incrementAndGet() }
            val end = System.currentTimeMillis() + 15000
            while (System.currentTimeMillis() < end && !texts(box).contains(S.t("st_conn_fallback"))) {
                shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(25)
            }
            assertTrue(texts(box).toString(), texts(box).contains(S.t("st_conn_fallback")))
            val btn = box.allViews().filterIsInstance<android.view.View>().firstOrNull {
                it is android.widget.TextView && it.text.toString() == S.t("retry_main") }
            assertTrue("кнопка возврата на основной", btn != null)
            var p: android.view.View? = btn
            while (p != null && !p.hasOnClickListeners()) p = p.parent as? android.view.View
            p!!.performClick()
            assertEquals(1, retries.get())
        }
    }
}
