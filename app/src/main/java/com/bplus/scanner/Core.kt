package com.bplus.scanner

import android.content.Context
import android.graphics.*
import androidx.exifinterface.media.ExifInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import kotlin.math.hypot

object L {
    var mode = 0 // 0 device, 1 arabic, 2 english
    var ar = true
    fun resolve(ctx: Context) {
        ar = when (mode) { 1 -> true; 2 -> false; else -> ctx.resources.configuration.locales[0].language == "ar" }
    }
    fun t(a: String, e: String) = if (ar) a else e
}

object Th {
    var mode = 0 // 0 device, 1 light, 2 dark
    var dark = true
    var bg = 0; var panel = 0; var text = 0; var muted = 0
    val accent = 0xFF2E7DFF.toInt()
    fun resolve(ctx: Context) {
        dark = when (mode) { 1 -> false; 2 -> true; else -> (ctx.resources.configuration.uiMode and 0x30) == 0x20 }
        if (dark) { bg = 0xFF121826.toInt(); panel = 0xFF222C42.toInt(); text = 0xFFEBF0FA.toInt(); muted = 0xFF8C98AF.toInt() }
        else { bg = 0xFFF2F4F8.toInt(); panel = 0xFFFFFFFF.toInt(); text = 0xFF1B2333.toInt(); muted = 0xFF667085.toInt() }
    }
}

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("bplus_scanner", 0)
    var lang: Int get() = sp.getInt("lang", 0); set(v) { sp.edit().putInt("lang", v).apply() }
    var theme: Int get() = sp.getInt("theme", 0); set(v) { sp.edit().putInt("theme", v).apply() }
    var level: Int get() = sp.getInt("level", 1); set(v) { sp.edit().putInt("level", v).apply() }
    var pageSize: Int get() = sp.getInt("pageSize", 0); set(v) { sp.edit().putInt("pageSize", v).apply() }
    var filter: Int get() = sp.getInt("filter", 1); set(v) { sp.edit().putInt("filter", v).apply() }
    var useBest: Boolean get() = sp.getBoolean("useBest", false); set(v) { sp.edit().putBoolean("useBest", v).apply() }
    var backupUri: String get() = sp.getString("backupUri", "") ?: ""; set(v) { sp.edit().putString("backupUri", v).apply() }
}

data class Doc(val id: String, var name: String, var time: Long, var pages: Int, var ocr: String)

class Store(private val ctx: Context) {
    val root = File(ctx.filesDir, "lib").apply { mkdirs() }
    private val index = File(root, "index.json")

    fun list(): MutableList<Doc> {
        val out = mutableListOf<Doc>()
        try {
            if (!index.exists()) return out
            val a = JSONArray(index.readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                if (File(root, o.getString("id")).isDirectory)
                    out.add(Doc(o.getString("id"), o.getString("name"), o.getLong("time"), o.getInt("pages"), o.optString("ocr", "")))
            }
        } catch (e: Exception) { }
        return out
    }

    fun save(l: List<Doc>) {
        val a = JSONArray()
        l.forEach { a.put(JSONObject().put("id", it.id).put("name", it.name).put("time", it.time).put("pages", it.pages).put("ocr", it.ocr)) }
        val tmp = File(root, "index.tmp"); tmp.writeText(a.toString()); tmp.renameTo(index)
    }

    fun pageFile(id: String, i: Int) = File(root, "$id/p$i.jpg")

    fun addDoc(name: String, pages: List<Bitmap>): Doc {
        val id = "d" + System.currentTimeMillis()
        File(root, id).mkdirs()
        pages.forEachIndexed { i, b -> pageFile(id, i).outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 92, it) } }
        val d = Doc(id, name, System.currentTimeMillis(), pages.size, "")
        val l = list(); l.add(0, d); save(l)
        return d
    }

    fun appendPages(d: Doc, pages: List<Bitmap>) {
        pages.forEachIndexed { i, b -> pageFile(d.id, d.pages + i).outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 92, it) } }
        d.pages += pages.size; d.ocr = ""
        update(d)
    }

    fun update(d: Doc) { val l = list(); val i = l.indexOfFirst { it.id == d.id }; if (i >= 0) l[i] = d; save(l) }

    fun delete(d: Doc) { File(root, d.id).deleteRecursively(); save(list().filter { it.id != d.id }) }

    fun deletePage(d: Doc, i: Int) {
        pageFile(d.id, i).delete()
        for (k in i + 1 until d.pages) pageFile(d.id, k).renameTo(pageFile(d.id, k - 1))
        d.pages -= 1; d.ocr = ""
        if (d.pages == 0) delete(d) else update(d)
    }

    fun swapPages(d: Doc, a: Int, b: Int) {
        if (a < 0 || b < 0 || a >= d.pages || b >= d.pages) return
        val fa = pageFile(d.id, a); val fb = pageFile(d.id, b); val t = File(root, "${d.id}/tmp.jpg")
        fa.renameTo(t); fb.renameTo(fa); t.renameTo(fb); d.ocr = ""; update(d)
    }

    fun merge(a: Doc, b: Doc) {
        for (k in 0 until b.pages) pageFile(b.id, k).copyTo(pageFile(a.id, a.pages + k), true)
        a.pages += b.pages; a.ocr = ""; update(a); delete(b)
    }

    fun load(d: Doc, i: Int, maxSide: Int): Bitmap? = Img.decode(pageFile(d.id, i).absolutePath, maxSide)
}

