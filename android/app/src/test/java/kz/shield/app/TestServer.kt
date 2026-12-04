package kz.shield.app

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/** Мини-HTTP-сервер для тестов: на любой запрос отвечает заданным кодом и телом. Считает запросы. */
class TestServer(@Volatile var code: Int = 200, @Volatile var body: String = """{"ok":true}""") : AutoCloseable {
    private val ss = ServerSocket(0)
    val hits = AtomicInteger()
    val port get() = ss.localPort
    val url get() = "http://127.0.0.1:$port"
    @Volatile private var running = true
    /** 2.5.2: задержка ответа (для тестов индикатора «Проверка запущена…»). */
    @Volatile var delayMs: Long = 0

    init {
        Thread({
            while (running) {
                try {
                    val s = ss.accept()
                    Thread { handle(s) }.apply { isDaemon = true }.start()
                } catch (_: Exception) { if (!running) break }
            }
        }, "test-server").apply { isDaemon = true }.start()
    }

    private fun handle(s: Socket) {
        try {
            s.use {
                val r = BufferedReader(InputStreamReader(it.getInputStream()))
                while (true) { val l = r.readLine() ?: break; if (l.isEmpty()) break }
                hits.incrementAndGet()
                if (delayMs > 0) Thread.sleep(delayMs)
                val bytes = body.toByteArray()
                val head = "HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                it.getOutputStream().write(head.toByteArray()); it.getOutputStream().write(bytes); it.getOutputStream().flush()
            }
        } catch (_: Exception) { }
    }

    override fun close() { running = false; try { ss.close() } catch (_: Exception) { } }
}
