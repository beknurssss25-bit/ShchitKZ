package kz.shield.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Проверка входящего на этапе звонка (ещё идёт гудок).
 *
 * 1) Локальные метки (чёрный/белый список) — как раньше, без сети.
 * 2) Локальный классификатор номера (< 50 мс, без сети) считает признаки,
 *    но на экран они не выводятся, пока не придут ОБА ответа сервера — Getcontact и /check-number
 *    (с 2.5.0 запросы идут параллельно для КАЖДОГО неопознанного номера) — либо не истечёт таймаут ~4,5 с.
 *    Приоритет (с 2.5.0): настоящий ответ Getcontact (ok + метки) решает итог; нет ответа, пустой ответ или нет ключа
 *    JOJ_API_KEY на сервере — тихо решает база сервера (/check-number), без текста об ошибке Getcontact.
 * 3) Пока проверка идёт, показывается нейтральный поиск «Проверка номера…».
 *    Метка («Мошенник», «Одноразовый номер» и т.п.) — только после результата.
 *    Локальный чёрный список — сразу, без ожидания сети.
 *
 * CallScreeningService должен ответить системе ДО сети (лимит ~5 с).
 * Автосброс только по локальному чёрному списку; оценка риска звонок не отклоняет.
 */
object IncomingCallGuard {
    private val pool = Executors.newCachedThreadPool()
    private const val DEDUP_MS = 60_000L
    const val GC_TIMEOUT_MS = 3000
    const val CHECK_TIMEOUT_MS = 2500

    data class Snapshot(
        val number: String,
        val hid: Long,
        val risk: NumberRisk.Result,
        val hour: Int,
        val reports: Int? = null,
        val reportThreshold: Int = 3,
        val isSpam: Boolean = false,
        val serverMessage: String? = null,
        /** 2.4.7: «Одноразовый номер» по ответу сервера (только отображение). */
        val disposable: DisposableNumbers.Info? = null,
        val serverStatus: String = "pending",
        val getcontactMessage: String? = null,
        val getcontactOk: Boolean? = null,
        val getcontactHighRisk: Boolean? = null,
        val firedGetcontact: Boolean = false,
        /** 2.5.0: метки Getcontact (пусто — «ничего не вернул», тогда решает база сервера). */
        val getcontactTags: List<String> = emptyList(),
        /** Момент начала проверки — для секундомера на экране и в уведомлении. */
        val checkStartMs: Long = 0L,
    )

    /** Для тестов: подмена сетевых вызовов. null = прод (Api). */
    @Volatile var checkNumberFn: ((Context, String) -> JSONObject)? = null
    @Volatile var checkGetcontactFn: ((Context, String) -> JSONObject)? = null
    @Volatile var hourFn: (() -> Int)? = null
    @Volatile var contactFn: ((Context, String) -> Boolean)? = null
    /** false в тестах: сетевые шаги выполняются синхронно в том же потоке. */
    @Volatile var async: Boolean = true

