package kz.shield.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import org.json.JSONObject

/** Экран предупреждения о звонке: поиск номера, итоговая метка, живой анализ разговора. */
class AlertActivity : AppCompatActivity() {
    private var number = ""
    private var level = "green"
    private var reasons = arrayListOf<String>()
    private var relative = false
    private var live: JSONObject? = null
    private var checkingExtra = false
    private var checkStartExtra = 0L
    private var contactNameExtra: String? = null
    private var timerView: TextView? = null
    private val checkTimer = NumberCheckUi.Timer()
    private val handler = Handler(Looper.getMainLooper())
    // 2.5.11: автопроверка на громкой связи — опрос громкой связи ~15 с, пока экран виден (из фона микрофонный сервис запускать нельзя)
    private var autoSpeaker = false
    private var autoDeadline = 0L
    private var resumed = false
    private val autoTick = object : Runnable {
        override fun run() {
            try {
                if (!autoSpeaker || !resumed) return
                if (MonitorBus.running) { autoSpeaker = false; return }
                if (AutoSpeaker.speakerOn(this@AlertActivity)) {
                    autoSpeaker = false
                    if (ContextCompat.checkSelfPermission(this@AlertActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startMonitor()
                    return
                }
                if (System.currentTimeMillis() < autoDeadline) handler.postDelayed(this, 1000) else autoSpeaker = false
            } catch (t: Throwable) {
                autoSpeaker = false
                try { CallHistory.handled(this@AlertActivity, "autoSpeaker.tick", t, number) } catch (_: Throwable) { }
            }
        }
    }
    private val ticker = object : Runnable {
        override fun run() {
            if (!checkTimer.running) return
            checkTimer.tick()
            timerView?.text = NumberCheckUi.checkingTitle(checkTimer.startMs)
            handler.postDelayed(this, 1000)
        }
    }

    private val micLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startMonitor() else Toast.makeText(this, S.t("perm_mic"), Toast.LENGTH_LONG).show()
    }
    private val liveListener: (JSONObject?) -> Unit = { j -> live = j; render() }
    private val snapListener: (IncomingCallGuard.Snapshot?) -> Unit = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT < 27) {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        readIntent(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); readIntent(intent) }

    private fun readIntent(i: Intent) {
        number = i.getStringExtra("number") ?: number
        level = i.getStringExtra("level") ?: level
        reasons = i.getStringArrayListExtra("reasons") ?: reasons
        relative = i.getBooleanExtra("relative", relative)
        checkingExtra = i.getBooleanExtra("checking", checkingExtra)
        checkStartExtra = i.getLongExtra("checkStart", checkStartExtra)
        contactNameExtra = i.getStringExtra("contactName") ?: contactNameExtra
        if (i.getBooleanExtra("savedContact", false) || !contactNameExtra.isNullOrBlank() || level == "saved") {
            level = "saved"
        }
        if (i.getBooleanExtra("auto_speaker", false)) beginAutoSpeaker()
        render()
    }

    private fun beginAutoSpeaker() {
        try {
            AutoSpeaker.cancelNotification(this)
            if (!Prefs.autoSpeaker(this) || MonitorBus.running) return
            autoSpeaker = true
            autoDeadline = System.currentTimeMillis() + AutoSpeaker.WINDOW_MS
            handler.removeCallbacks(autoTick)
            if (resumed) handler.post(autoTick)
        } catch (t: Throwable) {
            autoSpeaker = false
            try { CallHistory.handled(this, "autoSpeaker.begin", t, number) } catch (_: Throwable) { }
        }
    }

    override fun onStart() {
        super.onStart()
        IncomingCallGuard.addListener(snapListener)
        MonitorBus.add(liveListener)
        live = MonitorBus.last
        render()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        armTimer()
        if (autoSpeaker) { handler.removeCallbacks(autoTick); handler.post(autoTick) }
    }

    override fun onPause() {
        resumed = false
        handler.removeCallbacks(autoTick)
        stopTimer()
        super.onPause()
    }

    override fun onStop() {
        IncomingCallGuard.removeListener(snapListener)
        MonitorBus.remove(liveListener)
        super.onStop()
    }

    override fun onDestroy() {
        stopTimer()
        super.onDestroy()
    }

