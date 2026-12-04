package kz.shield.app

/**
 * Состояние проверки номера на экране звонка, в уведомлении и в карточке.
 *
 * Пока идёт /check-number (и Getcontact, если он запущен) — нейтральный поиск,
 * без формулировок вроде «возможно, мошенник». Итог показывается одним разом
 * после ответа сервера или по таймауту ~4,5 с (тогда остаются факты с устройства).
 * Локальный чёрный список показывается сразу: это данные пользователя.
 */
object NumberCheckUi {
    const val TIMEOUT_MS = 4500L

    enum class Phase { SEARCHING, RESULT, FAILED }

    data class Presentation(
        val phase: Phase,
        val title: String,
        val subtitle: String,
        val reasons: List<String>,
        val level: String,
        val checkStartMs: Long = 0L,
        val fullScreen: Boolean = false,
        val vibrate: Boolean = false,
        val disposable: Boolean = false,
        val savedContact: Boolean = false,
        val contactName: String? = null,
    ) {
        val searching: Boolean get() = phase == Phase.SEARCHING
    }

    /** Секундомер для экрана: старт/сброс в 0, тик раз в секунду, стоп. */
    class Timer(private val clock: () -> Long = { System.currentTimeMillis() }) {
        var startMs: Long = 0L
            private set
        var running: Boolean = false
            private set
        var seconds: Int = 0
            private set

        fun start(at: Long = clock()) {
            startMs = at
            running = true
            seconds = elapsedSec(at, clock())
        }

        fun reset(at: Long = clock()) = start(at)

        fun stop() {
            running = false
        }

        fun tick(now: Long = clock()): Int {
            if (running) seconds = elapsedSec(startMs, now)
            return seconds
        }
    }

    fun elapsedSec(startMs: Long, nowMs: Long = System.currentTimeMillis()): Int =
        ((nowMs - startMs) / 1000L).toInt().coerceAtLeast(0)

    fun checkingTitle(startMs: Long, nowMs: Long = System.currentTimeMillis()): String =
        S.f("num_checking_t", elapsedSec(startMs, nowMs))

    fun isSettled(snap: IncomingCallGuard.Snapshot): Boolean {
        if (snap.serverStatus == "pending") return false
        if (snap.firedGetcontact && snap.getcontactOk == null) return false
        return true
    }

    fun searching(startMs: Long, nowMs: Long = System.currentTimeMillis()): Presentation =
        Presentation(
            phase = Phase.SEARCHING,
            title = checkingTitle(startMs, nowMs),
            subtitle = S.t("num_checking_sub"),
            reasons = emptyList(),
            level = "checking",
            checkStartMs = startMs,
        )

    fun present(snap: IncomingCallGuard.Snapshot, nowMs: Long = System.currentTimeMillis()): Presentation {
        if (!isSettled(snap)) return searching(snap.checkStartMs, nowMs)
        return finished(snap)
    }

    fun fromSavedContact(name: String? = null): Presentation = Presentation(
        Phase.RESULT, ContactsLookup.title(name), S.t("num_saved_sub"), emptyList(), "green",
        savedContact = true, contactName = name?.ifBlank { null },
    )

    fun fromLocal(v: NumberCheck.Verdict, number: String = ""): Presentation = when {
        v.source == "contact" -> fromSavedContact(null)

        v.blacklisted -> Presentation(
            Phase.RESULT, S.t("lvl_red"), S.t("lvl_sub_red"), v.reasons, "red",
            fullScreen = true, vibrate = true,
        )
        v.trusted -> Presentation(
            Phase.RESULT, S.t("lbl_trusted"), S.t("lvl_sub_green"), v.reasons, "green",
        )
        v.source == "hidden" || number.isEmpty() -> Presentation(
            Phase.RESULT, S.t("num_not_found"), S.t("lvl_sub_clear"),
            listOf(S.t("fact_hidden")), "clear",
        )
        else -> fromLevel(v.level, v.reasons)
    }

    fun fromIntent(level: String, reasons: List<String>, checking: Boolean = false, checkStartMs: Long = 0L): Presentation {
        if (checking || level == "checking") return searching(if (checkStartMs > 0L) checkStartMs else System.currentTimeMillis())
        if (level == "saved" || level == "contact") return fromSavedContact(reasons.firstOrNull())
        if (level == "clear") return Presentation(Phase.RESULT, S.t("num_not_found"), S.t("lvl_sub_clear"), reasons, "clear")
        if (level == "unknown") return Presentation(Phase.FAILED, S.t("num_check_failed"), "", reasons, "unknown")
        return fromLevel(level, reasons)
    }

