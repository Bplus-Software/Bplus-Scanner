package com.bplus.scanner

import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.*

object Ui {
    fun dp(c: Context, n: Int) = (n * c.resources.displayMetrics.density).toInt()

    fun bg(color: Int, r: Int, c: Context, stroke: Int = 0): GradientDrawable {
        val g = GradientDrawable(); g.setColor(color); g.cornerRadius = dp(c, r).toFloat()
        if (stroke != 0) g.setStroke(dp(c, 1), stroke); return g
    }

    fun tv(c: Context, s: String, size: Float = 15f, color: Int = Th.text, bold: Boolean = false): TextView {
        val t = TextView(c); t.text = s; t.textSize = size; t.setTextColor(color)
        if (bold) t.setTypeface(t.typeface, Typeface.BOLD)
        t.textAlignment = View.TEXT_ALIGNMENT_VIEW_START; return t
    }

    fun btn(c: Context, s: String, primary: Boolean = false, onClick: () -> Unit): Button {
        val b = Button(c); b.text = s; b.isAllCaps = false; b.textSize = 14f
        b.setTextColor(if (primary) 0xFFFFFFFF.toInt() else Th.text)
        b.background = bg(if (primary) Th.accent else Th.panel, 12, c)
        b.minHeight = dp(c, 46); b.minimumHeight = dp(c, 46)
        b.setPadding(dp(c, 12), 0, dp(c, 12), 0)
        b.setOnClickListener { onClick() }; return b
    }

    fun lp(w: Int, h: Int, weight: Float = 0f, m: Int = 0, c: Context): LinearLayout.LayoutParams {
        val p = LinearLayout.LayoutParams(w, h, weight); val mm = dp(c, m); p.setMargins(mm, mm, mm, mm); return p
    }

    fun col(c: Context): LinearLayout { val l = LinearLayout(c); l.orientation = LinearLayout.VERTICAL; return l }
    fun row(c: Context): LinearLayout { val l = LinearLayout(c); l.orientation = LinearLayout.HORIZONTAL; l.gravity = Gravity.CENTER_VERTICAL; return l }

    fun page(c: Context, title: String, onBack: (() -> Unit)?): LinearLayout {
        val p = col(c); p.setBackgroundColor(Th.bg); p.setPadding(dp(c, 14), dp(c, 10), dp(c, 14), dp(c, 10))
        val top = row(c)
        if (onBack != null) top.addView(btn(c, if (L.ar) "رجوع" else "Back") { onBack() }, lp(-2, -2, 0f, 0, c))
        val t = tv(c, title, 20f, Th.text, true); t.setPadding(dp(c, 10), 0, dp(c, 10), 0)
        top.addView(t, LinearLayout.LayoutParams(0, -2, 1f)); p.addView(top)
        return p
    }

    fun panelRow(c: Context, title: String, value: String, onClick: (() -> Unit)?): View {
        val r = col(c); r.background = bg(Th.panel, 12, c); r.setPadding(dp(c, 14), dp(c, 10), dp(c, 14), dp(c, 10))
        r.addView(tv(c, title, 15f)); if (value.isNotEmpty()) r.addView(tv(c, value, 12f, Th.muted))
        if (onClick != null) r.setOnClickListener { onClick() }
        r.layoutParams = lp(-1, -2, 0f, 4, c); return r
    }
}

