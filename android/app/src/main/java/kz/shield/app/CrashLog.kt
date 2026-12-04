package kz.shield.app

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/** Сохраняет необработанное исключение, чтобы показать его при следующем запуске. */
object CrashLog {
    private const val NAME = "last_crash.txt"

    @Volatile var pending: String? = null
        private set

    fun file(c: Context): File = File(c.applicationContext.filesDir, NAME)

    fun install(c: Context) {
        val app = c.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            record(app, error, thread)
            if (prev != null) prev.uncaughtException(thread, error)
            else {
                android.os.Process.killProcess(android.os.Process.myPid())
                System.exit(10)
            }
        }
    }

    fun record(c: Context?, error: Throwable, thread: Thread? = null) {
        val sw = StringWriter()
        sw.append("thread: ${thread?.name ?: Thread.currentThread().name}\n")
        sw.append("${error.javaClass.name}: ${error.message}\n")
        error.printStackTrace(PrintWriter(sw))
        val text = sw.toString()
        pending = text
        try {
            if (c != null) file(c).writeText(text)
        } catch (_: Exception) { /* не роняем ещё раз */ }
        // Звонки, которые обрабатывались в момент сбоя, помечаются в истории как «Сбой».
        try { if (c != null) CallHistory.markFatal(c, text.lineSequence().drop(1).firstOrNull() ?: "") } catch (_: Throwable) { }
    }

    /** Текст для карточки. Файл не удаляет — пока пользователь не скопирует. */
    fun load(c: Context): String? {
        if (pending.isNullOrBlank()) {
            pending = try { if (file(c).exists()) file(c).readText() else null } catch (_: Exception) { null }
        }
        return pending?.ifBlank { null }
    }

    fun clear(c: Context) {
        pending = null
        try { file(c).delete() } catch (_: Exception) { }
    }
}
