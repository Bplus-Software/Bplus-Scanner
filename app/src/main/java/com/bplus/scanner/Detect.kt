package com.bplus.scanner

import kotlin.math.*

/** Pure-Kotlin page detector: color gradients + Hough lines + rectangle scoring. No Android types, so it runs in unit tests. */
object Detect {
    private class Ln(val th: Double, val rho: Double, val votes: Int) {
        val c = cos(th); val s = sin(th)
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
        return best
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
            val score = mean * con * area.pow(0.0)
            if (score > bs) { bs = score; best = FloatArray(8) { i -> val pt = cl[i / 2]; if (i % 2 == 0) ((pt[0] + 0.5) / w).toFloat() else ((pt[1] + 0.5) / h).toFloat() } }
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
}