    fun fromLevel(level: String, reasons: List<String>): Presentation {
        val title = when (level) {
            "red" -> S.t("lvl_red")
            "yellow" -> if (reasons.any { looksLikeReports(it) }) reasons.first { looksLikeReports(it) } else S.t("num_reports_some")
            "green" -> S.t("num_not_found")
            "clear" -> S.t("num_not_found")
            "checking" -> S.t("num_checking")
            "unknown" -> S.t("num_check_failed")
            else -> Ui.levelTitle(level)
        }
        val sub = when (level) {
            "red" -> S.t("lvl_sub_red")
            "yellow" -> S.t("lvl_sub_yellow")
            "clear", "green" -> S.t("lvl_sub_clear")
            "checking" -> S.t("num_checking_sub")
            else -> S.t("lvl_sub_unknown")
        }
        val shownLevel = if (level == "green") "clear" else level
        val phase = if (level == "unknown") Phase.FAILED else Phase.RESULT
        return Presentation(phase, title, sub, reasons, shownLevel, fullScreen = level == "red", vibrate = level == "red")
    }

    fun finished(snap: IncomingCallGuard.Snapshot): Presentation {
        val facts = formatFacts(snap.number)
        val start = snap.checkStartMs
        val reports = snap.reports ?: 0
        val failed = snap.serverStatus != "ok"

        // 2.5.0: Getcontact — главный. Настоящий ответ (ok + метки) решает итог; жалобы из базы остаются в пояснении.
        if (snap.getcontactOk == true && snap.getcontactTags.isNotEmpty()) {
            val msg = snap.getcontactMessage?.takeIf { it.isNotBlank() } ?: ("Getcontact: " + snap.getcontactTags.take(8).joinToString(", "))
            val reasons = ArrayList<String>()
            reasons += msg
            if (snap.isSpam || reports > 0) snap.serverMessage?.takeIf { it.isNotBlank() }?.let { reasons += it }
            snap.disposable?.let { reasons += it.line() }
            reasons += facts
            val risky = snap.getcontactHighRisk == true
            return Presentation(
                Phase.RESULT, msg, S.t(if (risky) "lvl_sub_yellow" else "lvl_sub_clear"), reasons.distinct(),
                if (risky) "yellow" else "green", start, fullScreen = false, vibrate = false, disposable = snap.disposable != null,
            )
        }
        if (snap.isSpam) {
            val reasons = ArrayList<String>()
            snap.serverMessage?.takeIf { it.isNotBlank() }?.let { reasons += it }
            snap.disposable?.let { reasons += it.line() }
            return Presentation(
                Phase.RESULT, S.t("lvl_red"), S.t("lvl_sub_red"), reasons, "red", start,
                fullScreen = true, vibrate = true, disposable = snap.disposable != null,
            )
        }
        if (snap.getcontactHighRisk == true) {
            val reasons = ArrayList<String>()
            snap.getcontactMessage?.takeIf { it.isNotBlank() }?.let { reasons += it }
            snap.serverMessage?.takeIf { it.isNotBlank() && reports > 0 }?.let { reasons += it }
            snap.disposable?.let { reasons += it.line() }
            reasons += facts
            val title = snap.getcontactMessage?.takeIf { it.isNotBlank() } ?: S.t("num_gc_tag")
            return Presentation(
                Phase.RESULT, title, S.t("lvl_sub_yellow"), reasons.distinct(), "yellow", start,
                fullScreen = false, vibrate = false, disposable = snap.disposable != null,
            )
        }
        if (snap.disposable != null) {
            val reasons = ArrayList<String>()
            reasons += snap.disposable.line()
            snap.disposable.reasons().forEach { if (it !in reasons) reasons += it }
            if (reports > 0) snap.serverMessage?.takeIf { it.isNotBlank() }?.let { reasons += it }
            reasons += facts
            return Presentation(
                Phase.RESULT, S.t("lbl_disposable"), S.t("disp_expl"), reasons.distinct(), "yellow", start,
                disposable = true,
            )
        }
        if (reports > 0) {
            val reasons = ArrayList<String>()
            snap.serverMessage?.takeIf { it.isNotBlank() }?.let { reasons += it }
            if (reasons.none { looksLikeReports(it) }) reasons.add(0, S.f("num_reports", reports))
            reasons += facts
            return Presentation(
                Phase.RESULT, S.f("num_reports", reports), S.t("lvl_sub_yellow"), reasons.distinct(), "yellow", start,
            )
        }
        if (failed) {
            return Presentation(
                Phase.FAILED, S.t("num_check_failed"), "", facts, "unknown", start,
            )
        }
        return Presentation(
            Phase.RESULT, S.t("num_not_found"), S.t("lvl_sub_clear"), facts, "clear", start,
        )
    }

