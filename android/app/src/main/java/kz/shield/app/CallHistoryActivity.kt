package kz.shield.app

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * «История звонков»: входящие звонки, которые видит приложение (новые сверху, до 500).
 * Строка: цветной значок результата, номер, плашка метки, время · как принято решение, статус сервера.
 * Нажатие — детали; долгое нажатие — быстрая смена метки.
 */
class CallHistoryActivity : AppCompatActivity() {
    private val items = mutableListOf<CallHistory.Entry>()
    private val receipts = mutableListOf<ReceiptStore.Entry>()
    /** "calls" | "receipts" (v2.3: вкладка «Чеки») */
    private var tab = "calls"
    private lateinit var tabsBox: LinearLayout
    private lateinit var emptyText: FrameLayout
    private lateinit var recycler: RecyclerView
    private lateinit var emptyBox: FrameLayout
    private lateinit var countText: TextView
    private lateinit var clearBtn: View
    private lateinit var adapter: Adapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tab = if (intent.getStringExtra("tab") == "receipts") "receipts" else "calls"
        val host = Ui.frame(this, S.t("hist_title"))
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@CallHistoryActivity, 20), Ui.dp(this@CallHistoryActivity, 4), Ui.dp(this@CallHistoryActivity, 20), 0)
        }
        tabsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(this@CallHistoryActivity, 8) }
        }
        column.addView(tabsBox)
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(this@CallHistoryActivity, 4) }
        }
        countText = Ui.caption(this, "").apply {
            setPadding(Ui.dp(this@CallHistoryActivity, 4), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        head.addView(countText)
        val h = Ui.dp(this, 40)
        clearBtn = Ui.button(this, S.t("hist_clear"), Ui.GREY, R.drawable.ic_delete) { confirmClear() }.apply {
            minHeight = h; minimumHeight = h; textSize = 14f
            layoutParams = LinearLayout.LayoutParams(-2, h)
        }
        head.addView(clearBtn)
        column.addView(head)

        recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@CallHistoryActivity)
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            setPadding(0, Ui.dp(this@CallHistoryActivity, 4), 0, Ui.dp(this@CallHistoryActivity, 16))
            clipToPadding = false
        }
        adapter = Adapter()
        recycler.adapter = adapter
        column.addView(recycler)
        emptyBox = FrameLayout(this).apply { visibility = View.GONE }
        emptyText = emptyBox
        column.addView(emptyBox)
        host.addView(column, FrameLayout.LayoutParams(-1, -1))
        reload()
    }

    override fun onResume() {
        super.onResume()
        if (::adapter.isInitialized) reload()
    }

    /** Сегменты «Звонки · n | Чеки · n» — как вкладки в «Мои метки». */
    private fun renderTabs() {
        tabsBox.removeAllViews()
        val a = this
        val seg = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            background = Ui.rounded(a, Ui.SURFACE2, 20, Ui.STROKE)
            setPadding(Ui.dp(a, 3), Ui.dp(a, 3), Ui.dp(a, 3), Ui.dp(a, 3))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        for ((key, n) in listOf("calls" to items.size, "receipts" to receipts.size)) {
            val sel = tab == key
            seg.addView(Ui.text(a, S.t("htab_$key") + " · " + n, 14f, true, if (sel) Ui.ON_PRIMARY else Ui.MUTED).apply {
                gravity = Gravity.CENTER
                background = if (sel) Ui.rounded(a, Ui.PRIMARY, 17) else null
                setPadding(Ui.dp(a, 10), Ui.dp(a, 9), Ui.dp(a, 10), Ui.dp(a, 9))
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                isClickable = true
                contentDescription = S.t("htab_$key")
                setOnClickListener { if (!sel) { tab = key; reload() } }
            })
        }
        tabsBox.addView(seg)
    }

    private fun reload() {
        items.clear()
        items.addAll(CallHistory.all(this))
        receipts.clear()
        receipts.addAll(ReceiptStore.all(this))
        renderTabs()
        adapter.notifyDataSetChanged()
        emptyText.removeAllViews()
        emptyText.addView(if (tab == "calls") Ui.callout(this, "info", R.drawable.ic_history, S.t("hist_empty"))
            else Ui.callout(this, "info", R.drawable.ic_receipt, S.t("rh_empty")))
        val none = if (tab == "calls") items.isEmpty() else receipts.isEmpty()
        emptyBox.visibility = if (none) View.VISIBLE else View.GONE
        recycler.visibility = if (none) View.GONE else View.VISIBLE
        clearBtn.visibility = if (none) View.GONE else View.VISIBLE
        countText.text = if (none) "" else S.f("hist_count", if (tab == "calls") items.size else receipts.size)
    }

    private fun confirmClear() {
        MaterialAlertDialogBuilder(this)
            .setTitle(S.t("hist_clear_title"))
            .setMessage(S.t(if (tab == "calls") "hist_clear_msg" else "rh_clear_msg"))
            .setPositiveButton(S.t("hist_clear")) { _, _ ->
                if (tab == "calls") CallHistory.clear(this) else ReceiptStore.clear(this)
                Toast.makeText(this, S.t("hist_cleared"), Toast.LENGTH_SHORT).show()
                reload()
            }
            .setNegativeButton(S.t("cancel"), null)
            .show()
    }

    private fun openDetails(e: CallHistory.Entry) =
        startActivity(Intent(this, CallDetailActivity::class.java).putExtra("id", e.id))

    /** Долгое нажатие: быстрые действия с меткой. Метка применяется ко всем записям этого номера. */
    private fun quickMenu(e: CallHistory.Entry) {
        val hasNumber = Blacklist.normalize(e.number) != null
        val names = mutableListOf<String>()
        val acts = mutableListOf<() -> Unit>()
        if (hasNumber) {
            names += S.t("lbl_scam"); acts += { Labels.set(this, e.number, Label.SCAM); Ui.bg({ Api.report(this, e.number) }) { }; reload() }
            names += S.t("lbl_trusted"); acts += { Labels.set(this, e.number, Label.TRUSTED); reload() }
            if (Labels.get(this, e.number) != Label.NONE) { names += S.t("lbl_remove"); acts += { Labels.set(this, e.number, Label.NONE); reload() } }
        }
        names += S.t("hist_details"); acts += { openDetails(e) }
        MaterialAlertDialogBuilder(this)
            .setTitle(CallHistory.numberText(e))
            .setItems(names.toTypedArray()) { _, i -> acts[i]() }
            .show()
    }

    private fun openReceipt(e: ReceiptStore.Entry) =
        startActivity(Intent(this, ReceiptCheckActivity::class.java).putExtra("receipt_id", e.id))

    private fun receiptMenu(e: ReceiptStore.Entry) {
        val names = mutableListOf(S.t("hist_details")); val acts = mutableListOf<() -> Unit>({ openReceipt(e) })
        if (e.url.isNotEmpty()) {
            names += S.t("rh_copy"); acts += {
                (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("url", e.url))
                Toast.makeText(this, S.t("copied"), Toast.LENGTH_SHORT).show()
            }
        }
        MaterialAlertDialogBuilder(this).setTitle(ReceiptStore.title(e))
            .setItems(names.toTypedArray()) { _, i -> acts[i]() }.show()
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = if (tab == "calls") items.size else receipts.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val a = this@CallHistoryActivity
            val card = Ui.card(a, Ui.SURFACE)
            card.orientation = LinearLayout.HORIZONTAL
            card.gravity = Gravity.CENTER_VERTICAL
            card.isClickable = true; card.isFocusable = true
            val slot = LinearLayout(a).apply {
                layoutParams = LinearLayout.LayoutParams(Ui.dp(a, 40), Ui.dp(a, 40)).apply { rightMargin = Ui.dp(a, 14) }
            }
            val mid = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
            val top = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val number = Ui.text(a, "", 17f, true)
            val chip = FrameLayout(a).apply { layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = Ui.dp(a, 8) } }
            top.addView(number); top.addView(chip)
            val disp = FrameLayout(a).apply { layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = Ui.dp(a, 4) } }
            val l2 = Ui.caption(a, "")
            val l3 = Ui.caption(a, "")
            val tags = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            mid.addView(top); mid.addView(disp); mid.addView(l2); mid.addView(l3); mid.addView(tags)
            card.addView(slot); card.addView(mid)
            card.addView(Ui.icon(a, R.drawable.ic_chevron, Ui.MUTED, 22))
            card.layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(a, 8) }
            return Holder(card, slot, number, chip, l2, l3, tags, disp)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            if (tab == "receipts") { bindReceipt(h, receipts[position]); return }
            val a = this@CallHistoryActivity
            val e = items[position]
            // Сбой/обработка не завершилась — серый значок; иначе цвет результата.
            val level = when {
                e.crash.isNotEmpty() -> "unknown"
                e.processing -> "checking"
                else -> e.level
            }
            h.slot.removeAllViews()
            h.slot.addView(Ui.badge(a, Ui.levelIcon(level), Ui.levelColor(level), Ui.levelSoft(level), 40))
            h.number.text = CallHistory.numberText(e)
            h.chip.removeAllViews()
            if (e.number.isNotEmpty()) Ui.labelChip(a, Labels.get(a, e.number))?.let { h.chip.addView(it) }
            h.disp.removeAllViews()
            if (e.number.isNotEmpty() && DisposableNumbers.get(a, e.number) != null) h.disp.addView(Ui.disposableChip(a))
            h.disp.visibility = if (h.disp.childCount == 0) View.GONE else View.VISIBLE
            h.l2.text = CallHistory.timeShort(e.time) + " · " + CallHistory.sourceText(e)
            val status = if (e.crash.isNotEmpty()) S.t("h_crash") else NumberCheckUi.historyTitle(a, e)
            val geo = e.geo.ifEmpty { NumberPrefix.line(e.number) }
            val mark = if (RepeatScam.marked(a, e.number, currentIsScam = e.level == "red" && !e.processing)) " · " + RepeatScam.badge() else ""
            h.l3.text = status + (if (geo.isNotEmpty()) " · " + geo else "") + mark + " · " + S.t("h_server") + ": " + CallHistory.serverText(e.server)
            h.tags.removeAllViews()
            fun tag(text: String) = h.tags.addView(Ui.text(a, text, 12f, true, Ui.RED).apply {
                background = Ui.rounded(a, Ui.levelSoft("red"), 8, Ui.RED)
                setPadding(Ui.dp(a, 8), Ui.dp(a, 2), Ui.dp(a, 8), Ui.dp(a, 2))
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = Ui.dp(a, 6); rightMargin = Ui.dp(a, 6) }
            })
            if (e.auto) tag(S.t("tag_auto"))
            if (e.crash.isNotEmpty()) tag(S.t("tag_crash"))
            h.tags.visibility = if (h.tags.childCount == 0) View.GONE else View.VISIBLE
            h.itemView.setOnClickListener { openDetails(e) }
            h.itemView.setOnLongClickListener { quickMenu(e); true }
        }

        /** Строка чека: значок вердикта, сумма · получатель (или сайт), время · источник, вердикт · сайт. */
        private fun bindReceipt(h: Holder, e: ReceiptStore.Entry) {
            val a = this@CallHistoryActivity
            h.slot.removeAllViews()
            h.slot.addView(Ui.badge(a, Ui.levelIcon(e.level), Ui.levelColor(e.level), Ui.levelSoft(e.level), 40))
            h.number.text = ReceiptStore.title(e)
            h.chip.removeAllViews()
            h.disp.removeAllViews(); h.disp.visibility = View.GONE
            h.l2.text = CallHistory.timeShort(e.time) + " · " + ReceiptStore.sourceText(e.source)
            h.l3.text = (if (e.url.isNotEmpty()) Ui.levelTitle(e.level, "receipt") else Ui.receiptFileTitle(e.result())) +
                (if (e.host.isNotEmpty() && e.amount.isNotEmpty()) " · " + e.host else "")
            h.tags.removeAllViews()
            if (e.verdict == "lookalike") h.tags.addView(Ui.text(a, S.t("rh_fake"), 12f, true, Ui.RED).apply {
                background = Ui.rounded(a, Ui.levelSoft("red"), 8, Ui.RED)
                setPadding(Ui.dp(a, 8), Ui.dp(a, 2), Ui.dp(a, 8), Ui.dp(a, 2))
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = Ui.dp(a, 6) }
            })
            h.tags.visibility = if (h.tags.childCount == 0) View.GONE else View.VISIBLE
            h.itemView.setOnClickListener { openReceipt(e) }
            h.itemView.setOnLongClickListener { receiptMenu(e); true }
        }
    }

    private class Holder(
        view: View, val slot: LinearLayout, val number: TextView, val chip: FrameLayout,
        val l2: TextView, val l3: TextView, val tags: LinearLayout, val disp: FrameLayout,
    ) : RecyclerView.ViewHolder(view)
}