/** Draggable 4-corner crop view with side handles, relative dragging and a 4x loupe. Points are normalized to the image. */
class CropView(c: Context, private val bmp: Bitmap, var pts: FloatArray) : View(c) {
    private val dn = c.resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Th.accent; style = Paint.Style.STROKE; strokeWidth = 2.5f * dn }
    private val fillQ = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = (Th.accent and 0x00FFFFFF) or 0x1A000000 }
    private val ringFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = (Th.accent and 0x00FFFFFF) or 0x4D000000 }
    private val ringLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); style = Paint.Style.STROKE; strokeWidth = 2f * dn }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Th.accent }
    private val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val ip = Paint(Paint.FILTER_BITMAP_FLAG)
    private var drag = -1          // 0..3 corner, 4..7 side k-4 (between corner k and k+1)
    private var lastX = 0f; private var lastY = 0f
    private var l = 0f; private var t = 0f; private var s = 1f

    private fun layoutImg() {
        s = minOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        l = (width - bmp.width * s) / 2; t = (height - bmp.height * s) / 2
    }
    private fun px(i: Int) = l + pts[i * 2] * bmp.width * s
    private fun py(i: Int) = t + pts[i * 2 + 1] * bmp.height * s
    private fun mx(k: Int) = (px(k) + px((k + 1) % 4)) / 2
    private fun my(k: Int) = (py(k) + py((k + 1) % 4)) / 2

    override fun onDraw(cv: Canvas) {
        layoutImg()
        cv.drawBitmap(bmp, null, RectF(l, t, l + bmp.width * s, t + bmp.height * s), ip)
        val p = Path(); p.moveTo(px(0), py(0)); for (i in 1..3) p.lineTo(px(i), py(i)); p.close()
        cv.drawPath(p, fillQ); cv.drawPath(p, line)
        for (k in 0..3) { cv.drawCircle(mx(k), my(k), 7f * dn, white); cv.drawCircle(mx(k), my(k), 7f * dn, line) }
        for (i in 0..3) { cv.drawCircle(px(i), py(i), 20f * dn, ringFill); cv.drawCircle(px(i), py(i), 20f * dn, ringLine); cv.drawCircle(px(i), py(i), 3f * dn, dot) }
        if (drag >= 0) drawLoupe(cv)
    }

    private fun focusPoint(): FloatArray =
        if (drag < 4) floatArrayOf(pts[drag * 2], pts[drag * 2 + 1])
        else { val k = drag - 4; val k2 = (k + 1) % 4; floatArrayOf((pts[k * 2] + pts[k2 * 2]) / 2, (pts[k * 2 + 1] + pts[k2 * 2 + 1]) / 2) }

    /** 4x magnifier with a cross on the exact point, parked on the opposite side of the screen from the finger. */
    private fun drawLoupe(cv: Canvas) {
        val r = 75f * dn; val zoom = 4f
        val fp = focusPoint()
        val fx = l + fp[0] * bmp.width * s
        val cx = if (fx < width / 2f) width - r - 12f * dn else r + 12f * dn
        val cy = r + 12f * dn
        val half = r / zoom / s
        val bx = fp[0] * bmp.width; val by = fp[1] * bmp.height
        val src = Rect((bx - half).toInt(), (by - half).toInt(), (bx + half).toInt(), (by + half).toInt())
        val dst = RectF(cx - r, cy - r, cx + r, cy + r)
        cv.save()
        val clip = Path(); clip.addCircle(cx, cy, r, Path.Direction.CW); cv.clipPath(clip)
        cv.drawColor(0xFF000000.toInt())
        cv.drawBitmap(bmp, src, dst, ip)
        cv.restore()
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Th.accent; style = Paint.Style.STROKE; strokeWidth = 3f * dn }
        cv.drawCircle(cx, cy, r, ring)
        val cross = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF3B30.toInt(); strokeWidth = 1.5f * dn }
        val a = 10f * dn
        cv.drawLine(cx - a, cy, cx + a, cy, cross); cv.drawLine(cx, cy - a, cx, cy + a, cross)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                drag = -1; var best = (48f * dn) * (48f * dn)
                for (i in 0..3) { val dx = px(i) - e.x; val dy = py(i) - e.y; val d = dx * dx + dy * dy; if (d < best) { best = d; drag = i } }
                if (drag < 0) {
                    best = (40f * dn) * (40f * dn)
                    for (k in 0..3) { val dx = mx(k) - e.x; val dy = my(k) - e.y; val d = dx * dx + dy * dy; if (d < best) { best = d; drag = 4 + k } }
                }
                lastX = e.x; lastY = e.y; invalidate()
            }
            MotionEvent.ACTION_MOVE -> if (drag >= 0) {
                // relative drag: the point moves by the finger's movement, so it never jumps and the finger can stay below it
                val dx = (e.x - lastX) / (bmp.width * s); val dy = (e.y - lastY) / (bmp.height * s)
                lastX = e.x; lastY = e.y
                val ids = if (drag < 4) intArrayOf(drag) else intArrayOf(drag - 4, (drag - 3) % 4)
                for (i in ids) { pts[i * 2] = (pts[i * 2] + dx).coerceIn(0f, 1f); pts[i * 2 + 1] = (pts[i * 2 + 1] + dy).coerceIn(0f, 1f) }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { drag = -1; invalidate() }
        }
        return true
    }
}