    private fun currentView(): NumberCheckUi.Presentation {
        val label = if (number.isNotEmpty()) Labels.get(this, number) else Label.NONE
        if (label == Label.SCAM) return NumberCheckUi.fromLocal(NumberCheck.Verdict("red", arrayListOf(S.t("bl_local_reason")), true, false, "blacklist", "skipped"), number)
        if (label == Label.TRUSTED) return NumberCheckUi.fromLocal(NumberCheck.Verdict("green", arrayListOf(S.t("trusted_reason")), false, true, "whitelist", "skipped"), number)
        if (level == "saved" || level == "contact" || !contactNameExtra.isNullOrBlank()) {
            return NumberCheckUi.fromSavedContact(contactNameExtra ?: reasons.firstOrNull())
        }
        val snap = IncomingCallGuard.lastSnapshot()?.takeIf { NumberCheckUi.sameNumber(it.number, number) }
        if (snap != null && !(MonitorBus.running && live != null && live!!.has("risk"))) {
            return NumberCheckUi.present(snap)
        }
        return NumberCheckUi.fromIntent(level, reasons, checkingExtra, checkStartExtra)
    }

    private fun armTimer() {
        val view = currentView()
        if (!view.searching) {
            stopTimer()
            return
        }
        val start = when {
            view.checkStartMs > 0L -> view.checkStartMs
            checkStartExtra > 0L -> checkStartExtra
            else -> System.currentTimeMillis()
        }
        if (!checkTimer.running || checkTimer.startMs != start) checkTimer.start(start)
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    private fun stopTimer() {
        handler.removeCallbacks(ticker)
        checkTimer.stop()
    }

    private fun render() {
        Ui.init(this)
        val j = live
        val label = if (number.isNotEmpty()) Labels.get(this, number) else Label.NONE
        val blacklisted = label == Label.SCAM
        val trusted = label == Label.TRUSTED
        val audioLive = j != null && MonitorBus.running && j.has("risk") && !blacklisted && !trusted
        val micSilent = j != null && MonitorBus.running && j.optString("level") == "mic" && !blacklisted && !trusted
        val liveRed = j != null && MonitorBus.running && j.optString("level") == "red" && !blacklisted && !trusted
        val view = currentView()
        var curLevel = when {
            blacklisted -> "red"
            trusted -> "green"
            audioLive || micSilent || liveRed -> j!!.optString("level").takeIf { it.isNotEmpty() } ?: view.level
            else -> view.level
        }
        val accent = Ui.levelColor(curLevel)
        val risk = if (j != null && j.has("risk")) j.optInt("risk").coerceIn(0, 100) else null
        val shownReasons = ArrayList<String>()
        if (audioLive || micSilent) {
            if (audioLive) {
                j!!.optJSONArray("reasons")?.let { for (i in 0 until it.length()) shownReasons += it.optString(i) }
            }
            j!!.optString("error").takeIf { it.isNotEmpty() }?.let { shownReasons.clear(); shownReasons += it }
        } else {
            shownReasons += view.reasons
        }
        if (blacklisted && S.t("bl_local_reason") !in shownReasons) shownReasons.add(0, S.t("bl_local_reason"))
        if (trusted) { shownReasons.clear(); shownReasons += S.t("trusted_reason") }

        val repeat = !view.savedContact && RepeatScam.marked(this, number, currentIsScam = curLevel == "red")
        val geo = NumberPrefix.line(number)

        title = S.t("app")
        window.statusBarColor = accent
        window.navigationBarColor = Ui.SURFACE
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = !Ui.isNight(this@AlertActivity)
        }

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }

