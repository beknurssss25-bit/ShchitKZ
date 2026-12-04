package kz.shield.app

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.view.WindowCompat
import com.google.android.material.button.MaterialButton
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Единый строгий стиль «Щит KZ» (Material 3, светлая и тёмная темы).
 * Палитра: глубокий синий + нейтральные серые. Красный / янтарный / зелёный — ТОЛЬКО уровни риска.
 * Типографика: заголовок экрана 22, секция 12 (капс), основной текст 15-16, подпись 13.
 * Экраны строятся кодом; цвета берутся из res/values(-night)/colors.xml.
 */
object Ui {
    private var rc: Context? = null
    fun init(c: Context) { rc = c.applicationContext }
    private fun col(@ColorRes id: Int): Int = (rc ?: error("Ui.init")).getColor(id)

    val BG get() = col(R.color.sh_bg)
    val SURFACE get() = col(R.color.sh_surface)
    val SURFACE2 get() = col(R.color.sh_surface_var)
    val STROKE get() = col(R.color.sh_stroke)
    val INK get() = col(R.color.sh_ink)
    val MUTED get() = col(R.color.sh_muted)
    val PRIMARY get() = col(R.color.sh_primary)
    val ON_PRIMARY get() = col(R.color.sh_on_primary)
    val PRIMARY_SOFT get() = col(R.color.sh_primary_soft)
    val RED get() = col(R.color.risk_red)
    val YELLOW get() = col(R.color.risk_amber)
    val GREEN get() = col(R.color.risk_green)
    // Совместимость со старым API экранов: BLUE/VIOLET = основной цвет, GREY = вторичная (контурная) кнопка
    val BLUE get() = PRIMARY
    val VIOLET get() = PRIMARY
    val GREY get() = MUTED