    private val lock = Any()
    private var lastKey: String? = null
    private var lastAt = 0L
    private val current = AtomicReference<Snapshot?>(null)
    @Volatile private var lastLocal: NumberCheck.Verdict? = null
    private val listeners = CopyOnWriteArrayList<(Snapshot?) -> Unit>()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "shield-number-check").apply { isDaemon = true }
    }
    @Volatile private var timeoutTask: ScheduledFuture<*>? = null

    fun resetForTests() {
        timeoutTask?.cancel(false)
        timeoutTask = null
        synchronized(lock) { lastKey = null; lastAt = 0L }
        current.set(null)
        lastLocal = null
        listeners.clear()
        checkNumberFn = null
        checkGetcontactFn = null
        hourFn = null
        contactFn = null
        async = true
        FinishCue.resetForTests()
        ContactsLookup.resetForTests()
    }

    fun lastSnapshot(): Snapshot? = current.get()

    fun addListener(l: (Snapshot?) -> Unit) { listeners.add(l) }
    fun removeListener(l: (Snapshot?) -> Unit) { listeners.remove(l) }

    /** Для тестов и сторожа: если проверка ещё не закончена — показать итог по таймауту. */
    fun expire(c: Context) {
        val cur = current.get() ?: return
        if (NumberCheckUi.isSettled(cur)) return
        merge(c) { snap ->
            if (NumberCheckUi.isSettled(snap)) snap
            else snap.copy(
                serverStatus = if (snap.serverStatus == "pending") "timeout" else snap.serverStatus,
                // 2.5.7: сервер не ответил за отведённое время — номер из снимка базы жалоб всё равно показываем
                reports = snap.reports ?: offlineHit(c, snap)?.reports,
                reportThreshold = if (snap.reports == null) (offlineHit(c, snap)?.threshold ?: snap.reportThreshold) else snap.reportThreshold,
                isSpam = snap.isSpam || (snap.serverStatus == "pending" && offlineHit(c, snap)?.isSpam == true),
                serverMessage = snap.serverMessage ?: offlineHit(c, snap)?.message(),
                getcontactOk = snap.getcontactOk ?: if (snap.firedGetcontact) false else snap.getcontactOk,
                getcontactMessage = snap.getcontactMessage
                    ?: if (snap.firedGetcontact) S.t("gc_unavailable") else snap.getcontactMessage,
            )
        }
    }

    private fun offlineHit(c: Context, snap: Snapshot): OfflineSpam.Hit? =
        if (snap.serverStatus != "pending") null else try { OfflineSpam.lookup(c, snap.number) } catch (_: Throwable) { null }

    private fun armTimeout(c: Context) {
        timeoutTask?.cancel(false)
        val task = Runnable {
            try { expire(c) } catch (_: Throwable) { }
        }
        if (!async) {
            // В тестах сеть уже завершилась синхронно; таймер не нужен.
            if (current.get()?.let { NumberCheckUi.isSettled(it) } == true) return
            task.run()
            return
        }
        timeoutTask = scheduler.schedule(task, NumberCheckUi.TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun go(block: () -> Unit) {
        if (async) pool.execute(block) else block()
    }


    /** true, если этот звонок ещё не обрабатывали (экранирование и RINGING не дублируются). */
    fun claim(number: String, now: Long = System.currentTimeMillis()): Boolean {
        val key = NumberRisk.normalize(number) ?: number.ifEmpty { "hidden" }
        synchronized(lock) {
            if (lastKey == key && now - lastAt < DEDUP_MS) return false
            lastKey = key
            lastAt = now
            return true
        }
    }

    /**
     * Точка входа с фильтра звонков или из RINGING.
     * Классификатор выполняется синхронно; сеть — в фоне.
     */
    fun start(c: Context, number: String, hid: Long = -1L, direction: String = ""): NumberCheck.Verdict? {
        if (direction != "out") AutoSpeaker.noteRinging(c, number)
        if (!claim(number)) return lastLocal
        return run(c.applicationContext, number, hid, direction)
    }

    private fun run(c: Context, number: String, hid: Long, direction: String = ""): NumberCheck.Verdict? {
        lastLocal = null
        if (hid >= 0 && direction.isNotEmpty()) CallHistory.setDirection(c, hid, direction)
        // Чёрный список в приложении важнее телефонной книги.
        val local = NumberCheck.localOnly(c, number)
        if (local != null && local.blacklisted) {
            lastLocal = local
            Prefs.saveLastCall(c, number, local.level)
            val block = ShieldScreeningService.shouldBlock(local, Prefs.autoBlock(c))
            if (hid >= 0) CallHistory.finish(c, hid, local.level, local.source, local.serverStatus, auto = block,
                geo = NumberPrefix.line(number), direction = direction)
            try {
                if (block) {
                    Notifier.blocked(c, number)
                } else {
                    val view = NumberCheckUi.fromLocal(local, number)
                    Notifier.callResult(c, number, view, RepeatScam.marked(c, number, currentIsScam = true, currentId = hid))
                    FinishCue.play(c, 0L)
                }
            } catch (t: Throwable) {
                CallHistory.handled(c, "notify", t, number)
            }
            current.set(null)
            return local
        }
        val hit = lookupContact(c, number)
        if (hit != null) {
            Prefs.saveLastCall(c, number, "green")
            if (hid >= 0) CallHistory.finish(c, hid, "green", "contact", "skipped",
                geo = NumberPrefix.line(number), direction = direction, contactName = hit.name.orEmpty())
            current.set(null)
            val v = NumberCheck.Verdict("green", arrayListOf(S.t("num_saved_sub")), false, false, "contact", "skipped")
            lastLocal = v
            try {
                // Зелёный статус сразу, без поиска, без сервера, без значка «×3» и без отдельного сигнала.
                Notifier.callResult(c, number, NumberCheckUi.fromSavedContact(hit.name), repeatMark = false)
            } catch (t: Throwable) {
                CallHistory.handled(c, "notify", t, number)
            }
            return v
        }
        if (local != null) {
            lastLocal = local
            Prefs.saveLastCall(c, number, local.level)
            val block = local.blacklisted && ShieldScreeningService.shouldBlock(local, Prefs.autoBlock(c))
            if (hid >= 0) CallHistory.finish(c, hid, local.level, local.source, local.serverStatus, auto = block,
                geo = NumberPrefix.line(number), direction = direction)
            try {
                if (block) {
                    Notifier.blocked(c, number)
                } else {
                    val view = NumberCheckUi.fromLocal(local, number)
                    Notifier.callResult(c, number, view, RepeatScam.marked(c, number, currentIsScam = view.level == "red", currentId = hid))
                    FinishCue.play(c, 0L)
                }
            } catch (t: Throwable) {
                CallHistory.handled(c, "notify", t, number)
            }
            current.set(null)
            return local
        }

        val hour = hourFn?.invoke() ?: Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val risk = NumberRisk.assess(NumberRisk.Input(raw = number, inContacts = false, hour = hour))
        val startMs = System.currentTimeMillis()
        val snap = Snapshot(number = number, hid = hid, risk = risk, hour = hour, firedGetcontact = true, checkStartMs = startMs)
        current.set(snap)
        publish(c, snap)
        // Запись истории остаётся «в обработке», пока не придёт итог.
        Prefs.saveLastCall(c, number, "checking")

        go {
            try {
                fetchNumber(c, number)
            } catch (t: Throwable) {
                // 2.5.7: сервера нет — смотрим снимок базы жалоб, который лежит в приложении (честно подписан датой снимка)
                val off = try { OfflineSpam.lookup(c, number) } catch (_: Throwable) { null }
                if (off != null) {
                    merge(c) {
                        reassess(it.copy(reports = off.reports, reportThreshold = off.threshold, isSpam = off.isSpam,
                            serverMessage = off.message(), serverStatus = "offline_db"))
                    }
                } else {
                    merge(c) { it.copy(serverStatus = Api.statusCode(t), serverMessage = S.t("num_check_failed")) }
                }
            }
        }
        // 2.5.0: Getcontact для каждого неопознанного номера (чёрный список, контакт, доверенный, скрытый — выше, без сети).
        // Без ключа JOJ_API_KEY сервер отвечает ok=false: это тихий пропуск, решает база.
        go {
            try {
                fetchGetcontact(c, number)
            } catch (_: Throwable) {
                merge(c) { it.copy(getcontactOk = false, getcontactMessage = S.t("gc_unavailable"), firedGetcontact = true) }
            }
        }
        armTimeout(c)
        return null
    }

    private fun fetchNumber(c: Context, number: String) {
        val fn = checkNumberFn
        val j = if (fn != null) fn(c, number) else Api.checkNumber(c, number, CHECK_TIMEOUT_MS, refresh = false)
        val reports = if (j.has("reports")) j.optInt("reports") else null
        val threshold = if (j.has("threshold")) j.optInt("threshold", 3) else 3
        val isSpam = j.optBoolean("is_spam", false)
        val msg = j.optString(if (S.lang == "kk") "message_kk" else "message_ru").ifEmpty { null }
        DisposableNumbers.remember(c, number, j)
        val disp = DisposableNumbers.parse(j)
        merge(c) { snap ->
            reassess(
                snap.copy(
                    disposable = disp,
                    reports = reports,
                    reportThreshold = threshold,
                    isSpam = isSpam,
                    serverMessage = msg,
                    serverStatus = "ok",
                )
            )
        }
    }

    private fun fetchGetcontact(c: Context, number: String) {
        val fn = checkGetcontactFn
        val j = if (fn != null) fn(c, number) else Api.checkGetcontact(c, number, GC_TIMEOUT_MS)
        val ok = j.optBoolean("ok", false)
        val fallback = S.t("gc_unavailable")
        val msg = j.optString(if (S.lang == "kk") "message_kk" else "message_ru").ifEmpty { if (ok) "" else fallback }
        val high = ok && (j.optBoolean("high_risk", false) || highRiskText(msg))
        val tags = ArrayList<String>()
        if (ok) j.optJSONArray("tags")?.let { a -> for (i in 0 until a.length()) a.optString(i).trim().takeIf { it.isNotEmpty() }?.let { tags += it } }
        merge(c) { snap ->
            reassess(
                snap.copy(
                    getcontactOk = ok,
                    getcontactMessage = msg.ifEmpty { null } ?: if (!ok) fallback else null,
                    getcontactHighRisk = if (ok) high else null,
                    getcontactTags = tags,
                    firedGetcontact = true,
                )
            )
        }
    }

    private fun reassess(snap: Snapshot): Snapshot {
        val risk = NumberRisk.assess(
            NumberRisk.Input(
                raw = snap.number,
                inContacts = false,
                hour = snap.hour,
                reports = snap.reports,
                reportThreshold = snap.reportThreshold,
                getcontactHighRisk = snap.getcontactHighRisk,
            )
        )
        return snap.copy(risk = risk)
    }

    private fun merge(c: Context, upd: (Snapshot) -> Snapshot) {
        val next = synchronized(lock) {
            val cur = current.get() ?: return
            val n = upd(cur)
            current.set(n)
            n
        }
        publish(c, next)
        if (NumberCheckUi.isSettled(next)) {
            timeoutTask?.cancel(false)
            timeoutTask = null
            if (next.hid >= 0) {
                val source = if (next.serverStatus == "ok") "server" else "ai"
                try { CallHistory.finish(c, next.hid, levelOf(next), source, next.serverStatus) } catch (_: Throwable) { }
            }
            try { Prefs.saveLastCall(c, next.number, levelOf(next)) } catch (_: Throwable) { }
        }
    }

    private fun publish(c: Context, snap: Snapshot) {
        val view = NumberCheckUi.present(snap)
        try {
            if (view.searching) {
                Notifier.callChecking(c, snap.number, snap.checkStartMs)
            } else {
                val mark = RepeatScam.marked(c, snap.number, currentIsScam = view.level == "red", currentId = snap.hid)
                Notifier.callResult(c, snap.number, view, mark)
                FinishCue.play(c, snap.checkStartMs)
            }
        } catch (t: Throwable) {
            CallHistory.handled(c, "notify", t, snap.number)
        }
        listeners.forEach { l ->
            try { l(snap) } catch (_: Throwable) { }
        }
    }

    fun levelOf(snap: Snapshot): String = NumberCheckUi.present(snap).level

    fun highRiskText(text: String): Boolean {
        val t = text.lowercase()
        return listOf("spam", "scam", "fraud", "мошен", "спам", "афер", "алаяқ", "алаяк").any { it in t }
    }

    fun isSavedContact(c: Context, number: String): Boolean = lookupContact(c, number) != null

    internal fun lookupContact(c: Context, number: String): ContactsLookup.Hit? {
        val override = contactFn
        if (override != null) return if (override(c, number)) ContactsLookup.Hit(null) else null
        return ContactsLookup.lookup(c, number)
    }
}
