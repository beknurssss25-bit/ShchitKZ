package kz.shield.app

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Нажатие «Проверить соединение» не должно закрывать приложение
 * при 200 JSON, HTML от Cloudflare, таймауте и неизвестном хосте.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShieldApp::class)
class SettingsConnectionTest {

    /** code==0 means accept the TCP connection but never answer (timeout). */
    private val payload = AtomicReference(Pair(200, """{"ok":true}"""))
    private val running = AtomicBoolean(false)
    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null

    @Before
    fun setUp() {
        S.lang = "ru"
        ShadowToast.reset()
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        Servers.spaceUrl = ""
        AutoServer.fetcher = { throw java.io.IOException("offline") }
        AutoServer.prober = { true }
        Prefs.setAutoServer(ctx, false) // проверяем именно введённый адрес, без запаса
        Prefs.setServerUrl(ctx, "")
        Servers.clearActive(ctx)
        CrashLog.clear(ctx)
        val ss = ServerSocket(0)
        server = ss
        running.set(true)
        acceptThread = Thread({
            while (running.get()) {
                try {
                    val sock = ss.accept()
                    Thread { handle(sock) }.start()
                } catch (_: Exception) {
                    if (running.get()) break
                }
            }
        }, "test-http").also { it.isDaemon = true; it.start() }
    }

    private fun handle(sock: Socket) {
        try {
            sock.soTimeout = 15_000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }
            val (code, body) = payload.get()
            if (code == 0) {
                Thread.sleep(20_000)
                return
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            val type = if (body.trimStart().startsWith("{")) "application/json" else "text/html; charset=utf-8"
            val resp = "HTTP/1.1 $code TEST\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
            val out = sock.getOutputStream()
            out.write(resp.toByteArray(Charsets.US_ASCII))
            out.write(bytes)
            out.flush()
        } catch (_: Exception) {
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    @After
    fun tearDown() {
        running.set(false)
        try { server?.close() } catch (_: Exception) {}
        acceptThread?.interrupt()
        Servers.spaceUrl = Servers.defaultSpaceUrl()
    }

    private fun base(): String = "http://127.0.0.1:${server!!.localPort}"

    private fun walk(v: View, out: MutableList<View> = mutableListOf()): List<View> {
        out.add(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), out)
        return out
    }

    private fun clickTest(url: String, waitMs: Long = 12_000): String? {
        ShadowToast.reset()
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val views = walk(a.window.decorView)
        val input = views.filterIsInstance<EditText>().first()
        input.setText(url)
        val btn = views.filterIsInstance<MaterialButton>().first { it.text.toString() == S.t("test_conn") }
        btn.performClick()
        val deadline = System.currentTimeMillis() + waitMs
        var toast: String? = ShadowToast.getTextOfLatestToast()?.toString()
        while (toast.isNullOrEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(40)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            toast = ShadowToast.getTextOfLatestToast()?.toString()
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        a.finish()
        return ShadowToast.getTextOfLatestToast()?.toString()
    }

    @Test
    fun verdeHostSavesWithoutThrowing() {
        val u = "https://verde-los-loading-surprise.trycloudflare.com"
        assertEquals(u, ServerUrl.normalize("$u/"))
        val c = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(Prefs.setServerUrl(c, u))
        assertEquals(u, Prefs.serverUrl(c))
    }

    @Test
    fun healthOkShowsServerResponds() {
        payload.set(200 to """{"ok":true,"models":{}}""")
        val toast = clickTest(base())
        assertEquals(S.t("conn_ok"), toast)
        assertTrue(toast!!.contains("отвечает"))
    }

    @Test
    fun html403DoesNotCrashAndShowsError() {
        payload.set(403 to "<!doctype html><html><body>error code: 1020 Cloudflare</body></html>")
        val toast = clickTest(base())
        assertNotNull(toast)
        assertFalse("приложение не должно падать: $toast", toast == null)
        assertTrue(toast!!.startsWith("Сервер не отвечает"))
        assertTrue(toast.contains("HTTP 403"))
    }

    @Test
    fun html530CloudflareDoesNotCrash() {
        payload.set(530 to "<!doctype html><title>Error 1033</title><body>error code: 1033</body>")
        val toast = clickTest(base())
        assertNotNull(toast)
        assertTrue(toast!!.startsWith("Сервер не отвечает"))
        assertTrue(toast.contains("HTTP 530"))
    }

    @Test
    fun jsonExceptionOnHtml200DoesNotCrash() {
        payload.set(200 to "<!doctype html><html>Cloudflare challenge</html>")
        val toast = clickTest(base())
        assertNotNull(toast)
        assertTrue(toast!!.startsWith("Сервер не отвечает"))
        assertTrue(toast.contains("не JSON") || toast.contains("JSON"))
    }

    @Test
    fun timeoutDoesNotCrash() {
        payload.set(0 to "slow")
        val toast = clickTest(base())
        assertNotNull(toast)
        assertTrue(toast!!.startsWith("Сервер не отвечает"))
        assertTrue(toast.contains("таймаут"))
    }

    @Test
    fun unknownHostDoesNotCrash() {
        val toast = clickTest("https://no-such-host-shield-kz.invalid")
        assertNotNull(toast)
        assertTrue(toast!!.startsWith("Сервер не отвечает"))
        assertTrue(toast.contains("хоста") || toast.contains("UnknownHost") || toast.contains("не отвечает"))
    }

    @Test
    fun formatHelperDoesNotThrowOnBadPercents() {
        val s = S.f("drops_tips")
        assertTrue(s.contains("карт"))
        val err = S.f("conn_fail", "HTTP 530 (50% page)")
        assertTrue(err.contains("530"))
        val net = S.f("net_error", "JSONException")
        assertTrue(net.contains("JSONException"))
    }

    @Test
    fun crashLogSurvivesAndClears() {
        val c = ApplicationProvider.getApplicationContext<android.content.Context>()
        CrashLog.record(c, RuntimeException("boom-test"), Thread.currentThread())
        val text = CrashLog.load(c)
        assertNotNull(text)
        assertTrue(text!!.contains("boom-test"))
        assertTrue(CrashLog.file(c).exists())
        CrashLog.clear(c)
        assertTrue(CrashLog.load(c).isNullOrBlank())
    }
}