object Img {
    fun decode(path: String, maxSide: Int): Bitmap? {
        val o = BitmapFactory.Options(); o.inJustDecodeBounds = true; BitmapFactory.decodeFile(path, o)
        var s = 1; while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= maxSide) s *= 2
        val o2 = BitmapFactory.Options(); o2.inSampleSize = s
        val b = BitmapFactory.decodeFile(path, o2) ?: return null
        val rot = try {
            when (ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) { 6 -> 90; 3 -> 180; 8 -> 270; else -> 0 }
        } catch (e: Exception) { 0 }
        return if (rot == 0) b else rotate(b, rot)
    }

    fun rotate(b: Bitmap, deg: Int): Bitmap {
        val m = Matrix(); m.postRotate(deg.toFloat())
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
    }

    fun fit(b: Bitmap, maxSide: Int): Bitmap {
        val m = maxOf(b.width, b.height)
        if (m <= maxSide) return b
        val k = maxSide.toFloat() / m
        return Bitmap.createScaledBitmap(b, (b.width * k).toInt().coerceAtLeast(1), (b.height * k).toInt().coerceAtLeast(1), true)
    }

    /** Returns TL,TR,BR,BL as normalized floats, or null when no page-like region is found. */
    fun detectQuad(src: Bitmap): FloatArray? {
        val sc = 200f / maxOf(src.width, src.height)
        val w = (src.width * sc).toInt().coerceAtLeast(16); val h = (src.height * sc).toInt().coerceAtLeast(16)
        val sm = Bitmap.createScaledBitmap(src, w, h, true)
        val px = IntArray(w * h); sm.getPixels(px, 0, w, 0, 0, w, h)
        val g = IntArray(w * h) { val c = px[it]; ((c shr 16 and 255) * 30 + (c shr 8 and 255) * 59 + (c and 255) * 11) / 100 }
        val hist = IntArray(256); g.forEach { hist[it]++ }
        var sum = 0L; for (i in 0..255) sum += i * hist[i].toLong()
        var wB = 0L; var sumB = 0L; var best = 0.0; var thr = 128; val total = (w * h).toLong()
        for (t in 0..255) {
            wB += hist[t]; if (wB == 0L) continue
            val wF = total - wB; if (wF == 0L) break
            sumB += t * hist[t].toLong()
            val mB = sumB.toDouble() / wB; val mF = (sum - sumB).toDouble() / wF
            val v = wB.toDouble() * wF * (mB - mF) * (mB - mF)
            if (v > best) { best = v; thr = t }
        }
        var mask = BooleanArray(w * h) { g[it] > thr }
        var bc = 0; var bn = 0
        for (x in 0 until w) { bn += 2; if (mask[x]) bc++; if (mask[(h - 1) * w + x]) bc++ }
        for (y in 0 until h) { bn += 2; if (mask[y * w]) bc++; if (mask[y * w + w - 1]) bc++ }
        if (bc * 2 > bn) { val m0 = mask; mask = BooleanArray(w * h) { !m0[it] } }
        val lab = IntArray(w * h); val stack = IntArray(w * h)
        var bestLab = 0; var bestSize = 0; var cur = 0
        for (i in 0 until w * h) {
            if (!mask[i] || lab[i] != 0) continue
            cur++; var sp = 0; stack[sp++] = i; lab[i] = cur; var size = 0
            while (sp > 0) {
                val p = stack[--sp]; size++
                val x = p % w; val y = p / w
                if (x > 0 && mask[p - 1] && lab[p - 1] == 0) { lab[p - 1] = cur; stack[sp++] = p - 1 }
                if (x < w - 1 && mask[p + 1] && lab[p + 1] == 0) { lab[p + 1] = cur; stack[sp++] = p + 1 }
                if (y > 0 && mask[p - w] && lab[p - w] == 0) { lab[p - w] = cur; stack[sp++] = p - w }
                if (y < h - 1 && mask[p + w] && lab[p + w] == 0) { lab[p + w] = cur; stack[sp++] = p + w }
            }
            if (size > bestSize) { bestSize = size; bestLab = cur }
        }
        if (bestSize < w * h * 0.12 || bestSize > w * h * 0.97) return null
        var tl = -1; var br = -1; var tr = -1; var bl = -1
        var vtl = Int.MAX_VALUE; var vbr = Int.MIN_VALUE; var vtr = Int.MIN_VALUE; var vbl = Int.MAX_VALUE
        for (i in 0 until w * h) {
            if (lab[i] != bestLab) continue
            val x = i % w; val y = i / w
            if (x + y < vtl) { vtl = x + y; tl = i }
            if (x + y > vbr) { vbr = x + y; br = i }
            if (x - y > vtr) { vtr = x - y; tr = i }
            if (x - y < vbl) { vbl = x - y; bl = i }
        }
        fun nx(i: Int) = ((i % w) + 0.5f) / w
        fun ny(i: Int) = ((i / w) + 0.5f) / h
        return floatArrayOf(nx(tl), ny(tl), nx(tr), ny(tr), nx(br), ny(br), nx(bl), ny(bl))
    }

    fun defaultQuad() = floatArrayOf(0.08f, 0.08f, 0.92f, 0.08f, 0.92f, 0.92f, 0.08f, 0.92f)

    fun warp(src: Bitmap, n: FloatArray): Bitmap {
        val p = FloatArray(8) { if (it % 2 == 0) n[it] * src.width else n[it] * src.height }
        fun d(a: Int, b: Int) = hypot(p[a * 2] - p[b * 2], p[a * 2 + 1] - p[b * 2 + 1])
        var w = ((d(0, 1) + d(3, 2)) / 2).toInt(); var h = ((d(0, 3) + d(1, 2)) / 2).toInt()
        val m = maxOf(w, h)
        if (m > 2400) { val k = 2400f / m; w = (w * k).toInt(); h = (h * k).toInt() }
        w = w.coerceAtLeast(32); h = h.coerceAtLeast(32)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val mat = Matrix()
        mat.setPolyToPoly(p, 0, floatArrayOf(0f, 0f, w.toFloat(), 0f, w.toFloat(), h.toFloat(), 0f, h.toFloat()), 0, 4)
        Canvas(out).drawBitmap(src, mat, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    private fun maxFilter(px: IntArray, w: Int, h: Int): IntArray {
        val o = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var r = 0; var g = 0; var b = 0
            for (dy in -1..1) for (dx in -1..1) {
                val xx = (x + dx).coerceIn(0, w - 1); val yy = (y + dy).coerceIn(0, h - 1)
                val c = px[yy * w + xx]
                r = maxOf(r, c shr 16 and 255); g = maxOf(g, c shr 8 and 255); b = maxOf(b, c and 255)
            }
            o[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return o
    }

    private fun lift(v: Int, bg: Int): Int {
        val x = minOf(255, v * 255 / bg.coerceAtLeast(1))
        return ((x - 70) * 255 / 145).coerceIn(0, 255)
    }

    /** Removes shadows and uneven light by dividing by a local paper-colour estimate. */
    fun flatten(b: Bitmap): Bitmap {
        val w = b.width; val h = b.height
        val sw = maxOf(8, w / 16); val sh = maxOf(8, h / 16)
        val small = Bitmap.createScaledBitmap(b, sw, sh, true)
        var px = IntArray(sw * sh); small.getPixels(px, 0, sw, 0, 0, sw, sh)
        repeat(2) { px = maxFilter(px, sw, sh) }
        val bgS = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888); bgS.setPixels(px, 0, sw, 0, 0, sw, sh)
        val bg = Bitmap.createScaledBitmap(bgS, w, h, true)
        val a = IntArray(w * h); val g = IntArray(w * h)
        b.getPixels(a, 0, w, 0, 0, w, h); bg.getPixels(g, 0, w, 0, 0, w, h)
        for (i in a.indices) {
            val c = a[i]; val k = g[i]
            a[i] = (0xFF shl 24) or (lift(c shr 16 and 255, k shr 16 and 255) shl 16) or
                (lift(c shr 8 and 255, k shr 8 and 255) shl 8) or lift(c and 255, k and 255)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); out.setPixels(a, 0, w, 0, 0, w, h)
        return out
    }

    /** filter: 0 original, 1 document, 2 black and white, 3 gray, 4 color */
    fun render(src: Bitmap, filter: Int, shadow: Boolean, bright: Float, contrast: Float): Bitmap {
        var b = src
        if (shadow || filter == 1 || filter == 2) b = flatten(b)
        if (filter == 2) {
            val w = b.width; val h = b.height; val a = IntArray(w * h); b.getPixels(a, 0, w, 0, 0, w, h)
            for (i in a.indices) {
                val c = a[i]; val gr = ((c shr 16 and 255) * 30 + (c shr 8 and 255) * 59 + (c and 255) * 11) / 100
                a[i] = if (gr > 150) -1 else 0xFF000000.toInt()
            }
            b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); b.setPixels(a, 0, w, 0, 0, w, h)
        }
        val cm = ColorMatrix()
        if (filter == 3) cm.setSaturation(0f)
        if (filter == 4) cm.setSaturation(1.3f)
        val c = contrast; val t = 128f * (1 - c) + bright
        cm.postConcat(ColorMatrix(floatArrayOf(c, 0f, 0f, 0f, t, 0f, c, 0f, 0f, t, 0f, 0f, c, 0f, t, 0f, 0f, 0f, 1f, 0f)))
        val out = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
        val p = Paint(Paint.FILTER_BITMAP_FLAG); p.colorFilter = ColorMatrixColorFilter(cm)
        Canvas(out).drawBitmap(b, 0f, 0f, p)
        return out
    }

    fun jpeg(b: Bitmap, q: Int): ByteArray { val o = ByteArrayOutputStream(); b.compress(Bitmap.CompressFormat.JPEG, q, o); return o.toByteArray() }
}

