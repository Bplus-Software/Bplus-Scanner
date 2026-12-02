package com.bplus.scanner

import kotlin.math.*
import kotlin.math.roundToInt

/** Pure-Kotlin page detector: color gradients + Hough lines + rectangle scoring. No Android types, so it runs in unit tests. */
object Detect {
    private class Cand(val q: List<DoubleArray>, val pre: Double, val ids: IntArray)
    private class Ln(val th: Double, val rho: Double, val votes: Int) {
        val c = cos(th); val s = sin(th)
    }

    private fun dark(px: IntArray, i: Int): Boolean { val c = px[i]; return ((c shr 16 and 255) + (c shr 8 and 255) + (c and 255)) < 36 }

    /** Live preview frames come with black letterbox bars (and HUD pixels); find the picture area, detect inside it, map back to full-frame coordinates. */
    fun quadLetterboxed(px: IntArray, w: Int, h: Int): FloatArray? {
        fun rowDark(y: Int): Boolean { var d = 0; var n = 0; var x = 0; while (x < w) { if (dark(px, y * w + x)) d++; n++; x += 3 }; return d * 100 >= n * 96 }
        fun colDark(x: Int): Boolean { var d = 0; var n = 0; var y = 0; while (y < h) { if (dark(px, y * w + x)) d++; n++; y += 3 }; return d * 100 >= n * 96 }
        var t = 0; while (t < h / 2 && rowDark(t)) t++
        var b = h; while (b > h / 2 && rowDark(b - 1)) b--
        var l = 0; while (l < w / 2 && colDark(l)) l++
        var r = w; while (r > w / 2 && colDark(r - 1)) r--
        if (t < h / 50) t = 0; if (h - b < h / 50) b = h; if (l < w / 50) l = 0; if (w - r < w / 50) r = w
        val cw = r - l; val ch = b - t
        if (cw < 32 || ch < 32) return null
        if (cw == w && ch == h) return quad(px, w, h)
        val sub = IntArray(cw * ch)
        for (y in 0 until ch) System.arraycopy(px, (t + y) * w + l, sub, y * cw, cw)
        val q = quad(sub, cw, ch) ?: return null
        return FloatArray(8) { i -> if (i % 2 == 0) (l + q[i] * cw) / w else (t + q[i] * ch) / h }
    }