        val hdr = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(accent)
            setPadding(Ui.dp(this@AlertActivity, 24), Ui.dp(this@AlertActivity, 20), Ui.dp(this@AlertActivity, 24), Ui.dp(this@AlertActivity, 24))
        }
        hdr.addView(Ui.text(this, S.t("caller").uppercase() + "  " + number.ifEmpty { S.t("number_unknown") }, 13f, true, Color.WHITE).apply { alpha = 0.85f; letterSpacing = 0.06f })
        if (view.searching && !audioLive) {
            val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                isIndeterminate = true
                layoutParams = LinearLayout.LayoutParams(-1, Ui.dp(this@AlertActivity, 6)).apply { topMargin = Ui.dp(this@AlertActivity, 16); bottomMargin = Ui.dp(this@AlertActivity, 10) }
            }
            hdr.addView(bar)
            val start = if (view.checkStartMs > 0L) view.checkStartMs else checkStartExtra.let { if (it > 0L) it else System.currentTimeMillis() }
            if (!checkTimer.running || checkTimer.startMs != start) checkTimer.start(start)
            val titleTv = Ui.text(this, NumberCheckUi.checkingTitle(checkTimer.startMs), 28f, true, Color.WHITE)
            timerView = titleTv
            hdr.addView(titleTv)
            hdr.addView(Ui.text(this, S.t("num_checking_sub"), 15f, false, Color.WHITE).apply { alpha = 0.9f })
        } else {
            timerView = null
            stopTimer()
            hdr.addView(Ui.badge(this, Ui.levelIcon(curLevel), accent, Color.WHITE, 72, 36).apply {
                (layoutParams as LinearLayout.LayoutParams).apply { topMargin = Ui.dp(this@AlertActivity, 18); bottomMargin = Ui.dp(this@AlertActivity, 14) }
            })
            val status = when {
                liveRed -> S.t("live_red_warn")
                audioLive || micSilent -> Ui.levelTitle(curLevel)
                else -> view.title
            }
            hdr.addView(Ui.text(this, status, if (liveRed) 32f else 28f, true, Color.WHITE))
            val sub = if (audioLive || micSilent) S.t("lvl_sub_" + (if (curLevel in listOf("red", "yellow", "green")) curLevel else "unknown")) else view.subtitle
            if (sub.isNotBlank()) hdr.addView(Ui.text(this, sub, 15f, false, Color.WHITE).apply { alpha = 0.9f })
            if (audioLive && risk != null) {
                hdr.addView(Ui.text(this, S.f("risk", risk), 13f, true, Color.WHITE).apply { setPadding(0, Ui.dp(this@AlertActivity, 14), 0, 0) })
                hdr.addView(Ui.riskBar(this, risk, Color.WHITE, Color.argb(70, 255, 255, 255)))
            }
        }
        if (geo.isNotEmpty()) {
            hdr.addView(Ui.text(this, geo, 14f, false, Color.WHITE).apply {
                alpha = 0.9f
                setPadding(0, Ui.dp(this@AlertActivity, 10), 0, 0)
            })
        }
        if (repeat) {
            val badge = Ui.text(this, RepeatScam.badge(), 14f, true, Color.WHITE).apply {
                background = Ui.rounded(this@AlertActivity, Color.argb(60, 255, 255, 255), 8)
                setPadding(Ui.dp(this@AlertActivity, 10), Ui.dp(this@AlertActivity, 4), Ui.dp(this@AlertActivity, 10), Ui.dp(this@AlertActivity, 4))
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = Ui.dp(this@AlertActivity, 10) }
            }
            hdr.addView(badge)
        }
        root.addView(hdr)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@AlertActivity, 20), Ui.dp(this@AlertActivity, 8), Ui.dp(this@AlertActivity, 20), Ui.dp(this@AlertActivity, 20))
        }
        val disp = if (number.isNotEmpty() && !view.searching && !view.savedContact) DisposableNumbers.get(this, number) else null
        if (disp != null) {
            col.addView(Ui.disposableChip(this).apply { layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = Ui.dp(this@AlertActivity, 12) } })
            col.addView(Ui.callout(this, "yellow", R.drawable.ic_warning, S.t("disp_expl")))
            disp.reasons().forEach { if (it !in shownReasons) shownReasons += it }
        }
        if (shownReasons.isNotEmpty() && !view.searching) {
            col.addView(Ui.label(this, S.t("reasons_hdr")))
            val rc = Ui.card(this, Ui.SURFACE)
            shownReasons.forEach { r ->
                rc.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(View(this@AlertActivity).apply {
                        background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(accent) }
                        layoutParams = LinearLayout.LayoutParams(Ui.dp(this@AlertActivity, 6), Ui.dp(this@AlertActivity, 6)).apply { topMargin = Ui.dp(this@AlertActivity, 9); rightMargin = Ui.dp(this@AlertActivity, 10) }
                    })
                    addView(Ui.body(this@AlertActivity, r).apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
                })
            }
            col.addView(rc)
        }
        if (micSilent) {
            col.addView(Ui.button(this, S.t("mic_voice_instead"), Ui.BLUE, R.drawable.ic_mic) {
                startActivity(Intent(this, VoiceNoteActivity::class.java))
            }.apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@AlertActivity, 8) } })
        }

        if (j != null) {
            val tr = j.optString("full_transcript").takeIf { it.isNotEmpty() }
            val hasDf = !j.isNull("deepfake_prob") && j.has("deepfake_prob")
            if (tr != null || hasDf) {
                col.addView(Ui.label(this, S.t("sec_live")))
                val lc = Ui.card(this, Ui.SURFACE)
                if (hasDf) {
                    lc.addView(Ui.text(this, S.f("deepfake", (j.optDouble("deepfake_avg", j.optDouble("deepfake_prob")) * 100).toInt()), 15f, true))
                    lc.addView(Ui.caption(this@AlertActivity, S.t("deepfake_model"), Ui.MUTED).apply { setPadding(0, Ui.dp(this@AlertActivity, 4), 0, 0) })
                }
                if (tr != null) lc.addView(Ui.caption(this, S.f("transcript", tr), Ui.MUTED).apply { setPadding(0, Ui.dp(this@AlertActivity, 6), 0, 0) })
                col.addView(lc)
            }
        }

        val rel = relative || (j?.optBoolean("relative_claim") == true)
        col.addView(Ui.label(this, S.t("actions_hdr")))
        val fam = Ui.card(this, if (rel) Ui.RED else Ui.PRIMARY)
        fam.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(Ui.icon(this@AlertActivity, R.drawable.ic_group, if (rel) Ui.RED else Ui.PRIMARY, 24).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = Ui.dp(this@AlertActivity, 14) })
            addView(Ui.text(this@AlertActivity, S.t("family_card"), 15f, rel).apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        })
        fam.addView(Ui.button(this, S.t("family_show"), Ui.GREY) {
            val w = Prefs.familyWord(this)
            AlertDialog.Builder(this).setMessage(if (w.isEmpty()) S.t("family_none") else S.f("family_word", w)).setPositiveButton("OK", null).show()
        })
        col.addView(fam)
        col.addView(Ui.callout(this, "yellow", R.drawable.ic_phone, S.t("advice_short"), true))

        if (!MonitorBus.running) col.addView(Ui.caption(this, S.t("speaker_tip")).apply { setPadding(Ui.dp(this@AlertActivity, 4), Ui.dp(this@AlertActivity, 8), 0, 0) })

        root.addView(ScrollView(this).apply {
            isFillViewport = true; addView(col)
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        })

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.SURFACE)
            setPadding(Ui.dp(this@AlertActivity, 20), Ui.dp(this@AlertActivity, 10), Ui.dp(this@AlertActivity, 20), Ui.dp(this@AlertActivity, 12))
            elevation = Ui.dp(this@AlertActivity, 8).toFloat()
        }
        if (MonitorBus.running) {
            bar.addView(Ui.text(this, S.t("listening"), 13f, true, Ui.PRIMARY).apply { gravity = Gravity.CENTER })
            bar.addView(Ui.button(this, S.t("stop_check"), Ui.RED, R.drawable.ic_stop) { CallMonitorService.stop(this) })
        } else {
            bar.addView(Ui.button(this, S.t("check_call"), Ui.BLUE, R.drawable.ic_mic) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startMonitor()
                else micLauncher.launch(Manifest.permission.RECORD_AUDIO)
            })
        }
        if (number.isNotEmpty()) bar.addView(Ui.labelRow(this, label) { picked ->
            val now = Labels.toggle(this, number, picked)
            if (now == Label.SCAM) Ui.bg({ Api.report(this, number) }) { }
            Toast.makeText(this, S.t(when (now) { Label.SCAM -> "lbl_set_scam"; Label.TRUSTED -> "lbl_set_trusted"; else -> "lbl_removed" }), Toast.LENGTH_SHORT).show()
            render()
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        val btnH = Ui.dp(this, 52)
        val gap = Ui.dp(this, 6)
        fun slot(first: Boolean) = LinearLayout.LayoutParams(0, btnH, 1f).apply {
            topMargin = 0; bottomMargin = 0
            if (first) rightMargin = gap else leftMargin = 0
        }
        fun align(b: com.google.android.material.button.MaterialButton, first: Boolean) = b.apply {
            textSize = 14f
            maxLines = 1
            gravity = Gravity.CENTER
            insetTop = 0; insetBottom = 0
            minHeight = btnH; minimumHeight = btnH
            includeFontPadding = false
            layoutParams = slot(first)
        }
        if (number.isNotEmpty() && label == Label.NONE)
            row.addView(align(Ui.button(this, S.t("add_blacklist_short"), Ui.GREY, R.drawable.ic_block) { PostCallActivity.confirm(this, number) { render() } }, true))
        row.addView(align(Ui.button(this, S.t("close"), Ui.GREY, R.drawable.ic_close) { finish() }, number.isEmpty() || label != Label.NONE))
        bar.addView(row)
        root.addView(bar)
        setContentView(root)
        if (view.searching && !audioLive) armTimer() else stopTimer()
    }

    private fun startMonitor() {
        if (!CallMonitorService.start(this, number)) Toast.makeText(this, S.t("monitor_failed"), Toast.LENGTH_LONG).show()
        render()
    }
}