    private val pool = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())

    /**
     * Работа в фоне, результат — на главном потоке.
     * Ловит любой Throwable и в работе, и в колбэке: колбэк больше не может закрыть приложение.
     */
    fun <T> bg(work: () -> T, done: (Result<T>) -> Unit) {
        pool.execute {
            val r = try {
                Result.success(work())
            } catch (t: Throwable) {
                Result.failure(t)
            }
            main.post {
                try {
                    done(r)
                } catch (t: Throwable) {
                    CrashLog.record(rc, t)
                }
            }
        }
    }

    fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()
    fun isNight(c: Context) = (c.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    fun rounded(c: Context, fill: Int, radiusDp: Int, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(c, radiusDp).toFloat()
            if (stroke != null) setStroke(dp(c, 1), stroke)
        }

    // ---------- уровни риска ----------
    fun levelColor(level: String): Int = when (level) {
        "red" -> RED; "yellow" -> YELLOW; "green", "saved" -> GREEN
        "checking" -> PRIMARY
        else -> col(R.color.risk_unknown)
    }
    fun levelSoft(level: String): Int = when (level) {
        "red" -> col(R.color.risk_red_soft); "yellow" -> col(R.color.risk_amber_soft); "green", "saved" -> col(R.color.risk_green_soft)
        "checking" -> PRIMARY_SOFT
        else -> SURFACE2
    }
    @DrawableRes fun levelIcon(level: String): Int = when (level) {
        "red" -> R.drawable.ic_error; "yellow" -> R.drawable.ic_warning; "green", "saved" -> R.drawable.ic_check_circle
        "mic" -> R.drawable.ic_mic; "checking" -> R.drawable.ic_phone
        else -> R.drawable.ic_help
    }
    /** 2.5.4: заголовок результата проверки ФАЙЛА чека (фото/скрин/PDF) — свой, не от проверки ссылок. */
    fun receiptFileTitle(j: JSONObject): String {
        val level = j.optString("level", "unknown")
        val k = when {
            level == "green" -> "rfile_green"
            level == "red" -> "rfile_red"
            level == "yellow" && j.optBoolean("clean_noqr") -> "rfile_noqr_ok"
            level == "yellow" -> "rfile_yellow"
            else -> return levelTitle(level, "receipt")
        }
        return S.t(k)
    }

    fun levelTitle(level: String, kind: String = "call"): String {
        val k = when (kind) { "link" -> "link_$level"; "receipt" -> "rcpt_$level"; "text" -> "text_$level"; "media" -> "media_$level"; "voice" -> "voice_$level"; else -> "lvl_$level" }
        val t = S.t(k)
        return if (t == k) S.t("lvl_$level").let { if (it == "lvl_$level") S.t("lvl_unknown") else it } else t
    }

    // ---------- базовые элементы ----------
    fun icon(c: Context, @DrawableRes res: Int, tint: Int, sizeDp: Int = 24): ImageView = ImageView(c).apply {
        setImageDrawable(c.getDrawable(res)?.mutate())
        imageTintList = ColorStateList.valueOf(tint)
        layoutParams = LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp))
    }

    /** Значок в скруглённой плашке (используется в списках и карточках). */
    fun badge(c: Context, @DrawableRes res: Int, tint: Int, fill: Int, sizeDp: Int = 40, radiusDp: Int = 12): FrameLayout =
        FrameLayout(c).apply {
            background = rounded(c, fill, radiusDp)
            layoutParams = LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp))
            addView(icon(c, res, tint, sizeDp / 2).apply {
                layoutParams = FrameLayout.LayoutParams(dp(c, sizeDp / 2), dp(c, sizeDp / 2), Gravity.CENTER)
            })
        }

    /** Роли текста: h1 22 / h2 17 / body 15 / caption 13 / label 12 капс. */
    fun text(c: Context, s: String, size: Float = 15f, bold: Boolean = false, color: Int = INK) =
        TextView(c).apply {
            text = s; setTextSize(TypedValue.COMPLEX_UNIT_SP, size); setTextColor(color)
            typeface = if (bold) Typeface.create("sans-serif-medium", Typeface.BOLD) else Typeface.create("sans-serif", Typeface.NORMAL)
            setPadding(0, dp(c, 2), 0, dp(c, 2))
            setLineSpacing(0f, 1.18f)
        }

    fun h1(c: Context, s: String, color: Int = INK) = text(c, s, 22f, true, color)
    fun h2(c: Context, s: String, color: Int = INK) = text(c, s, 17f, true, color)
    fun body(c: Context, s: String, color: Int = INK) = text(c, s, 15f, false, color)
    fun caption(c: Context, s: String, color: Int = MUTED) = text(c, s, 13f, false, color)
    fun label(c: Context, s: String) = text(c, s.uppercase(), 12f, true, MUTED).apply {
        letterSpacing = 0.08f
        setPadding(dp(c, 4), dp(c, 18), 0, dp(c, 6))
    }

    fun lp(c: Context, top: Int = 6, bottom: Int = 6) =
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(c, top); bottomMargin = dp(c, bottom) }

    /**
     * Кнопка. color: BLUE/прочее = основная (залитая), GREY = вторичная (контур), RED = опасное действие.
     * icon — необязательный значок слева.
     */
    fun button(c: Context, s: String, color: Int = BLUE, @DrawableRes icon: Int = 0, onClick: (View) -> Unit) =
        MaterialButton(c).apply {
            text = s; isAllCaps = false; setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            val secondary = color == GREY
            val danger = color == RED
            if (secondary) {
                backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                strokeWidth = dp(c, 1); strokeColor = ColorStateList.valueOf(STROKE)
                setTextColor(INK); iconTint = ColorStateList.valueOf(INK)
            } else {
                backgroundTintList = ColorStateList.valueOf(if (danger) RED else PRIMARY)
                setTextColor(if (danger) Color.WHITE else ON_PRIMARY)
                iconTint = ColorStateList.valueOf(if (danger) Color.WHITE else ON_PRIMARY)
            }
            if (icon != 0) { setIconResource(icon); iconPadding = dp(c, 10); iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START }
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            cornerRadius = dp(c, 14)
            // insetTop/Bottom у MaterialButton по умолчанию 6 dp — из-за этого соседние кнопки «прыгают».
            insetTop = 0; insetBottom = 0
            minHeight = dp(c, 52)
            minimumHeight = dp(c, 52)
            layoutParams = lp(c)
            setOnClickListener(onClick)
        }

    /** Карточка. bg: SURFACE = нейтральная, RED/YELLOW/GREEN = тонированная под уровень риска, BLUE = информационная. */
    fun card(c: Context, bg: Int): LinearLayout = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        val (fill, stroke) = when (bg) {
            RED -> levelSoft("red") to RED
            YELLOW -> levelSoft("yellow") to YELLOW
            GREEN -> levelSoft("green") to GREEN
            PRIMARY -> PRIMARY_SOFT to PRIMARY_SOFT
            else -> SURFACE to STROKE
        }
        background = rounded(c, fill, 16, stroke)
        setPadding(dp(c, 16), dp(c, 14), dp(c, 16), dp(c, 14))
        layoutParams = lp(c, 6, 6)
    }

    /** Пояснение со значком слева: kind = red / yellow / green / info. */
    fun callout(c: Context, kind: String, @DrawableRes res: Int, message: String, bold: Boolean = false, onClick: (() -> Unit)? = null): LinearLayout {
        val bgColor = when (kind) { "red" -> RED; "yellow" -> YELLOW; "green" -> GREEN; else -> PRIMARY }
        val accent = when (kind) { "red" -> RED; "yellow" -> YELLOW; "green" -> GREEN; else -> PRIMARY }
        val card = card(c, bgColor)
        card.orientation = LinearLayout.HORIZONTAL
        card.gravity = Gravity.CENTER_VERTICAL
        card.addView(icon(c, res, if (kind == "info") PRIMARY else accent, 24).apply {
            (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(c, 14)
        })
        card.addView(text(c, message, 15f, bold, INK).apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        if (onClick != null) {
            card.addView(icon(c, R.drawable.ic_chevron, MUTED, 24))
            ripple(c, card); card.isClickable = true; card.setOnClickListener { onClick() }
        }
        return card
    }

    // ---------- метки номеров ----------
    /** Два сегмента «Мошенник» / «Проверенный». Выбранный залит цветом (красный/зелёный); повторное нажатие снимает метку. */
    fun labelRow(c: Context, current: Label, onPick: (Label) -> Unit): LinearLayout = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL
        isBaselineAligned = false
        layoutParams = lp(c)
        val h = dp(c, 52)
        fun seg(label: Label, tint: Int, @DrawableRes ic: Int, first: Boolean) {
            val sel = current == label
            val b = button(c, Labels.title(label), if (sel) BLUE else GREY, ic) { onPick(label) }
            b.apply {
                textSize = 14f; iconPadding = dp(c, 6)
                minHeight = h; minimumHeight = h
                layoutParams = LinearLayout.LayoutParams(0, h, 1f).apply { if (first) rightMargin = dp(c, 6) }
                if (sel) {
                    backgroundTintList = ColorStateList.valueOf(tint)
                    setTextColor(Color.WHITE); iconTint = ColorStateList.valueOf(Color.WHITE)
                } else iconTint = ColorStateList.valueOf(tint)
                contentDescription = Labels.title(label) + if (sel) " ✓" else ""
            }
            addView(b)
        }
        seg(Label.SCAM, RED, R.drawable.ic_scam, true)
        seg(Label.TRUSTED, GREEN, R.drawable.ic_check_circle, false)
    }

    /** Маленькая плашка метки для строки списка. */
    fun labelChip(c: Context, label: Label): LinearLayout? {
        if (label == Label.NONE) return null
        val scam = label == Label.SCAM
        val tint = if (scam) RED else GREEN
        return LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(c, levelSoft(if (scam) "red" else "green"), 10, tint)
            setPadding(dp(c, 6), dp(c, 2), dp(c, 8), dp(c, 2))
            addView(icon(c, if (scam) R.drawable.ic_scam else R.drawable.ic_check_circle, tint, 14).apply {
                (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(c, 4)
            })
            addView(text(c, Labels.title(label), 12f, true, tint))
        }
    }

    /** Плашка «Одноразовый номер» (янтарная, рядом с метками «Мошенник»/«Проверенный»). */
    fun disposableChip(c: Context): LinearLayout = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = rounded(c, levelSoft("yellow"), 10, YELLOW)
        setPadding(dp(c, 6), dp(c, 2), dp(c, 8), dp(c, 2))
        addView(icon(c, R.drawable.ic_warning, YELLOW, 14).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(c, 4) })
        addView(text(c, S.t("lbl_disposable"), 12f, true, YELLOW))
        contentDescription = S.t("lbl_disposable")
    }

    private fun ripple(c: Context, v: View) {
        val tv = TypedValue()
        if (c.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true) && tv.resourceId != 0)
            v.foreground = c.getDrawable(tv.resourceId)
    }

    fun item(@DrawableRes icon: Int, title: String, action: () -> Unit) = Triple(icon, title, action)

    /** Группа пунктов меню в одной карточке: значок, название, стрелка; между пунктами тонкая линия. */
    fun menuGroup(c: Context, items: List<Triple<Int, String, () -> Unit>>): LinearLayout {
        val card = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(c, SURFACE, 16, STROKE)
            clipToOutline = true
            layoutParams = lp(c, 0, 6)
        }
        items.forEachIndexed { i, (icon, title, action) ->
            val row = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(c, 14), dp(c, 12), dp(c, 12), dp(c, 12))
                minimumHeight = dp(c, 64)
                isClickable = true; isFocusable = true
                setOnClickListener { action() }
            }
            ripple(c, row)
            row.addView(badge(c, icon, PRIMARY, PRIMARY_SOFT, 40).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(c, 14) })
            row.addView(text(c, title, 16f, false, INK).apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
            row.addView(icon(c, R.drawable.ic_chevron, MUTED, 22))
            card.addView(row)
            if (i < items.lastIndex) card.addView(View(c).apply {
                setBackgroundColor(STROKE)
                layoutParams = LinearLayout.LayoutParams(-1, dp(c, 1)).apply { leftMargin = dp(c, 68) }
            })
        }
        return card
    }

    fun input(c: Context, hint: String, multiline: Boolean = false) = EditText(c).apply {
        this.hint = hint; setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTextColor(INK); setHintTextColor(MUTED)
        inputType = if (multiline) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        background = rounded(c, SURFACE, 14, STROKE)
        setPadding(dp(c, 16), dp(c, 14), dp(c, 16), dp(c, 14))
        layoutParams = lp(c)
        if (multiline) { minLines = 4; gravity = Gravity.TOP }
    }

    /** Шкала риска 0–100. */
    fun riskBar(c: Context, risk: Int, fill: Int, track: Int): FrameLayout = FrameLayout(c).apply {
        layoutParams = LinearLayout.LayoutParams(-1, dp(c, 8)).apply { topMargin = dp(c, 6); bottomMargin = dp(c, 8) }
        background = rounded(c, track, 4)
        val bar = View(c).apply { background = rounded(c, fill, 4) }
        addView(bar, FrameLayout.LayoutParams(0, -1))
        post { bar.layoutParams = FrameLayout.LayoutParams((width * risk.coerceIn(0, 100) / 100f).toInt().coerceAtLeast(dp(c, 8)), -1); bar.requestLayout() }
    }

    // ---------- каркас экранов ----------
    private fun systemBars(a: Activity, color: Int, navColor: Int = BG, lightIcons: Boolean = !isNight(a)) {
        a.window.statusBarColor = color
        a.window.navigationBarColor = navColor
        val ic = WindowCompat.getInsetsController(a.window, a.window.decorView)
        ic.isAppearanceLightStatusBars = lightIcons
        ic.isAppearanceLightNavigationBars = !isNight(a)
    }

    /** Экран с прокруткой. Для вложенных экранов сверху — строка заголовка со стрелкой «назад». */
    fun page(a: Activity, title: String): LinearLayout {
        init(a)
        a.title = title
        systemBars(a, BG)
        val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BG) }
        val scroll = ScrollView(a).apply { isFillViewport = true; layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
        val col = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(a, 20), dp(a, 8), dp(a, 20), dp(a, 32))
        }
        if (a !is MainActivity) {
            root.addView(LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(a, 8), dp(a, 8), dp(a, 20), dp(a, 4))
                val back = FrameLayout(a).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(a, 48), dp(a, 48))
                    isClickable = true; isFocusable = true
                    contentDescription = S.t("close")
                    addView(icon(a, R.drawable.ic_arrow_back, INK, 24).apply { layoutParams = FrameLayout.LayoutParams(dp(a, 24), dp(a, 24), Gravity.CENTER) })
                    setOnClickListener { a.finish() }
                }
                ripple(a, back)
                addView(back)
                addView(h1(a, title).apply { setPadding(dp(a, 4), 0, 0, 0) })
            })
        }
        scroll.addView(col)
        root.addView(scroll)
        a.setContentView(root)
        return col
    }

    /**
     * Каркас экрана без прокрутки: заголовок со стрелкой «назад» и контейнер на всю оставшуюся высоту
     * (для списков с FAB, свайпом и т.п.).
     */
    fun frame(a: Activity, title: String): android.widget.FrameLayout {
        init(a)
        a.title = title
        systemBars(a, BG)
        val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BG) }
        root.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(a, 8), dp(a, 8), dp(a, 20), dp(a, 4))
            val back = FrameLayout(a).apply {
                layoutParams = LinearLayout.LayoutParams(dp(a, 48), dp(a, 48))
                isClickable = true; isFocusable = true
                contentDescription = S.t("close")
                addView(icon(a, R.drawable.ic_arrow_back, INK, 24).apply { layoutParams = FrameLayout.LayoutParams(dp(a, 24), dp(a, 24), Gravity.CENTER) })
                setOnClickListener { a.finish() }
            }
            ripple(a, back)
            addView(back)
            addView(h1(a, title).apply { setPadding(dp(a, 4), 0, 0, 0) })
        })
        val content = FrameLayout(a).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
        root.addView(content)
        a.setContentView(root)
        return content
    }

    /** Переключатель языка РУС | ҚАЗ. */
    fun langSwitch(c: Context, onChange: (String) -> Unit): LinearLayout = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL
        background = rounded(c, SURFACE2, 20, STROKE)
        setPadding(dp(c, 3), dp(c, 3), dp(c, 3), dp(c, 3))
        for ((code, label) in listOf("ru" to S.t("lang_ru"), "kk" to S.t("lang_kk"))) {
            val sel = S.lang == code
            addView(text(c, label, 13f, true, if (sel) ON_PRIMARY else MUTED).apply {
                gravity = Gravity.CENTER
                background = if (sel) rounded(c, PRIMARY, 17) else null
                setPadding(dp(c, 14), dp(c, 6), dp(c, 14), dp(c, 6))
                setOnClickListener { if (!sel) onChange(code) }
            })
        }
    }

    /** Верхняя строка главного экрана: знак, название, переключатель языка. */
    fun topBar(c: Context, brand: String, onLang: (String) -> Unit): LinearLayout = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(c, 8); bottomMargin = dp(c, 12) }
        addView(badge(c, R.drawable.ic_shield, ON_PRIMARY, PRIMARY, 36, 10).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(c, 12) })
        addView(text(c, brand, 18f, true).apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        addView(langSwitch(c, onLang))
    }

    /** Карточка состояния защиты: on = true включена, false выключена, null = не поддерживается. */
    fun statusCard(c: Context, on: Boolean?, title: String, sub: String, actionLabel: String?, onAction: () -> Unit): LinearLayout {
        val level = when (on) { true -> "green"; false -> "yellow"; null -> "unknown" }
        val card = card(c, SURFACE)
        card.orientation = LinearLayout.VERTICAL
        card.setPadding(dp(c, 18), dp(c, 18), dp(c, 18), dp(c, 14))
        val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(badge(c, if (on == true) R.drawable.ic_verified else if (on == false) R.drawable.ic_warning else R.drawable.ic_shield,
            Color.WHITE, levelColor(level), 48, 14).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(c, 14) })
        val tx = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        tx.addView(text(c, S.t("status_hdr").uppercase(), 11f, true, MUTED).apply { letterSpacing = 0.08f })
        tx.addView(text(c, title, 17f, true))
        row.addView(tx)
        card.addView(row)
        card.addView(caption(c, sub).apply { setPadding(0, dp(c, 10), 0, dp(c, 2)) })
        if (actionLabel != null) card.addView(button(c, actionLabel, PRIMARY, R.drawable.ic_verified) { onAction() })
        return card
    }

    /** Главная кнопка-плашка (проверка звонка). */
    fun cta(c: Context, title: String, sub: String, @DrawableRes res: Int, onClick: (View) -> Unit): LinearLayout {
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(c, PRIMARY, 18)
            setPadding(dp(c, 18), dp(c, 16), dp(c, 14), dp(c, 16))
            layoutParams = lp(c, 6, 6)
            isClickable = true; isFocusable = true
            setOnClickListener(onClick)
        }
        ripple(c, row)
        row.addView(badge(c, res, ON_PRIMARY, Color.argb(36, 255, 255, 255), 44, 12).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(c, 14) })
        val tx = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        tx.addView(text(c, title, 17f, true, ON_PRIMARY))
        tx.addView(text(c, sub, 13f, false, ON_PRIMARY).apply { alpha = 0.8f })
        row.addView(tx)
        row.addView(icon(c, R.drawable.ic_chevron, ON_PRIMARY, 24))
        return row
    }

    /** Карточка результата проверки (ссылка / СМС / звонок): значок уровня, заголовок, шкала риска, причины. */
    fun resultCard(c: Context, j: JSONObject, kind: String, title: String? = null): LinearLayout {
        val level = j.optString("level", "unknown")
        val accent = levelColor(level)
        val card = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(c, levelSoft(level), 16, accent)
            setPadding(dp(c, 18), dp(c, 16), dp(c, 18), dp(c, 16))
            layoutParams = lp(c, 8, 8)
        }
        val head = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(badge(c, levelIcon(level), Color.WHITE, accent, 44, 22).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(c, 14) })
        head.addView(text(c, title ?: levelTitle(level, kind), 20f, true).apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        card.addView(head)
        if (j.has("risk")) {
            val risk = j.optInt("risk").coerceIn(0, 100)
            card.addView(text(c, S.f("risk", risk), 13f, true, MUTED).apply { setPadding(0, dp(c, 12), 0, 0) })
            card.addView(riskBar(c, risk, accent, STROKE))
        }
        val reasons = j.optJSONArray("reasons")
        if (reasons != null) for (i in 0 until reasons.length()) {
            val r = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
            r.addView(View(c).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent) }
                layoutParams = LinearLayout.LayoutParams(dp(c, 6), dp(c, 6)).apply { topMargin = dp(c, 9); rightMargin = dp(c, 10) }
            })
            r.addView(body(c, reasons.optString(i)).apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
            card.addView(r)
        }
        if (j.optBoolean("offline")) card.addView(caption(c, S.t("offline_note")).apply { setPadding(0, dp(c, 8), 0, 0) })
        return card
    }
}