    /** px = ARGB pixels (sw x sh). Returns TL,TR,BR,BL normalized (x,y pairs) or null when no page-like quad passes the checks. */
    fun quad(px: IntArray, sw: Int, sh: Int): FloatArray? {
        val sc = 240.0 / max(sw, sh)
        val w = max(16, (sw * sc).toInt()); val h = max(16, (sh * sc).toInt())
        val ch = Array(3) { FloatArray(w * h) }
        for (y in 0 until h) {
            val y0 = y * sh / h; val y1 = max(y0 + 1, (y + 1) * sh / h)
            for (x in 0 until w) {
                val x0 = x * sw / w; val x1 = max(x0 + 1, (x + 1) * sw / w)
                var r = 0L; var g = 0L; var b = 0L; var n = 0
                for (yy in y0 until min(y1, sh)) for (xx in x0 until min(x1, sw)) {
                    val c = px[yy * sw + xx]; r += c shr 16 and 255; g += c shr 8 and 255; b += c and 255; n++
                }
                if (n == 0) n = 1
                ch[0][y * w + x] = r.toFloat() / n; ch[1][y * w + x] = g.toFloat() / n; ch[2][y * w + x] = b.toFloat() / n
            }
        }
        for (c in 0..2) for (k in 0..1) blur(ch[c], w, h)
        val mag = FloatArray(w * h); val ang = FloatArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            var bm = 0f; var ba = 0f
            for (c in 0..2) {
                val a = ch[c]; val i = y * w + x
                val gx = (a[i - w + 1] + 2 * a[i + 1] + a[i + w + 1]) - (a[i - w - 1] + 2 * a[i - 1] + a[i + w - 1])
                val gy = (a[i + w - 1] + 2 * a[i + w] + a[i + w + 1]) - (a[i - w - 1] + 2 * a[i - w] + a[i - w + 1])
                val m = hypot(gx, gy)
                if (m > bm) { bm = m; ba = atan2(gy, gx) }
            }
            mag[y * w + x] = bm; ang[y * w + x] = ba
        }
        val sorted = mag.copyOf(); sorted.sort()
        var best: FloatArray? = null; var bestScore = 0.0
        for (pct in doubleArrayOf(0.88, 0.78)) {
            val thr = max(sorted[(sorted.size * pct).toInt().coerceAtMost(sorted.size - 1)], 24f)
            val r = search(mag, ang, w, h, thr, ch) ?: continue
            if (r.second > bestScore) { bestScore = r.second; best = r.first }
        }
        return best?.let { try { refineMargin(it, ch, w, h) } catch (e: Throwable) { it } }
    }

    /** The box often sits on the printed frame. Move each side outward through the white paper margin to the paper/cloth step. */
    private fun refineMargin(b: FloatArray, ch: Array<FloatArray>, w: Int, h: Int): FloatArray {
        val q = List(4) { doubleArrayOf(b[it * 2] * w - 0.5, b[it * 2 + 1] * h - 0.5) }
        val st = interiorStats(q, ch, w, h) ?: return b
        val paper = st.ml.toDouble()
        val cx = q.sumOf { it[0] } / 4; val cy = q.sumOf { it[1] } / 4
        val maxD = (0.07 * max(w, h)).toInt().coerceAtLeast(6)
        val off = DoubleArray(4)
        val nrm = Array(4) { DoubleArray(2) }
        for (k in 0..3) {
            val a = q[k]; val c = q[(k + 1) % 4]
            val dx = c[0] - a[0]; val dy = c[1] - a[1]; val len = hypot(dx, dy); if (len < 1) return b
            var nx = -dy / len; var ny = dx / len
            if ((cx - a[0]) * nx + (cy - a[1]) * ny > 0) { nx = -nx; ny = -ny }
            nrm[k][0] = nx; nrm[k][1] = ny
            val n = 20
            val prof = DoubleArray(maxD + 5); val cdev = DoubleArray(maxD + 5)
            for (d in 0 until prof.size) {
                val vs = ArrayList<Double>(); val rr = ArrayList<Double>(); val gg = ArrayList<Double>()
                for (i in 0 until n) {
                    val t = 0.12 + 0.76 * i / (n - 1)
                    val xx = (a[0] + dx * t + nx * (d - 1)).roundToInt(); val yy = (a[1] + dy * t + ny * (d - 1)).roundToInt()
                    if (xx < 1 || yy < 1 || xx >= w - 1 || yy >= h - 1) continue
                    val j = yy * w + xx; val sm = (ch[0][j] + ch[1][j] + ch[2][j]).toDouble(); vs.add(sm); rr.add(ch[0][j] / sm); gg.add(ch[1][j] / sm)
                }
                prof[d] = if (vs.size < n / 2) -1.0 else vs.sorted()[vs.size / 2]
                cdev[d] = if (vs.size < n / 2) 1.0 else hypot(rr.sorted()[rr.size / 2] - st.mr, gg.sorted()[gg.size / 2] - st.mg)
            }
            var bestD = 0; var bestDrop = 0.0
            for (d in 2..maxD) {
                if (prof[d] < 0 || prof[d + 2] < 0 || prof[d - 1] < 0) break
                // margin so far must look like paper
                if (prof[d] < 0.82 * paper || (d >= 3 && cdev[d - 1] > 0.014)) break
                if (prof[d + 3] < 0 || prof[d - 2] < 0) break
                val drop = (prof[d - 2] + prof[d - 1] + prof[d]) / 3 - (prof[d + 1] + prof[d + 2] + prof[d + 3]) / 3
                if (drop > bestDrop) { bestDrop = drop; bestD = d }
            }
            if (bestDrop > 0.03 * paper && bestD >= 2) off[k] = bestD.toDouble()
        }
        if (off.all { it == 0.0 }) return b
        // rebuild corners from the shifted side lines
        fun lineAt(k: Int): DoubleArray { // point + dir
            val a = q[k]; val c = q[(k + 1) % 4]
            return doubleArrayOf(a[0] + nrm[k][0] * off[k], a[1] + nrm[k][1] * off[k], c[0] - a[0], c[1] - a[1])
        }
        val out = FloatArray(8)
        for (k in 0..3) { // corner k = side (k-1) ^ side k
            val l1 = lineAt((k + 3) % 4); val l2 = lineAt(k)
            val den = l1[2] * l2[3] - l1[3] * l2[2]
            if (abs(den) < 1e-6) return b
            val tt = ((l2[0] - l1[0]) * l2[3] - (l2[1] - l1[1]) * l2[2]) / den
            val x = (l1[0] + tt * l1[2]).coerceIn(0.0, w - 1.0); val y = (l1[1] + tt * l1[3]).coerceIn(0.0, h - 1.0)
            out[k * 2] = ((x + 0.5) / w).toFloat(); out[k * 2 + 1] = ((y + 0.5) / h).toFloat()
        }
        return out
    }

    private fun blur(a: FloatArray, w: Int, h: Int) {
        val t = a.copyOf()
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            var s = 0f; for (dy in -1..1) for (dx in -1..1) s += t[(y + dy) * w + x + dx]
            a[y * w + x] = s / 9f
        }
    }

    private fun search(mag: FloatArray, ang: FloatArray, w: Int, h: Int, thr: Float, ch: Array<FloatArray>): Pair<FloatArray, Double>? {
        val nT = 180; val diag = ceil(hypot(w.toDouble(), h.toDouble())).toInt(); val nR = diag * 2 + 1
        val acc = IntArray(nT * nR)
        val cs = DoubleArray(nT) { cos(it * PI / nT) }; val sn = DoubleArray(nT) { sin(it * PI / nT) }
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x; if (mag[i] < thr) continue
            var a = ang[i].toDouble(); if (a < 0) a += PI; if (a >= PI) a -= PI
            val ti = (a / PI * nT).roundToInt()
            for (d in -10..10) {
                val t = ((ti + d) % nT + nT) % nT
                val rho = x * cs[t] + y * sn[t]
                // theta in [0,pi): rho may be negative, that is fine
                acc[t * nR + (rho.roundToInt() + diag)]++
            }
        }
        val lines = ArrayList<Ln>()
        val minVotes = max(20, max(w, h) / 8)
        for (n in 0 until 24) {
            var bi = -1; var bv = 0
            for (i in acc.indices) if (acc[i] > bv) { bv = acc[i]; bi = i }
            if (bv < minVotes) break
            val t = bi / nR; val r = bi % nR - diag
            lines.add(Ln(t * PI / nT, r.toDouble(), bv))
            for (dt in -8..8) { val tt = ((t + dt) % nT + nT) % nT
                for (dr in -7..7) { val rr = r + dr + diag; if (rr in 0 until nR) acc[tt * nR + rr] = 0 } }
        }
        if (lines.size < 4) return null
        fun adiff(a: Ln, b: Ln): Double { var d = abs(a.th - b.th); if (d > PI) d -= PI; return min(d, PI - d) }
        // parallel pairs
        val pairs = ArrayList<IntArray>()
        val minSep = 0.2 * min(w, h)
        for (i in lines.indices) for (j in i + 1 until lines.size) {
            if (adiff(lines[i], lines[j]) > Math.toRadians(18.0)) continue
            // signed distance between lines along the mean normal
            val a = lines[i]; val b = lines[j]
            val flip = if (cos(a.th - b.th) < 0) -1.0 else 1.0
            val sep = abs(a.rho - flip * b.rho)
            if (sep >= minSep) pairs.add(intArrayOf(i, j))
        }
        var best: FloatArray? = null; var bs = 0.0
        val cands = ArrayList<Cand>()
        for (pi in pairs.indices) for (pj in pi + 1 until pairs.size) {
            val p = pairs[pi]; val q = pairs[pj]
            if (p[0] == q[0] || p[0] == q[1] || p[1] == q[0] || p[1] == q[1]) continue
            val da = Math.toDegrees(adiff(lines[p[0]], lines[q[0]]))
            if (da < 60 || da > 90 + 0.0 && da > 90.0) { if (da < 60) continue }
            val a = lines[p[0]]; val b = lines[p[1]]; val c = lines[q[0]]; val d = lines[q[1]]
            val pts = arrayOf(inter(a, c), inter(a, d), inter(b, d), inter(b, c))
            if (pts.any { it == null }) continue
            val P = pts.map { it!! }
            val mx = 0.06 * w; val my = 0.06 * h
            if (P.any { it[0] < -mx || it[0] > w + mx || it[1] < -my || it[1] > h + my }) continue
            val o = orderTlTrBrBl(P) ?: continue
            if (!convex(o)) continue
            val cl = o.map { doubleArrayOf(it[0].coerceIn(0.0, w - 1.0), it[1].coerceIn(0.0, h - 1.0)) }
            val area = polyArea(cl) / (w * h)
            if (area < 0.15 || area > 0.97) continue
            var ok = true
            for (k in 0..3) {
                val u = cl[k]; val v = cl[(k + 1) % 4]
                val len = hypot(u[0] - v[0], u[1] - v[1]); if (len < 0.2 * min(w, h)) ok = false
                val ang2 = Math.toDegrees(atan2(v[1] - u[1], v[0] - u[0])) - Math.toDegrees(atan2(cl[(k + 2) % 4][1] - v[1], cl[(k + 2) % 4][0] - v[0]))
                var turn = abs(ang2) % 360; if (turn > 180) turn = 360 - turn
                if (turn < 55 || turn > 125) ok = false
            }
            if (!ok) continue
            var sum = 0.0; var mn = 1.0
            for (k in 0..3) { val s = support(o[k], o[(k + 1) % 4], mag, ang, w, h, thr); sum += s; mn = min(mn, s) }
            val mean = sum / 4
            if (mn < 0.45 || mean < 0.6) continue
            var cs2 = 0.0; var cmin = 1e9
            for (k in 0..3) { val cv = contrast(o[k], o[(k + 1) % 4], o[(k + 2) % 4], ch, w, h).coerceAtMost(100.0) / 100.0; cs2 += cv; cmin = min(cmin, cv) }
            val con = 0.5 * cs2 / 4 + 0.5 * cmin
            if (con < 0.15) continue
            cands.add(Cand(cl, mean * con, intArrayOf(p[0], q[1], p[1], q[0])))
        }
        cands.sortByDescending { it.pre }
        for (cd0 in cands.take(16)) {
            val cd = grow(cd0, lines, ch, mag, ang, w, h, thr)
            val hom = homogeneity(cd.q, ch, w, h)
            if (hom < 0.8) continue
            val pm = outsidePaper(cd.q, ch, w, h)
            val score = cd.pre * hom * hom * hom * (1.0 - 0.85 * pm).pow(2)
            if (score > bs) { bs = score; best = FloatArray(8) { i -> val pt = cd.q[i / 2]; if (i % 2 == 0) ((pt[0] + 0.5) / w).toFloat() else ((pt[1] + 0.5) / h).toFloat() } }
        }
        return best?.let { Pair(it, bs) }
    }

    private fun inter(a: Ln, b: Ln): DoubleArray? {
        val det = a.c * b.s - a.s * b.c; if (abs(det) < 0.2) return null
        return doubleArrayOf((a.rho * b.s - a.s * b.rho) / det, (a.c * b.rho - a.rho * b.c) / det)
    }

    private fun orderTlTrBrBl(p: List<DoubleArray>): List<DoubleArray>? {
        val s = p.map { it[0] + it[1] }; val d = p.map { it[0] - it[1] }
        val tl = s.indexOf(s.min()); val br = s.indexOf(s.max()); val tr = d.indexOf(d.max()); val bl = d.indexOf(d.min())
        if (setOf(tl, tr, br, bl).size != 4) return null
        return listOf(p[tl], p[tr], p[br], p[bl])
    }

    private fun convex(p: List<DoubleArray>): Boolean {
        var sg = 0
        for (k in 0..3) {
            val a = p[k]; val b = p[(k + 1) % 4]; val c = p[(k + 2) % 4]
            val cr = (b[0] - a[0]) * (c[1] - b[1]) - (b[1] - a[1]) * (c[0] - b[0])
            val s = if (cr > 0) 1 else -1
            if (sg == 0) sg = s else if (s != sg) return false
        }
        return true
    }

    private fun polyArea(p: List<DoubleArray>): Double {
        var a = 0.0
        for (k in p.indices) { val u = p[k]; val v = p[(k + 1) % p.size]; a += u[0] * v[1] - v[0] * u[1] }
        return abs(a) / 2
    }

    private fun support(u: DoubleArray, v: DoubleArray, mag: FloatArray, ang: FloatArray, w: Int, h: Int, thr: Float): Double {
        val n = 48; var hit = 0.0
        val dx = v[0] - u[0]; val dy = v[1] - u[1]
        var na = atan2(dx, -dy); if (na < 0) na += PI; if (na >= PI) na -= PI // line normal angle
        for (i in 0 until n) {
            val t = 0.04 + 0.92 * i / (n - 1)
            val x = (u[0] + dx * t).roundToInt(); val y = (v[1].let { u[1] + dy * t }).roundToInt()
            if (x < 1 || y < 1 || x > w - 2 || y > h - 2) { hit += 0.5; continue }
            var ok = false
            loop@ for (yy in y - 2..y + 2) for (xx in x - 2..x + 2) {
                if (xx < 1 || yy < 1 || xx > w - 2 || yy > h - 2) continue
                val j = yy * w + xx; if (mag[j] < thr) continue
                var a = ang[j].toDouble(); if (a < 0) a += PI; if (a >= PI) a -= PI
                var d = abs(a - na); d = min(d, PI - d)
                if (d < Math.toRadians(22.0)) { ok = true; break@loop }
            }
            if (ok) hit += 1.0
        }
        return hit / n
    }

    /** Median color step across a side: strip just inside vs strip just outside (inside = toward the quad center). */
    private fun contrast(u: DoubleArray, v: DoubleArray, next: DoubleArray, ch: Array<FloatArray>, w: Int, h: Int): Double {
        val dx = v[0] - u[0]; val dy = v[1] - u[1]; val len = hypot(dx, dy); if (len < 1) return 0.0
        var nx = -dy / len; var ny = dx / len
        val cx = (u[0] + next[0]) / 2; val cy = (u[1] + next[1]) / 2 // opposite corner midpoint is on the inner side
        if ((cx - u[0]) * nx + (cy - u[1]) * ny < 0) { nx = -nx; ny = -ny }
        val vals = ArrayList<Double>()
        for (i in 0 until 32) {
            val t = 0.06 + 0.88 * i / 31
            val x = u[0] + dx * t; val y = u[1] + dy * t
            val xi = x + nx * 4; val yi = y + ny * 4; val xo = x - nx * 4; val yo = y - ny * 4
            if (xi < 0 || yi < 0 || xo < 0 || yo < 0 || xi >= w || xo >= w || yi >= h || yo >= h) { vals.add(0.0); continue }
            var d = 0.0
            for (c in 0..2) { val a = ch[c][yi.toInt() * w + xi.toInt()]; val b = ch[c][yo.toInt() * w + xo.toInt()]; d += (a - b) * (a - b) }
            vals.add(sqrt(d))
        }
        vals.sort(); return vals[vals.size / 2]
    }

    /** Share of interior pixels whose chromaticity (shadow-proof color ratio) matches the interior median. A page is one paper color; a box that includes cloth or skin is not. */
    private fun homogeneity(q: List<DoubleArray>, ch: Array<FloatArray>, w: Int, h: Int): Double {
        var x0 = w.toDouble(); var x1 = 0.0; var y0 = h.toDouble(); var y1 = 0.0
        for (p in q) { x0 = min(x0, p[0]); x1 = max(x1, p[0]); y0 = min(y0, p[1]); y1 = max(y1, p[1]) }
        val rs = ArrayList<Float>(); val gs = ArrayList<Float>(); 
        val cx = q.sumOf { it[0] } / 4; val cy = q.sumOf { it[1] } / 4
        var y = y0.toInt() + 1
        while (y < y1.toInt()) {
            var x = x0.toInt() + 1
            while (x < x1.toInt()) {
                if (inside(q, x + 0.5, y + 0.5, cx, cy, 5.0)) {
                    val i = y * w + x; val sum = ch[0][i] + ch[1][i] + ch[2][i]
                    if (sum > 240f) { rs.add(ch[0][i] / sum); gs.add(ch[1][i] / sum) }
                }
                x += 2
            }
            y += 2
        }
        if (rs.size < 30) return 0.0
        val mr = rs.sorted()[rs.size / 2]; val mg = gs.sorted()[gs.size / 2]
        var ok = 0
        for (k in rs.indices) if (hypot(rs[k] - mr, gs[k] - mg) < 0.013) ok++
        return ok.toDouble() / rs.size
    }

    /** Point in convex quad, at least `margin` px inside every side. */
    private fun inside(q: List<DoubleArray>, x: Double, y: Double, cx: Double, cy: Double, margin: Double): Boolean {
        for (k in 0..3) {
            val a = q[k]; val b = q[(k + 1) % 4]
            val dx = b[0] - a[0]; val dy = b[1] - a[1]; val len = hypot(dx, dy); if (len < 1) return false
            var d = ((x - a[0]) * -dy + (y - a[1]) * dx) / len
            val dc = ((cx - a[0]) * -dy + (cy - a[1]) * dx) / len
            if (dc < 0) d = -d
            if (d < margin) return false
        }
        return true
    }

    private class Stats(val mr: Float, val mg: Float, val ml: Float)

    private fun interiorStats(q: List<DoubleArray>, ch: Array<FloatArray>, w: Int, h: Int): Stats? {
        val cx = q.sumOf { it[0] } / 4; val cy = q.sumOf { it[1] } / 4
        val rs = ArrayList<Float>(); val gs = ArrayList<Float>(); val ls = ArrayList<Float>()
        var x0 = w.toDouble(); var x1 = 0.0; var y0 = h.toDouble(); var y1 = 0.0
        for (p in q) { x0 = min(x0, p[0]); x1 = max(x1, p[0]); y0 = min(y0, p[1]); y1 = max(y1, p[1]) }
        var y = y0.toInt() + 1
        while (y < y1.toInt()) { var x = x0.toInt() + 1
            while (x < x1.toInt()) {
                if (inside(q, x + 0.5, y + 0.5, cx, cy, 4.0)) { val i = y * w + x; val sum = ch[0][i] + ch[1][i] + ch[2][i]; if (sum > 240f) { rs.add(ch[0][i] / sum); gs.add(ch[1][i] / sum); ls.add(sum) } }
                x += 3 }
            y += 3 }
        if (rs.size < 30) return null
        return Stats(rs.sorted()[rs.size / 2], gs.sorted()[gs.size / 2], ls.sorted()[ls.size / 2])
    }

    /** Fraction of just-outside samples beside side k that look like the paper inside. */
    private fun sidePaper(q: List<DoubleArray>, k: Int, st: Stats, ch: Array<FloatArray>, w: Int, h: Int, loose: Boolean = false): Double {
        val cx = q.sumOf { it[0] } / 4; val cy = q.sumOf { it[1] } / 4
        val a = q[k]; val b = q[(k + 1) % 4]
        val dx = b[0] - a[0]; val dy = b[1] - a[1]; val len = hypot(dx, dy); if (len < 1) return 0.0
        var nx = -dy / len; var ny = dx / len
        if ((cx - a[0]) * nx + (cy - a[1]) * ny > 0) { nx = -nx; ny = -ny }
        var sideTot = 0; var sidePaper = 0
        val steps = (len / 3).toInt().coerceAtLeast(8)
        for (i in 0 until steps) {
            val t = 0.05 + 0.9 * i / (steps - 1)
            var hit = 0; var n = 0
            for (d in intArrayOf(5, 8, 11)) {
                val xx = (a[0] + dx * t + nx * d).toInt(); val yy = (a[1] + dy * t + ny * d).toInt()
                if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                val j = yy * w + xx; val sum = ch[0][j] + ch[1][j] + ch[2][j]
                n++
                val cd = hypot(ch[0][j] / sum - st.mr, ch[1][j] / sum - st.mg)
                if (loose) { if (sum > 120f && cd < 0.016 && sum < st.ml * 1.5f) hit++ }
                else if (sum > 240f && cd < 0.013 && sum > st.ml * 0.6f && sum < st.ml * 1.4f) hit++
            }
            if (n > 0) { sideTot++; if (hit * 2 >= n) sidePaper++ }
        }
        return if (sideTot == 0) 0.0 else sidePaper.toDouble() / sideTot
    }

    private fun outsidePaper(q: List<DoubleArray>, ch: Array<FloatArray>, w: Int, h: Int): Double {
        val st = interiorStats(q, ch, w, h) ?: return 0.0
        var s = 0.0; for (k in 0..3) s += sidePaper(q, k, st, ch, w, h)
        return s / 4
    }

    private fun quadFromLines(ids: IntArray, lines: List<Ln>, w: Int, h: Int): List<DoubleArray>? {
        // ids = [a, d, b, c]: corners a^c, a^d, b^d, b^c
        val a = lines[ids[0]]; val d = lines[ids[1]]; val b = lines[ids[2]]; val c = lines[ids[3]]
        val pts = arrayOf(inter(a, c), inter(a, d), inter(b, d), inter(b, c))
        if (pts.any { it == null }) return null
        val P = pts.map { it!! }
        val mx = 0.06 * w; val my = 0.06 * h
        if (P.any { it[0] < -mx || it[0] > w + mx || it[1] < -my || it[1] > h + my }) return null
        if (!convex(P)) return null
        val cl = P.map { doubleArrayOf(it[0].coerceIn(0.0, w - 1.0), it[1].coerceIn(0.0, h - 1.0)) }
        val area = polyArea(cl) / (w * h)
        if (area < 0.15 || area > 0.97) return null
        for (k in 0..3) { val u = cl[k]; val v = cl[(k + 1) % 4]; if (hypot(u[0] - v[0], u[1] - v[1]) < 0.2 * min(w, h)) return null }
        return cl
    }

    /** If a side of the quad has paper-colored pixels right outside it, the quad sits inside the page: move that side to a parallel edge line further out, when the paper/background step supports it. */
    private fun grow(c0: Cand, lines0: List<Ln>, ch: Array<FloatArray>, mag: FloatArray, ang: FloatArray, w: Int, h: Int, thr: Float): Cand {
        var cur = c0
        val lines = ArrayList<Ln>(lines0)
        val ids = c0.ids.copyOf()
        var q = quadFromLines(ids, lines, w, h) ?: return c0
        val q0 = q
        for (iter in 0 until 3) {
            val st = interiorStats(q, ch, w, h) ?: return cur
            var changed = false
            for (k in 0..3) {
                val before = sidePaper(q, k, st, ch, w, h, true)
                if (before < 0.4) continue
                val old = lines[ids[k]]
                var bestId = -1; var bestFrac = before; var bestQ: List<DoubleArray>? = null
                for (li in lines.indices) {
                    if (li == ids[k] || li in ids) continue
                    val L = lines[li]
                    var dth = abs(L.th - old.th); if (dth > PI) dth -= PI; dth = min(dth, PI - dth)
                    if (dth > Math.toRadians(6.0)) continue
                    val trial = ids.copyOf(); trial[k] = li
                    val tq = quadFromLines(trial, lines, w, h) ?: continue
                    // must be outward: area grows
                    if (polyArea(tq) <= polyArea(q) * 1.003) continue
                    if (polyArea(tq) > polyArea(q) * 1.6) continue
                    val frac = sidePaper(tq, k, st, ch, w, h, true)
                    val sup = support(tq[k], tq[(k + 1) % 4], mag, ang, w, h, thr)
                    if (sup < 0.45) continue
                    if (frac < bestFrac - 0.2 || (frac <= bestFrac && bestId >= 0 && polyArea(tq) < polyArea(bestQ!!))) {
                        // prefer lower paper fraction, then the nearer one
                        bestFrac = frac; bestId = li; bestQ = tq
                    }
                }
                if (bestId >= 0 && bestQ != null && bestFrac < 0.4) {
                    val hom = homogeneity(bestQ, ch, w, h)
                    if (hom >= 0.85) { ids[k] = bestId; q = bestQ; changed = true; break }
                }
                // No Hough line fits: walk this side outward until the paper ends (first offset with a weak edge and non-paper just outside).
                val cx = q.sumOf { it[0] } / 4; val cy = q.sumOf { it[1] } / 4
                val sgn = if (old.c * cx + old.s * cy < old.rho) 1.0 else -1.0
                val maxD = (0.2 * min(w, h)).toInt()
                for (d in 2..maxD) {
                    val nl = Ln(old.th, old.rho + sgn * d, 0)
                    lines.add(nl)
                    val trial = ids.copyOf(); trial[k] = lines.size - 1
                    val tq = quadFromLines(trial, lines, w, h)
                    if (tq == null) { if (d > 4) break else continue }
                    if (polyArea(tq) > polyArea(q) * 1.6) break
                    if (tq.any { it[0] < 3 || it[1] < 3 || it[0] > w - 4 || it[1] > h - 4 }) break
                    if (sidePaper(tq, k, st, ch, w, h, true) < 0.4 && support(tq[k], tq[(k + 1) % 4], mag, ang, w, h, thr * 0.5f) >= 0.5) {
                        if (homogeneity(tq, ch, w, h) >= 0.85) { ids[k] = lines.size - 1; q = tq; changed = true }
                        break
                    }
                }
                if (changed) break
            }
            if (!changed) break
        }
        return if (q === q0) c0 else Cand(orderTlTrBrBl(q) ?: return c0, c0.pre, ids)
    }
}