/** Compression levels: 0 small, 1 balanced, 2 original quality. */
object Export {
    private val sides = intArrayOf(1100, 1600, 2400)
    private val quals = intArrayOf(50, 70, 90)

    fun levelBytes(b: Bitmap, level: Int): ByteArray = Img.jpeg(Img.fit(b, sides[level]), quals[level])

    /** Finds the strongest quality/size that fits under target bytes in total (best effort). */
    fun targetBytes(pages: List<Bitmap>, target: Long): List<ByteArray> {
        var side = 2000; var q = 80
        while (true) {
            val out = pages.map { Img.jpeg(Img.fit(it, side), q) }
            if (out.sumOf { it.size.toLong() } <= target || (q <= 30 && side <= 600)) return out
            if (q > 45) q -= 10 else { side = (side * 0.8).toInt(); q = 55 }
        }
    }

    fun dims(j: ByteArray): IntArray {
        val o = BitmapFactory.Options(); o.inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(j, 0, j.size, o); return intArrayOf(o.outWidth, o.outHeight)
    }

    /** Writes a PDF that embeds the JPEG bytes directly, so the file size follows the chosen level. */
    fun writePdf(out: OutputStream, jpegs: List<ByteArray>, pageSize: Int, dimsFn: (ByteArray) -> IntArray = ::dims) {
        val buf = ByteArrayOutputStream()
        val offs = ArrayList<Int>()
        fun w(s: String) = buf.write(s.toByteArray(Charsets.ISO_8859_1))
        fun obj(n: Int, body: () -> Unit) { while (offs.size < n) offs.add(0); offs[n - 1] = buf.size(); w("$n 0 obj\n"); body(); w("endobj\n") }
        w("%PDF-1.4\n")
        val n = jpegs.size
        obj(1) { w("<< /Type /Catalog /Pages 2 0 R >>\n") }
        obj(2) { w("<< /Type /Pages /Count $n /Kids [" + (0 until n).joinToString(" ") { "${5 + 3 * it} 0 R" } + "] >>\n") }
        jpegs.forEachIndexed { i, j ->
            val d = dimsFn(j)
            val iw = d[0].toFloat(); val ih = d[1].toFloat()
            val pw: Float; val ph: Float; val dw: Float; val dh: Float
            if (pageSize == 0) {
                pw = 595f; ph = 842f; val k = minOf(pw / iw, ph / ih); dw = iw * k; dh = ih * k
            } else { pw = 595f; ph = 595f * ih / iw; dw = pw; dh = ph }
            val ox = (pw - dw) / 2; val oy = (ph - dh) / 2
            obj(3 + 3 * i) {
                w("<< /Type /XObject /Subtype /Image /Width ${d[0]} /Height ${d[1]} /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${j.size} >>\nstream\n")
                buf.write(j); w("\nendstream\n")
            }
            val content = String.format(java.util.Locale.US, "q %.2f 0 0 %.2f %.2f %.2f cm /Im0 Do Q", dw, dh, ox, oy)
            obj(4 + 3 * i) { w("<< /Length ${content.length} >>\nstream\n$content\nendstream\n") }
            obj(5 + 3 * i) {
                w(String.format(java.util.Locale.US, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 %.2f %.2f] /Resources << /XObject << /Im0 ${3 + 3 * i} 0 R >> >> /Contents ${4 + 3 * i} 0 R >>\n", pw, ph))
            }
        }
        val xref = buf.size(); val total = offs.size + 1
        w("xref\n0 $total\n0000000000 65535 f \n")
        offs.forEach { w(String.format(java.util.Locale.US, "%010d 00000 n \n", it)) }
        w("trailer\n<< /Size $total /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        out.write(buf.toByteArray()); out.flush()
    }
}
