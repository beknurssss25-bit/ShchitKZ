package kz.shield.app

import android.os.Handler
import android.os.Looper
import org.json.JSONObject

/** Шина живых обновлений от CallMonitorService к открытому экрану предупреждения. */
object MonitorBus {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<(JSONObject?) -> Unit>()
    @Volatile var running = false
        private set
    var last: JSONObject? = null
        private set

    // Слушатель (экран) может быть уже закрыт или бросить исключение: одна ошибка не должна ронять процесс.
    private fun notifyAll(j: JSONObject?) = listeners.toList().forEach { try { it(j) } catch (_: Throwable) { } }
    fun setRunning(v: Boolean) = main.post { running = v; notifyAll(last) }
    fun post(j: JSONObject) = main.post { last = j; notifyAll(j) }
    fun reset() = main.post { last = null }
    fun add(l: (JSONObject?) -> Unit) { listeners += l }
    fun remove(l: (JSONObject?) -> Unit) { listeners -= l }
}
