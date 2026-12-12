package com.bplus.scanner

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*

/** Calm bottom sheet in the app colors, used instead of the grey system dialogs. */
object Sheet {
    fun show(a: Activity, title: String?, body: View, onClose: (() -> Unit)? = null): Dialog {
        val d = Dialog(a)
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val box = Ui.col(a)
        val r = Ui.dp(a, 24).toFloat()
        val g = GradientDrawable(); g.setColor(Th.panel); g.cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        box.background = g
        box.setPadding(Ui.dp(a, 20), Ui.dp(a, 18), Ui.dp(a, 20), Ui.dp(a, 22))
        if (title != null) box.addView(Ui.tv(a, title, 20f, Th.text, true), Ui.lp(-1, -2, 0f, 0, a).also { it.bottomMargin = Ui.dp(a, 10) })
        box.addView(body)
        box.layoutDirection = if (L.ar) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        val scroll = ScrollView(a).apply { isFillViewport = true; addView(box) }
        d.setContentView(scroll)
        d.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            w.setGravity(Gravity.BOTTOM)
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND); w.setDimAmount(0.55f)
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        d.setOnDismissListener { onClose?.invoke() }
        d.show()
        return d
    }

    fun label(a: Activity, s: String): TextView = Ui.tv(a, s, 13f, Th.muted).also { it.setPadding(0, Ui.dp(a, 14), 0, Ui.dp(a, 8)) }

    /** One row of chips; exactly one selected. */
    fun chips(a: Activity, names: List<String>, sel: Int, onSel: (Int) -> Unit): LinearLayout {
        val row = Ui.row(a); val tvs = ArrayList<TextView>()
        fun paint(s: Int) = tvs.forEachIndexed { i, t ->
            t.background = Ui.bg(if (i == s) Th.accent else Th.bg, 12, a)
            t.isSelected = i == s
            t.setTextColor(if (i == s) 0xFFFFFFFF.toInt() else Th.text)
        }
        names.forEachIndexed { i, n ->
            val t = Ui.tv(a, n, 15f, Th.text); t.gravity = Gravity.CENTER; t.textAlignment = View.TEXT_ALIGNMENT_CENTER
            t.setPadding(0, Ui.dp(a, 12), 0, Ui.dp(a, 12))
            t.setOnClickListener { paint(i); onSel(i) }
            tvs.add(t); row.addView(t, Ui.lp(0, -2, 1f, 3, a))
        }
        paint(sel); return row
    }

    fun primary(a: Activity, s: String, onClick: () -> Unit): Button =
        Ui.btn(a, s, true, onClick).also { it.textSize = 16f; it.minHeight = Ui.dp(a, 52); it.minimumHeight = Ui.dp(a, 52) }

    fun quiet(a: Activity, s: String, color: Int = Th.accent, onClick: () -> Unit): TextView {
        val t = Ui.tv(a, s, 15f, color); t.gravity = Gravity.CENTER; t.textAlignment = View.TEXT_ALIGNMENT_CENTER
        t.setPadding(0, Ui.dp(a, 14), 0, Ui.dp(a, 6)); t.setOnClickListener { onClick() }; return t
    }

    /** Plain tappable list row for menus and pickers. */
    fun item(a: Activity, s: String, color: Int = Th.text, onClick: () -> Unit): TextView {
        val t = Ui.tv(a, s, 16f, color)
        t.setPadding(Ui.dp(a, 4), Ui.dp(a, 14), Ui.dp(a, 4), Ui.dp(a, 14)); t.setOnClickListener { onClick() }; return t
    }

    fun input(a: Activity, text: String, hint: String = ""): EditText {
        val e = EditText(a); e.setText(text); e.hint = hint; e.setTextColor(Th.text); e.setHintTextColor(Th.muted)
        e.background = Ui.bg(Th.bg, 12, a); e.setPadding(Ui.dp(a, 14), Ui.dp(a, 12), Ui.dp(a, 14), Ui.dp(a, 12)); e.setSingleLine(); return e
    }

    fun menu(a: Activity, title: String?, items: List<Triple<String, Int, () -> Any?>>): Dialog {
        val col = Ui.col(a); var dlg: Dialog? = null
        items.forEach { (s, c, f) -> col.addView(item(a, s, c) { dlg?.dismiss(); f() }) }
        dlg = show(a, title, col); return dlg
    }

    fun confirm(a: Activity, msg: String, okText: String, danger: Boolean, onOk: () -> Unit): Dialog {
        val col = Ui.col(a); var dlg: Dialog? = null
        col.addView(Ui.tv(a, msg, 16f, Th.text).also { it.setPadding(0, 0, 0, Ui.dp(a, 8)) })
        val b = Ui.btn(a, okText, true) { dlg?.dismiss(); onOk() }
        if (danger) b.background = Ui.bg(0xFFD64545.toInt(), 12, a)
        col.addView(b, Ui.lp(-1, Ui.dp(a, 52), 0f, 0, a).also { it.topMargin = Ui.dp(a, 8) })
        col.addView(quiet(a, L.t("إلغاء", "Cancel"), Th.muted) { dlg?.dismiss() })
        dlg = show(a, null, col); return dlg
    }

    fun ask(a: Activity, title: String, text: String, okText: String, onOk: (String) -> Unit): Dialog {
        val col = Ui.col(a); var dlg: Dialog? = null
        val e = input(a, text); col.addView(e)
        col.addView(primary(a, okText) { dlg?.dismiss(); onOk(e.text.toString()) }, Ui.lp(-1, -2, 0f, 0, a).also { it.topMargin = Ui.dp(a, 14) })
        col.addView(quiet(a, L.t("إلغاء", "Cancel"), Th.muted) { dlg?.dismiss() })
        dlg = show(a, title, col); e.requestFocus(); return dlg
    }
}
