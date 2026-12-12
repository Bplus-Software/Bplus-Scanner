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

class Store(base: File) {
    constructor(ctx: Context) : this(ctx.filesDir)
    val root = File(base, "lib").apply { mkdirs() }
    private val index = File(root, "index.json")
    private val bak = File(root, "index.bak")

    private fun readIndex(f: File): MutableList<Doc>? {
        if (!f.exists()) return null
        return try {
            val a = JSONArray(f.readText()); val out = mutableListOf<Doc>()
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out.add(Doc(o.getString("id"), o.getString("name"), o.getLong("time"), o.getInt("pages"), o.optString("ocr", "")))
            }
            out
        } catch (e: Exception) { null }
    }

    /** Last resort when both index files are unreadable: rebuild the list from the document folders. */
    private fun rebuild(): MutableList<Doc> {
        val out = mutableListOf<Doc>()
        root.listFiles()?.filter { it.isDirectory && it.name.startsWith("d") }?.forEach { dir ->
            var n = 0; while (File(dir, "p$n.jpg").exists()) n++
            if (n > 0) out.add(Doc(dir.name, "Recovered " + dir.name.removePrefix("d"), dir.lastModified(), n, ""))
        }
        out.sortByDescending { it.time }
        return out
    }

    @Synchronized fun list(): MutableList<Doc> {
        var l = readIndex(index)
        if (l == null) {       // present but unreadable: use the previous copy, else rebuild
            // previous good copy keeps names and text; folders it does not know about are added back too
            l = readIndex(bak) ?: mutableListOf()
            val known = l.map { it.id }.toSet()
            l.addAll(rebuild().filter { it.id !in known && File(root, it.id).isDirectory })
            l.sortByDescending { it.time }
            if (l.isNotEmpty()) try { save(l) } catch (e: Exception) { }
        }
        return l.filter { File(root, it.id).isDirectory }.toMutableList()
    }

    /** Writes to a temp file, flushes it to disk, keeps the previous good index as index.bak, then swaps. */
    @Synchronized fun save(l: List<Doc>) {
        val a = JSONArray()
        l.forEach { a.put(JSONObject().put("id", it.id).put("name", it.name).put("time", it.time).put("pages", it.pages).put("ocr", it.ocr)) }
        val tmp = File(root, "index.tmp")
        java.io.FileOutputStream(tmp).use { o -> o.write(a.toString().toByteArray()); o.fd.sync() }
        if (readIndex(index) != null) index.copyTo(bak, true)
        if (!tmp.renameTo(index)) throw java.io.IOException("index rename failed")
    }

    fun pageFile(id: String, i: Int) = File(root, "$id/p$i.jpg")

    private fun writeJpeg(b: Bitmap, f: File) {
        f.outputStream().use { if (!b.compress(Bitmap.CompressFormat.JPEG, 92, it)) throw java.io.IOException("jpeg write failed") }
    }

    @Synchronized fun addDoc(name: String, pages: List<Bitmap>): Doc {
        val l = list()
        val id = "d" + java.util.UUID.randomUUID()
        try {
            File(root, id).mkdirs()
            pages.forEachIndexed { i, b -> writeJpeg(b, pageFile(id, i)) }
            val d = Doc(id, name, System.currentTimeMillis(), pages.size, "")
            l.add(0, d); save(l)
            return d
        } catch (e: Throwable) { File(root, id).deleteRecursively(); throw e }
    }

    @Synchronized fun appendPages(d: Doc, pages: List<Bitmap>) {
        val docs = list()
        val cur = docs.firstOrNull { it.id == d.id } ?: throw java.io.IOException("document no longer exists")
        val start = cur.pages
        val written = mutableListOf<File>()
        try {
            pages.forEachIndexed { i, bmp ->
                val f = pageFile(cur.id, start + i)
                if (!f.createNewFile()) throw java.io.IOException("page already exists")
                written.add(f); writeJpeg(bmp, f)
            }
            cur.pages += pages.size; cur.ocr = ""; save(docs)
        } catch (e: Throwable) { written.forEach { it.delete() }; throw e }
        d.pages = cur.pages; d.ocr = ""
    }

    @Synchronized fun update(d: Doc) { val l = list(); val i = l.indexOfFirst { it.id == d.id }; if (i >= 0) l[i] = d; save(l) }

    /** Changes only the OCR text of one document, so a slow OCR thread cannot overwrite newer page counts or names. */
    @Synchronized fun setOcr(id: String, text: String) { val l = list(); val i = l.indexOfFirst { it.id == id }; if (i >= 0) { l[i].ocr = text; save(l) } }

    @Synchronized fun delete(d: Doc) {
        val docs = list()
        val from = File(root, d.id)
        val staged = File(root, ".delete_" + java.util.UUID.randomUUID())
        if (docs.none { it.id == d.id }) return
        if (!from.renameTo(staged)) throw java.io.IOException("document move failed")
        try { save(docs.filter { it.id != d.id }) }
        catch (e: Exception) {
            if (!staged.renameTo(from)) throw java.io.IOException("delete rollback failed", e)
            throw e
        }
        staged.deleteRecursively()
    }

    @Synchronized fun deletePage(d: Doc, i: Int) {
        val docs = list()
        val cur = docs.firstOrNull { it.id == d.id } ?: throw java.io.IOException("document no longer exists")
        require(i in 0 until cur.pages)
        if (cur.pages == 1) { delete(cur); d.pages = 0; d.ocr = ""; return }
        val original = cur.pages
        val staged = File(File(root, d.id), ".deleted_" + java.util.UUID.randomUUID())
        move(pageFile(d.id, i), staged)
        var next = i + 1
        try {
            while (next < original) { move(pageFile(d.id, next), pageFile(d.id, next - 1)); next++ }
            cur.pages--; cur.ocr = ""; save(docs)
        } catch (e: Exception) {
            for (k in next - 1 downTo i + 1) move(pageFile(d.id, k - 1), pageFile(d.id, k))
            move(staged, pageFile(d.id, i)); throw e
        }
        staged.delete()
        d.pages = cur.pages; d.ocr = ""
    }

    private fun move(from: File, to: File) {
        if (!from.isFile || to.exists() || !from.renameTo(to)) throw java.io.IOException("page move failed")
    }

    @Synchronized fun swapPages(d: Doc, a: Int, b: Int) {
        val docs = list()
        val live = docs.firstOrNull { it.id == d.id } ?: throw java.io.IOException("document no longer exists")
        if (a !in 0 until live.pages || b !in 0 until live.pages || a == b) return
        val fa = pageFile(d.id, a); val fb = pageFile(d.id, b); val t = File(fa.parentFile, "tmp.jpg")
        move(fa, t)
        try {
            move(fb, fa)
            try { move(t, fb) } catch (e: Exception) { move(fa, fb); throw e }
        } catch (e: Exception) { move(t, fa); throw e }
        live.ocr = ""
        try { save(docs) } catch (e: Exception) { move(fb, t); move(fa, fb); move(t, fa); throw e }
        d.ocr = ""
    }

    @Synchronized fun merge(a: Doc, b: Doc) {
        require(a.id != b.id)
        val docs = list()
        val target = docs.firstOrNull { it.id == a.id } ?: throw java.io.IOException("document no longer exists")
        val source = docs.firstOrNull { it.id == b.id } ?: throw java.io.IOException("document no longer exists")
        val created = mutableListOf<File>()
        val from = File(root, source.id)
        val staged = File(root, ".merge_" + java.util.UUID.randomUUID())
        var moved = false
        try {
            for (k in 0 until source.pages) {
                val dest = pageFile(target.id, target.pages + k)
                if (!dest.createNewFile()) throw java.io.IOException("page already exists")
                created.add(dest)
                pageFile(source.id, k).inputStream().use { i -> dest.outputStream().use { i.copyTo(it) } }
            }
            if (!from.renameTo(staged)) throw java.io.IOException("source folder move failed")
            moved = true
            target.pages += source.pages; target.ocr = ""
            save(docs.filter { it.id != source.id })
        } catch (e: Exception) {
            created.forEach { it.delete() }
            if (moved && !staged.renameTo(from)) throw java.io.IOException("merge rollback failed", e)
            throw e
        }
        staged.deleteRecursively()
        a.pages = target.pages; a.ocr = ""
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
        // halve step by step so the reduction averages pixels instead of skipping them
        var cur = src
        while (maxOf(cur.width, cur.height) >= 960) cur = Bitmap.createScaledBitmap(cur, (cur.width / 2).coerceAtLeast(1), (cur.height / 2).coerceAtLeast(1), true)
        val sc = 480f / maxOf(cur.width, cur.height)
        val b = if (sc < 1f) Bitmap.createScaledBitmap(cur, (cur.width * sc).toInt().coerceAtLeast(16), (cur.height * sc).toInt().coerceAtLeast(16), true) else cur
        val px = IntArray(b.width * b.height); b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        return try { Detect.quadLetterboxed(px, b.width, b.height) } catch (e: Throwable) { null }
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
        require(mat.setPolyToPoly(p, 0, floatArrayOf(0f, 0f, w.toFloat(), 0f, w.toFloat(), h.toFloat(), 0f, h.toFloat()), 0, 4)) { "Invalid page corners" }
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
        return ((x - 50) * 255 / 185).coerceIn(0, 255)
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

    /** Light unsharp mask so thin handwriting stays readable. */
    fun sharpen(b: Bitmap): Bitmap {
        val w = b.width; val h = b.height
        val a = IntArray(w * h); b.getPixels(a, 0, w, 0, 0, w, h)
        val o = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            if (x == 0 || y == 0 || x == w - 1 || y == h - 1) { o[y * w + x] = a[y * w + x]; continue }
            val i = y * w + x; val c = a[i]; val n = a[i - w]; val s2 = a[i + w]; val e = a[i + 1]; val wv = a[i - 1]
            var out = 0xFF shl 24
            for (sh in intArrayOf(16, 8, 0)) {
                val v = 2 * (c shr sh and 255) - ((n shr sh and 255) + (s2 shr sh and 255) + (e shr sh and 255) + (wv shr sh and 255)) / 4
                out = out or (v.coerceIn(0, 255) shl sh)
            }
            o[i] = out
        }
        val r = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); r.setPixels(o, 0, w, 0, 0, w, h); return r
    }

    /** filter: 0 original, 1 document, 2 black and white, 3 gray, 4 color */
    fun render(src: Bitmap, filter: Int, shadow: Boolean, bright: Float, contrast: Float): Bitmap {
        var b = src
        if (shadow || filter == 1 || filter == 2) b = flatten(b)
        if (filter == 1) b = sharpen(b)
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

    fun jpeg(b: Bitmap, q: Int): ByteArray { val o = ByteArrayOutputStream(); if (!b.compress(Bitmap.CompressFormat.JPEG, q, o)) throw java.io.IOException("jpeg encoding failed"); return o.toByteArray() }
}

/** Compression levels: 0 small, 1 balanced, 2 original quality. */
object Export {
    private val sides = intArrayOf(1100, 1600, 2400)
    private val quals = intArrayOf(50, 70, 90)

    fun levelBytes(b: Bitmap, level: Int): ByteArray = Img.jpeg(Img.fit(b, sides[level]), quals[level])

    /** Bounded best effort. Report an unmet target rather than shrinking indefinitely. */
    internal fun compressionSteps(): List<Pair<Int, Int>> =
        listOf(2000, 1600, 1280, 1024, 819, 655, 600).flatMapIndexed { i, side ->
            (if (i == 0) listOf(80, 70, 60, 50) else listOf(55, 45, 35, 30)).map { side to it }
        }

    fun targetBytes(encode: (side: Int, quality: Int) -> List<ByteArray>, target: Long): List<ByteArray> {
        for ((side, q) in compressionSteps()) {
            val out = encode(side, q)
            if (out.sumOf { it.size.toLong() } <= target || (side == 600 && q == 30)) return out
        }
        error("compression ladder has no final step")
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
            require(d.size >= 2 && d[0] > 0 && d[1] > 0) { "Invalid PDF page image" }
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
