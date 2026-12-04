package kz.shield.app

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/** Детали записи истории: все поля, метка номера (два сегмента) и кнопка «Скопировать». */
class CallDetailActivity : AppCompatActivity() {
    private var id = -1L
    private var timerView: TextView? = null
    private val checkTimer = NumberCheckUi.Timer()
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            if (!checkTimer.running) return
            checkTimer.tick()
            timerView?.text = NumberCheckUi.checkingTitle(checkTimer.startMs)
            handler.postDelayed(this, 1000)
        }
    }
    private val snapListener: (IncomingCallGuard.Snapshot?) -> Unit = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        id = intent.getLongExtra("id", -1)
        render()
    }

    override fun onStart() {
        super.onStart()
        IncomingCallGuard.addListener(snapListener)
    }

    override fun onResume() {
        super.onResume()
        if (checkTimer.running) {
            handler.removeCallbacks(ticker)
            handler.post(ticker)
        }
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        checkTimer.stop()
        super.onPause()
    }

    override fun onStop() {
        IncomingCallGuard.removeListener(snapListener)
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        checkTimer.stop()
        super.onDestroy()
    }

    private fun render() {
        val col = Ui.page(this, S.t("hist_d_title"))
        val e = CallHistory.get(this, id)
        if (e == null) {
            col.addView(Ui.callout(this, "info", R.drawable.ic_help, S.t("hist_gone")))
            return
        }
        val snap = IncomingCallGuard.lastSnapshot()?.takeIf { NumberCheckUi.sameNumber(it.number, e.number) }
        val searching = e.processing || (snap != null && !NumberCheckUi.isSettled(snap))
        val level = when {
            e.crash.isNotEmpty() -> "unknown"
            searching -> "checking"
            else -> e.level
        }
        val card = Ui.card(this, when (level) { "red" -> Ui.RED; "yellow" -> Ui.YELLOW; "green" -> Ui.GREEN; "checking" -> Ui.PRIMARY; else -> Ui.SURFACE })
        card.orientation = LinearLayout.HORIZONTAL
        card.gravity = Gravity.CENTER_VERTICAL
        card.addView(Ui.badge(this, Ui.levelIcon(level), Ui.levelColor(level), Ui.levelSoft(level).let { if (level == "unknown" || level == "clear") Ui.SURFACE2 else android.graphics.Color.WHITE }, 48, 14).apply {
            (layoutParams as LinearLayout.LayoutParams).rightMargin = Ui.dp(this@CallDetailActivity, 14)
        })
        val tx = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        tx.addView(Ui.text(this, CallHistory.numberText(e), 20f, true))
        val statusText = when {
            e.crash.isNotEmpty() -> S.t("h_crash")
            searching -> {
                val start = snap?.checkStartMs ?: e.time
                checkTimer.start(start)
                NumberCheckUi.checkingTitle(start)
            }
            else -> NumberCheckUi.historyTitle(this, e)
        }
        val st = Ui.text(this, statusText, 15f, true, Ui.levelColor(level))
        if (searching) timerView = st else { timerView = null; checkTimer.stop() }
        tx.addView(st)
        val geo = e.geo.ifEmpty { NumberPrefix.line(e.number) }
        if (geo.isNotEmpty()) tx.addView(Ui.caption(this, geo))
        if (RepeatScam.marked(this, e.number, currentIsScam = e.level == "red" && !e.processing)) {
            tx.addView(Ui.text(this, RepeatScam.badge(), 13f, true, Ui.RED).apply { setPadding(0, Ui.dp(this@CallDetailActivity, 4), 0, 0) })
        }
        card.addView(tx)
        Ui.labelChip(this, Labels.get(this, e.number))?.let { card.addView(it) }
        col.addView(card)
        if (searching) {
            handler.removeCallbacks(ticker)
            handler.post(ticker)
        }
        // «Одноразовый номер»: показываем ответ сервера (если сервер так сказал), с пояснением
        val disp = if (e.number.isNotEmpty()) DisposableNumbers.get(this, e.number) else null
        if (disp != null) {
            col.addView(Ui.disposableChip(this).apply { layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = Ui.dp(this@CallDetailActivity, 10) } })
            col.addView(Ui.callout(this, "yellow", R.drawable.ic_warning, S.t("disp_expl") + disp.reasons().joinToString(separator = "") { "\n• $it" }))
        }

        // Метка применяется ко всем записям этого номера (в истории метка читается по номеру).
        if (Blacklist.normalize(e.number) != null) {
            col.addView(Ui.label(this, S.t("h_label")))
            col.addView(Ui.labelRow(this, Labels.get(this, e.number)) { picked ->
                val now = Labels.toggle(this, e.number, picked)
                if (now == Label.SCAM) Ui.bg({ Api.report(this, e.number) }) { }
                Toast.makeText(this, S.t(when (now) { Label.SCAM -> "lbl_set_scam"; Label.TRUSTED -> "lbl_set_trusted"; else -> "lbl_removed" }), Toast.LENGTH_SHORT).show()
                render()
            })
        }

        col.addView(Ui.label(this, S.t("hist_details")))
        val rows = Ui.card(this, Ui.SURFACE)
        fun row(k: String, v: String, color: Int = Ui.INK) {
            rows.addView(Ui.caption(this, k).apply { setPadding(0, Ui.dp(this@CallDetailActivity, 8), 0, 0) })
            rows.addView(Ui.text(this, v, 16f, false, color))
        }
        row(S.t("h_time"), CallHistory.timeFull(e.time))
        row(S.t("h_number"), CallHistory.numberText(e))
        row(S.t("h_source"), CallHistory.sourceText(e))
        row(S.t("h_result"), if (e.crash.isNotEmpty()) S.t("h_crash") else NumberCheckUi.historyTitle(this, e), Ui.levelColor(level))
        if (geo.isNotEmpty()) row(S.t("h_geo"), geo)
        if (e.direction.isNotEmpty()) row(S.t("h_dir"), CallHistory.directionText(e.direction))
        row(S.t("h_server"), CallHistory.serverText(e.server))
        row(S.t("h_auto"), if (e.auto) S.t("h_yes") else S.t("h_no"))
        if (e.crash.isNotEmpty()) row(S.t("h_crash"), e.crash, Ui.RED)
        if (e.note.isNotEmpty()) row(S.t("h_note"), e.note)
        col.addView(rows)

        // Сбой процесса: показываем связанный текст из CrashLog (тот же, что в карточке «Приложение упало»).
        if (e.crash == "fatal") CrashLog.load(this)?.let { crash ->
            col.addView(Ui.callout(this, "red", R.drawable.ic_warning, S.t("crash_banner"), true))
            col.addView(Ui.caption(this, crash.take(600)))
        }

        col.addView(Ui.button(this, S.t("copy"), Ui.BLUE, R.drawable.ic_copy) {
            try {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                val extra = if (e.crash == "fatal") CrashLog.load(this)?.let { "\n\n$it" } ?: "" else ""
                cm.setPrimaryClip(ClipData.newPlainText("call", CallHistory.describe(this, e) + extra))
                Toast.makeText(applicationContext, S.t("copied"), Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) { }
        })
    }
}
