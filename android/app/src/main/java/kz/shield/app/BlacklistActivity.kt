package kz.shield.app

import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.view.setPadding
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.snackbar.Snackbar

/**
 * «Мои метки»: две вкладки — «Мошенники» (локальный чёрный список) и «Проверенные» (белый список).
 * Звонок с «мошенника» сразу красный, с «проверенного» сразу зелёный; сервер в обоих случаях не спрашивается.
 */
class BlacklistActivity : AppCompatActivity() {

    private lateinit var coordinator: CoordinatorLayout
    private lateinit var recycler: RecyclerView
    private lateinit var empty: View
    private lateinit var adapter: Adapter
    private val items = mutableListOf<String>()
    private var tab = Label.SCAM
    private lateinit var tabsBox: LinearLayout
    private lateinit var emptyBox: FrameLayout
    private lateinit var hint: android.widget.TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tab = if (intent.getStringExtra("tab") == "trusted") Label.TRUSTED else Label.SCAM
        val host = Ui.frame(this, S.t("bl_title"))

        coordinator = CoordinatorLayout(this)
        host.addView(coordinator, FrameLayout.LayoutParams(-1, -1))

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@BlacklistActivity, 20), Ui.dp(this@BlacklistActivity, 4), Ui.dp(this@BlacklistActivity, 20), 0)
        }
        tabsBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(this@BlacklistActivity, 10) }
        }
        column.addView(tabsBox)
        hint = Ui.caption(this, S.t("bl_swipe_hint")).apply {
            setPadding(Ui.dp(this@BlacklistActivity, 4), 0, Ui.dp(this@BlacklistActivity, 4), Ui.dp(this@BlacklistActivity, 8))
        }
        column.addView(hint)

        recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@BlacklistActivity)
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            setPadding(0, 0, 0, Ui.dp(this@BlacklistActivity, 88))
            clipToPadding = false
        }
        adapter = Adapter()
        recycler.adapter = adapter
        column.addView(recycler)

        emptyBox = FrameLayout(this).apply { visibility = View.GONE }
        empty = emptyBox
        column.addView(emptyBox)

        coordinator.addView(column, CoordinatorLayout.LayoutParams(-1, -1))

        val fab = FloatingActionButton(this).apply {
            // Круглая FAB со знаком «+» в правом нижнем углу — не текстовая кнопка.
            setImageResource(R.drawable.ic_add)
            contentDescription = S.t("bl_add")
            size = FloatingActionButton.SIZE_NORMAL
            backgroundTintList = ColorStateList.valueOf(Ui.PRIMARY)
            imageTintList = ColorStateList.valueOf(Ui.ON_PRIMARY)
            compatElevation = Ui.dp(this@BlacklistActivity, 6).toFloat()
            setOnClickListener { showAddDialog() }
        }
        coordinator.addView(fab, CoordinatorLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            val m = Ui.dp(this@BlacklistActivity, 20)
            setMargins(m, m, m, m)
        })

        ItemTouchHelper(SwipeCallback()).attachToRecyclerView(recycler)
        reload()
    }

    override fun onResume() {
        super.onResume()
        if (::adapter.isInitialized) reload()
    }

    /** Сегменты «Мошенники (n) | Проверенные (n)» в стиле переключателя языка. */
    private fun renderTabs() {
        tabsBox.removeAllViews()
        val seg = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = Ui.rounded(this@BlacklistActivity, Ui.SURFACE2, 20, Ui.STROKE)
            setPadding(Ui.dp(this@BlacklistActivity, 3), Ui.dp(this@BlacklistActivity, 3), Ui.dp(this@BlacklistActivity, 3), Ui.dp(this@BlacklistActivity, 3))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        for ((label, key) in listOf(Label.SCAM to "tab_scam", Label.TRUSTED to "tab_trusted")) {
            val sel = tab == label
            val n = Labels.all(this, label).size
            seg.addView(Ui.text(this, S.t(key) + " · " + n, 14f, true, if (sel) Ui.ON_PRIMARY else Ui.MUTED).apply {
                gravity = Gravity.CENTER
                background = if (sel) Ui.rounded(this@BlacklistActivity, Ui.PRIMARY, 17) else null
                setPadding(Ui.dp(this@BlacklistActivity, 10), Ui.dp(this@BlacklistActivity, 9), Ui.dp(this@BlacklistActivity, 10), Ui.dp(this@BlacklistActivity, 9))
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                isClickable = true
                contentDescription = S.t(key)
                setOnClickListener { if (!sel) { tab = label; reload() } }
            })
        }
        tabsBox.addView(seg)
    }

    private fun reload() {
        renderTabs()
        items.clear()
        items.addAll(Labels.all(this, tab))
        emptyBox.removeAllViews()
        emptyBox.addView(
            if (tab == Label.SCAM) Ui.callout(this, "info", R.drawable.ic_scam, S.t("bl_empty"))
            else Ui.callout(this, "info", R.drawable.ic_check_circle, S.t("wl_empty"))
        )
        adapter.notifyDataSetChanged()
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        recycler.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showAddDialog() {
        val pad = Ui.dp(this, 20)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
        }
        val input = Ui.input(this, S.t("bl_hint")).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        box.addView(input)
        box.addView(Ui.caption(this, S.t("bl_invalid")).apply {
            setPadding(0, Ui.dp(this@BlacklistActivity, 4), 0, 0)
        })
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(S.t("bl_add"))
            .setView(box)
            .setPositiveButton(S.t("bl_add"), null)
            .setNegativeButton(S.t("cancel"), null)
            .create()
        dlg.setOnShowListener {
            input.requestFocus()
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = input.text.toString()
                val n = Blacklist.normalize(raw)
                when {
                    n == null -> input.error = S.t("bl_invalid")
                    Labels.get(this, n) == tab -> input.error = S.t("bl_already")
                    else -> {
                        // Если у номера была другая метка, она заменяется (номер не бывает в обоих списках).
                        val moved = Labels.get(this, n) != Label.NONE
                        Labels.set(this, n, tab)
                        if (moved) android.widget.Toast.makeText(this, S.t("lbl_moved"), android.widget.Toast.LENGTH_SHORT).show()
                        dlg.dismiss()
                        reload()
                    }
                }
            }
        }
        dlg.show()
    }

    private fun confirmDelete(number: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(S.t("bl_remove"))
            .setMessage(S.f("lbl_remove_confirm", number))
            .setPositiveButton(S.t("bl_remove")) { _, _ -> deleteNumber(number, withUndo = false) }
            .setNegativeButton(S.t("cancel"), null)
            .show()
    }

    private fun deleteNumber(number: String, withUndo: Boolean) {
        val idx = items.indexOf(number)
        val removed = Blacklist.normalize(number)?.takeIf { Labels.get(this, it) == tab } ?: return
        Labels.set(this, removed, Label.NONE)
        if (idx >= 0) {
            items.removeAt(idx)
            adapter.notifyItemRemoved(idx)
        } else reload()
        if (items.isEmpty()) reload()
        if (withUndo) {
            Snackbar.make(coordinator, S.f("bl_removed", removed), Snackbar.LENGTH_LONG)
                .setAction(S.t("undo")) {
                    Labels.set(this, removed, tab)
                    reload()
                }
                .show()
        }
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val card = Ui.card(this@BlacklistActivity, Ui.SURFACE)
            card.orientation = LinearLayout.HORIZONTAL
            card.gravity = Gravity.CENTER_VERTICAL
            val icon = Ui.icon(this@BlacklistActivity, R.drawable.ic_scam, Ui.RED, 22).apply {
                (layoutParams as LinearLayout.LayoutParams).rightMargin = Ui.dp(this@BlacklistActivity, 14)
            }
            val title = Ui.text(this@BlacklistActivity, "", 17f, true).apply {
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            val del = android.widget.ImageButton(this@BlacklistActivity).apply {
                setImageResource(R.drawable.ic_delete)
                imageTintList = ColorStateList.valueOf(Ui.MUTED)
                background = null
                contentDescription = S.t("bl_remove")
                val s = Ui.dp(this@BlacklistActivity, 44)
                layoutParams = LinearLayout.LayoutParams(s, s)
            }
            card.addView(icon)
            card.addView(title)
            card.addView(del)
            // Убираем внешние layoutParams карточки — ими управляет RecyclerView
            card.layoutParams = RecyclerView.LayoutParams(-1, -2).apply {
                bottomMargin = Ui.dp(this@BlacklistActivity, 8)
            }
            return Holder(card, title, del, icon)
        }
        override fun onBindViewHolder(h: Holder, position: Int) {
            val n = items[position]
            h.title.text = n
            val scam = tab == Label.SCAM
            h.icon.setImageResource(if (scam) R.drawable.ic_scam else R.drawable.ic_check_circle)
            h.icon.imageTintList = ColorStateList.valueOf(if (scam) Ui.RED else Ui.GREEN)
            h.delete.setOnClickListener { confirmDelete(n) }
        }
    }

    private class Holder(view: View, val title: android.widget.TextView, val delete: View, val icon: android.widget.ImageView) : RecyclerView.ViewHolder(view)

    private inner class SwipeCallback : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {
        private val paint = Paint().apply { color = Ui.RED }
        private val icon = getDrawable(R.drawable.ic_delete)!!.mutate().apply {
            setTint(android.graphics.Color.WHITE)
        }

        override fun onMove(rv: RecyclerView, a: RecyclerView.ViewHolder, b: RecyclerView.ViewHolder) = false

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
            val pos = viewHolder.bindingAdapterPosition
            if (pos in items.indices) deleteNumber(items[pos], withUndo = true)
            else adapter.notifyItemChanged(viewHolder.bindingAdapterPosition)
        }

        override fun onChildDraw(c: Canvas, rv: RecyclerView, vh: RecyclerView.ViewHolder, dX: Float, dY: Float, actionState: Int, isCurrentlyActive: Boolean) {
            val v = vh.itemView
            if (dX != 0f) {
                val left = if (dX > 0) v.left.toFloat() else v.right + dX
                val right = if (dX > 0) v.left + dX else v.right.toFloat()
                c.drawRoundRect(left, v.top.toFloat(), right, v.bottom.toFloat(), Ui.dp(this@BlacklistActivity, 16).toFloat(), Ui.dp(this@BlacklistActivity, 16).toFloat(), paint)
                val size = Ui.dp(this@BlacklistActivity, 24)
                val iy = v.top + (v.height - size) / 2
                val ix = if (dX > 0) v.left + Ui.dp(this@BlacklistActivity, 20) else v.right - Ui.dp(this@BlacklistActivity, 20) - size
                icon.setBounds(ix, iy, ix + size, iy + size)
                icon.draw(c)
            }
            super.onChildDraw(c, rv, vh, dX, dY, actionState, isCurrentlyActive)
        }
    }
}
