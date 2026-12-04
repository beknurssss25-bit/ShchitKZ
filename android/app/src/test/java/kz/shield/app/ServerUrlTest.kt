package kz.shield.app

import android.content.Context
import android.util.Xml
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

/**
 * Регрессия: адрес вида http://192.168.1.5:8000 (ноутбук в той же Wi-Fi) должен сохраняться,
 * а http-трафик не должен блокироваться network_security_config (раньше cleartext был разрешён
 * только для 10.0.2.2/localhost — из-за этого сохранение «как будто» срабатывало, а запросы падали).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ServerUrlTest {

    private lateinit var c: Context

    @Before
    fun setUp() {
        c = ApplicationProvider.getApplicationContext()
        Servers.spaceUrl = Servers.defaultSpaceUrl()
        Prefs.setServerUrl(c, "")
        Servers.clearActive(c)
    }

    @Test
    fun defaultIsEmpty() {
        assertEquals("", BuildConfig.DEFAULT_SERVER)
        assertEquals("", Prefs.serverUrl(c))
        assertTrue(Prefs.serverIsPlaceholder(c))
    }

    @Test
    fun lanIpWithoutSchemeGetsHttp() {
        assertEquals("http://192.168.1.5:8000", ServerUrl.normalize("192.168.1.5:8000"))
        assertEquals("http://192.168.1.5:8000", ServerUrl.normalize("  http://192.168.1.5:8000/  "))
    }

    @Test
    fun domainWithoutSchemeGetsHttps() {
        assertEquals("https://user-shield-kz.hf.space", ServerUrl.normalize("user-shield-kz.hf.space"))
        assertEquals("https://user-shield-kz.hf.space", ServerUrl.normalize("https://user-shield-kz.hf.space/"))
    }

    @Test
    fun saveLanHttpSucceedsAndPersists() {
        // Именно этот адрес система раньше резала как cleartext (не 10.0.2.2).
        assertTrue(Prefs.setServerUrl(c, "http://192.168.1.5:8000"))
        assertEquals("http://192.168.1.5:8000", Prefs.serverUrl(c))
        assertFalse(Prefs.serverIsPlaceholder(c))
    }

    @Test
    fun emptySaveClearsAddress() {
        Prefs.setServerUrl(c, "http://192.168.1.5:8000")
        assertTrue(Prefs.setServerUrl(c, "  "))
        assertEquals("", Prefs.serverUrl(c))
        assertTrue(Prefs.serverIsPlaceholder(c))
    }

    @Test
    fun invalidUrlIsRejectedAndPreviousKept() {
        Prefs.setServerUrl(c, "http://192.168.1.5:8000")
        assertFalse(Prefs.setServerUrl(c, "это не адрес"))
        assertFalse(Prefs.setServerUrl(c, "ftp://example.com"))
        assertFalse(Prefs.setServerUrl(c, "http://"))
        assertEquals("http://192.168.1.5:8000", Prefs.serverUrl(c))
    }

    @Test
    fun apiWithoutServerThrowsGracefully() {
        Prefs.setServerUrl(c, "")
        try {
            Api.health(c)
            fail("ожидался ServerNotSetException")
        } catch (_: Api.ServerNotSetException) {
            // ok
        }
    }

    @Test
    fun trycloudflareHostIsValid() {
        val u = "https://verde-los-loading-surprise.trycloudflare.com"
        assertEquals(u, ServerUrl.normalize(u))
        assertEquals(u, ServerUrl.normalize("$u/"))
        assertTrue(Prefs.setServerUrl(c, u))
        assertEquals(u, Prefs.serverUrl(c))
        assertFalse(Prefs.serverIsPlaceholder(c))
    }

    private fun baseCleartext(parser: XmlPullParser): Boolean? {
        var v: Boolean? = null
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "base-config") {
                for (i in 0 until parser.attributeCount) {
                    val name = parser.getAttributeName(i)
                    if (name == "cleartextTrafficPermitted" || name.endsWith("cleartextTrafficPermitted")) {
                        v = parser.getAttributeValue(i).toBoolean()
                    }
                }
            }
            event = parser.next()
        }
        return v
    }

    /** Debug-сборка (её и гоняют юнит-тесты): http для ноутбука в Wi-Fi не блокируется. */
    @Test
    fun debugBuildAllowsCleartextForLanDemo() {
        assertTrue(BuildConfig.DEBUG)
        assertEquals("debug: base-config/@cleartextTrafficPermitted должен быть true (демо по Wi-Fi)",
            true, baseCleartext(c.resources.getXml(R.xml.network_security_config)))
    }

    /** Release-сборка (src/main/res/xml): только https, http лишь для localhost/эмулятора. */
    @Test
    fun releaseConfigIsHttpsOnly() {
        val f = listOf("src/main/res/xml/network_security_config.xml", "app/src/main/res/xml/network_security_config.xml")
            .map { java.io.File(it) }.first { it.exists() }
        val p = Xml.newPullParser()
        p.setInput(f.reader())
        assertEquals(false, baseCleartext(p))
        val text = f.readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        listOf("192.168", "0.0.0.0", "includeSubdomains=\"true\"").forEach { assertFalse(it, text.contains(it)) }
        val m = java.io.File(f.parentFile!!.parentFile!!.parentFile!!, "AndroidManifest.xml").readText()
        assertFalse("usesCleartextTraffic не должен включать http глобально", m.contains("usesCleartextTraffic=\"true\""))
    }

    /** http-адрес допустим только в локальной сети; в интернет — только https. */
    @Test
    fun httpOnlyForPrivateLanAddresses() {
        listOf("http://192.168.1.5:8000", "http://10.0.0.7:8000", "http://172.16.0.2", "http://172.31.255.1:8000",
            "http://127.0.0.1:8000", "http://localhost:8000", "http://10.0.2.2:8000").forEach { assertEquals(it, ServerUrl.normalize(it)) }
        listOf("http://8.8.8.8:8000", "http://172.32.0.1", "http://172.15.0.1", "http://example.com", "http://aaa.trycloudflare.com",
            "http://user-shield.hf.space", "http://192.169.1.1").forEach { assertNull(it, ServerUrl.normalize(it)) }
        assertEquals("https://8.8.8.8:8000", ServerUrl.normalize("8.8.8.8:8000")) // без схемы и не LAN — https
        assertFalse(Prefs.setServerUrl(c, "http://example.com"))
        // старый сохранённый http-адрес вне LAN (до 2.4.5) больше не используется
        Prefs.rawSp(c).edit().putString("server", "http://example.com").commit()
        assertEquals("", Prefs.manualServerUrl(c))
    }
}
