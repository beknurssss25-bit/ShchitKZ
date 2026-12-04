package kz.shield.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/**
 * 2.5.2: единый индикатор «Проверка запущена…» для всех долгих действий приложения.
 * Спиннер + короткая подпись + счётчик секунд; подпись этапа меняется по времени
 * («Загрузка… → Анализ голоса… → Расшифровка речи…»). Без звука и вибрации.
 * ВАЖНО: не используется в тихом режиме звонка (CallMonitorService / VoiceGuard) — там ничего не показываем.
 */
object ProgressLogic {
    /** Этапы: (с какой миллисекунды, ключ строки). Первый этап всегда st_started. */
    val VOICE = listOf(0L to "st_started", 700L to "st_upload", 2500L to "st_voice", 7000L to "st_transcribe")
    val VIDEO = listOf(0L to "st_started", 700L to "st_upload", 3000L to "st_video", 12000L to "st_voice")
    val IMAGE = listOf(0L to "st_started", 700L to "st_upload", 2000L to "st_image")
    val RECEIPT = listOf(0L to "st_started", 700L to "st_upload", 1800L to "st_receipt")
    val LINK = listOf(0L to "st_started", 900L to "st_link")
    val TEXT = listOf(0L to "st_started", 900L to "st_text")
    val NUMBER = listOf(0L to "st_started", 900L to "st_number")
    val SERVER = listOf(0L to "st_server")
    val QR = listOf(0L to "st_qr")

    fun stageKey(stages: List<Pair<Long, String>>, elapsedMs: Long): String =
        stages.lastOrNull { elapsedMs >= it.first }?.second ?: stages.firstOrNull()?.second ?: "st_started"

    fun elapsedText(elapsedMs: Long): String = S.f("st_elapsed", (elapsedMs / 1000).toInt())
}

/** Вид: [спиннер] Подпись этапа … 3 с. Сам обновляет секунды, пока прикреплён к окну. */
class ProgressStatus(c: Context) : LinearLayout(c) {
    private val label: TextView
    private val elapsed: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var t0 = 0L
    private var stages: List<Pair<Long, String>> = ProgressLogic.VOICE.take(1)
    private var fixedStage: String? = null
    var running = false; private set
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            refresh()
            handler.postDelayed(this, 500)
        }
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        tag = TAG
        background = Ui.rounded(c, Ui.PRIMARY_SOFT, 16, Ui.PRIMARY_SOFT)
        setPadding(Ui.dp(c, 16), Ui.dp(c, 14), Ui.dp(c, 16), Ui.dp(c, 14))
        layoutParams = Ui.lp(c, 8, 8)
        addView(ProgressBar(c).apply {
            isIndeterminate = true
            layoutParams = LayoutParams(Ui.dp(c, 24), Ui.dp(c, 24)).apply { rightMargin = Ui.dp(c, 14) }
            contentDescription = S.t("st_started")
        })
        label = Ui.text(c, S.t("st_started"), 15f, true, Ui.INK).apply { layoutParams = LayoutParams(0, -2, 1f) }
        addView(label)
        elapsed = Ui.caption(c, "").apply { setPadding(Ui.dp(c, 10), 0, 0, 0) }
        addView(elapsed)
        // экранные дикторы озвучивают смену этапа
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    fun start(stages: List<Pair<Long, String>>) {
        this.stages = stages; fixedStage = null
        t0 = System.currentTimeMillis(); running = true
        refresh()
        handler.removeCallbacks(tick); handler.postDelayed(tick, 500)
    }

    /** Явный этап (например, «Чтение QR-кода…» на устройстве). */
    fun stage(key: String) { fixedStage = key; refresh() }

    fun stop() { running = false; handler.removeCallbacks(tick) }

    fun labelText(): String = label.text.toString()
    fun elapsedMs(): Long = System.currentTimeMillis() - t0

    private fun refresh() {
        val ms = elapsedMs()
        label.text = S.t(fixedStage ?: ProgressLogic.stageKey(stages, ms))
        elapsed.text = ProgressLogic.elapsedText(ms)
    }

    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); handler.removeCallbacks(tick) }

    companion object { const val TAG = "shield_progress" }
}

object Run {
    /**
     * Запустить долгую работу со статусом: сразу показывает «Проверка запущена…» в [box] (старое содержимое
     * убирается), блокирует [triggers] на время работы, по окончании убирает статус и вызывает [done].
     * Если [retry] задан, при ошибке показывает понятное сообщение и кнопку «Проверить ещё раз».
     */
    fun <T> withStatus(
        box: ViewGroup,
        stages: List<Pair<Long, String>>,
        vararg triggers: View?,
        retry: (() -> Unit)? = null,
        work: () -> T,
        done: (Result<T>) -> Unit,
    ): ProgressStatus {
        val c = box.context
        box.removeAllViews()
        val st = ProgressStatus(c)
        box.addView(st)
        st.start(stages)
        triggers.forEach { it?.isEnabled = false }
        Ui.bg(work) { r ->
            st.stop()
            triggers.forEach { it?.isEnabled = true }
            val act = c as? android.app.Activity
            if (act != null && (act.isFinishing || act.isDestroyed)) return@bg
            box.removeView(st)
            if (r.isFailure && retry != null) {
                showError(box, r.exceptionOrNull(), retry)
            }
            done(r)
        }
        return st
    }

    /** Ошибка + «Проверить ещё раз». */
    fun showError(box: ViewGroup, e: Throwable?, retry: () -> Unit) {
        val c = box.context
        box.addView(Ui.callout(c, "yellow", R.drawable.ic_warning, S.f("st_failed", e?.let { Api.describe(it) } ?: "—"), true))
        box.addView(Ui.button(c, S.t("retry_check"), Ui.BLUE, R.drawable.ic_verified) { retry() })
    }

    /** Есть ли сейчас на экране индикатор (для тестов). */
    fun find(root: View): ProgressStatus? = root.findViewWithTag(ProgressStatus.TAG)
}