    fun historyTitle(c: android.content.Context, e: CallHistory.Entry, nowMs: Long = System.currentTimeMillis()): String {
        val snap = IncomingCallGuard.lastSnapshot()
        if (e.processing || (snap != null && sameNumber(snap.number, e.number) && !isSettled(snap))) {
            val start = snap?.checkStartMs ?: e.time
            return checkingTitle(start, nowMs)
        }
        when (Labels.get(c, e.number)) {
            Label.SCAM -> return S.t("lvl_red") // чёрный список в приложении важнее контакта
            Label.TRUSTED -> return S.t("lbl_trusted")
            Label.NONE -> {}
        }
        if (e.source == "contact" || e.contactName.isNotEmpty()) return ContactsLookup.title(e.contactName.ifEmpty { null })
        if (e.number.isNotEmpty() && DisposableNumbers.get(c, e.number) != null) return S.t("lbl_disposable")
        return when (e.level) {
            "red" -> S.t("lvl_red")
            "yellow" -> S.t("num_reports_some")
            "clear", "green" -> S.t("num_not_found").takeIf { e.source != "whitelist" } ?: Ui.levelTitle(e.level)
            "checking" -> S.t("num_checking")
            "unknown" -> S.t("num_check_failed")
            else -> Ui.levelTitle(e.level)
        }
    }

    fun sameNumber(a: String, b: String): Boolean {
        val na = NumberRisk.normalize(a)
        val nb = NumberRisk.normalize(b)
        return if (na != null && nb != null) na == nb else a.filter { it.isDigit() } == b.filter { it.isDigit() }
    }

    fun formatFacts(raw: String): List<String> {
        val out = ArrayList<String>()
        if (raw.isBlank()) {
            out += S.t("fact_hidden")
            return out
        }
        val d = raw.filter { it.isDigit() }
        val e164 = NumberRisk.normalize(raw)
        val intl = e164?.removePrefix("+") ?: d
        when {
            d.length < 10 -> out += S.t("fact_short")
            e164 != null && intl.startsWith("7") && intl.length != 11 -> out += S.t("fact_length")
            d.length > 15 || (e164 == null && d.length !in 10..15) -> out += S.t("fact_length")
        }
        if (intl.isNotEmpty()) {
            val special = NumberRisk.INTL_SPECIAL_PREFIXES.firstOrNull { intl.startsWith(it) }
            if (special != null) {
                out += S.t("fact_satellite")
            } else if (!intl.startsWith("7")) {
                out += S.t("fact_intl")
            } else if (intl.length >= 4) {
                val ndc = intl.substring(1, 4)
                when {
                    ndc.startsWith("9") -> out += S.t("fact_ru_mobile")
                    intl[1] in listOf('2', '3', '4', '5', '8') -> out += S.t("fact_rf")
                    ndc == "751" -> out += S.t("fact_voip_751")
                    ndc == "750" -> out += S.t("fact_dialup_750")
                    intl[1] == '7' && ndc !in NumberRisk.KZ_MOBILE_NDC && intl.length == 11 -> {
                        val looksGeographic = ndc != "747" && ndc.length >= 2 && ndc[1] in "1234"
                        if (!looksGeographic) out += S.t("fact_unassigned")
                    }
                }
            }
        }
        if (NumberRisk.hasRepeated(d)) out += S.t("fact_repeated")
        if (NumberRisk.hasSequential(d)) out += S.t("fact_sequential")
        return out
    }

    private fun looksLikeReports(text: String): Boolean {
        val t = text.lowercase()
        return listOf("жалоб", "шағым", "жалоб").any { it in t }
    }
}