class QuadOverlay(c: Context) : View(c) {
    var quad: FloatArray? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF50DC8C.toInt(); style = Paint.Style.STROKE; strokeWidth = 6f }
    override fun onDraw(cv: Canvas) {
        val q = quad ?: return
        val path = Path(); path.moveTo(q[0] * width, q[1] * height)
        for (i in 1..3) path.lineTo(q[i * 2] * width, q[i * 2 + 1] * height); path.close(); cv.drawPath(path, p)
    }
}

/** Shows a bitmap and lets the user erase (paint white) on it. Maps touches back to the source bitmap. */
class EditImageView(c: Context) : ImageView(c) {
    var eraseOn = false
    var onErase: ((Float, Float) -> Unit)? = null   // normalized coordinates
    var onEraseEnd: (() -> Unit)? = null
    init { scaleType = ScaleType.FIT_CENTER }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!eraseOn || drawable == null) return super.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_MOVE || e.actionMasked == MotionEvent.ACTION_UP) {
            val inv = Matrix(); imageMatrix.invert(inv)
            val pt = floatArrayOf(e.x, e.y); inv.mapPoints(pt)
            val nx = pt[0] / drawable.intrinsicWidth; val ny = pt[1] / drawable.intrinsicHeight
            if (nx in 0f..1f && ny in 0f..1f) onErase?.invoke(nx, ny)
            if (e.actionMasked == MotionEvent.ACTION_UP) onEraseEnd?.invoke()
        }
        return true
    }
}

class SignPad(c: Context) : View(c) {
    val path = Path()
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF101010.toInt(); style = Paint.Style.STROKE; strokeWidth = 7f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    var any = false
    override fun onDraw(cv: Canvas) { cv.drawColor(0xFFFFFFFF.toInt()); cv.drawPath(path, p) }
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) { MotionEvent.ACTION_DOWN -> path.moveTo(e.x, e.y); MotionEvent.ACTION_MOVE -> { path.lineTo(e.x, e.y); any = true } }
        invalidate(); return true
    }
    fun bitmap(): Bitmap {
        val b = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888); val cv = Canvas(b); cv.drawPath(path, p); return b
    }
}

/** Gear icon button drawn with paths (no font or image dependency). */
class GearButton(c: Context, desc: String, onClick: () -> Unit) : View(c) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Th.text }
    private val hole = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Th.panel }
    init {
        background = Ui.bg(Th.panel, 12, c); contentDescription = desc
        setOnClickListener { onClick() }; isClickable = true
    }
    override fun onDraw(cv: Canvas) {
        val cx = width / 2f; val cy = height / 2f; val r = minOf(width, height) * 0.26f
        for (i in 0 until 8) { cv.save(); cv.rotate(i * 45f, cx, cy); cv.drawRoundRect(cx - r * 0.22f, cy - r * 1.32f, cx + r * 0.22f, cy - r * 0.7f, r * 0.08f, r * 0.08f, p); cv.restore() }
        cv.drawCircle(cx, cy, r, p); cv.drawCircle(cx, cy, r * 0.42f, hole)
    }
}
