package com.bplus.scanner

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.core.content.FileProvider
import com.googlecode.tesseract.android.TessBaseAPI
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object Ocr {
    private const val BEST_URL = "https://raw.githubusercontent.com/tesseract-ocr/tessdata_best/e12c65a915945e4c28e237a9b52bc4a8f39a0cec/ara.traineddata"

    private const val BEST_BYTES = 12603724L
    private const val BEST_SHA = "ab9d157d8e38ca00e7e39c7d5363a5239e053f5b0dbdb3167dde9d8124335896"

    private fun bestDir(ctx: Context) = File(ctx.filesDir, "tess_best")
    private fun fastDir(ctx: Context) = File(ctx.filesDir, "tess_fast")
    fun bestInstalled(ctx: Context) = File(bestDir(ctx), "tessdata/ara.traineddata").let { it.exists() && it.length() > 5_000_000 }

    private fun copyAsset(ctx: Context, name: String, dest: File) {
        val size = ctx.assets.openFd("tessdata/$name").use { it.length }
        if (dest.exists() && dest.length() == size) return
        dest.parentFile?.mkdirs()
        ctx.assets.open("tessdata/$name").use { i -> dest.outputStream().use { o -> i.copyTo(o) } }
    }

    private fun prepare(ctx: Context, best: Boolean): File {
        val root = if (best) bestDir(ctx) else fastDir(ctx)
        copyAsset(ctx, "eng.traineddata", File(root, "tessdata/eng.traineddata"))
        if (!best) copyAsset(ctx, "ara.traineddata", File(root, "tessdata/ara.traineddata"))
        return root
    }

    private fun runWith(ctx: Context, bmp: Bitmap, best: Boolean): String {
        val root = prepare(ctx, best)
        val api = TessBaseAPI()
        try {
            if (!api.init(root.absolutePath, "ara+eng")) throw IllegalStateException("OCR engine did not start")
            api.setImage(Img.fit(bmp, 2200))
            return (api.getUTF8Text() ?: "").trim()
        } finally { api.recycle() }
    }

    /** Throws when the engine fails; a broken accurate model falls back to the bundled one. */
    @Synchronized
    fun run(ctx: Context, bmp: Bitmap, useBest: Boolean): String {
        val best = useBest && bestInstalled(ctx)
        return try { runWith(ctx, bmp, best) } catch (e: Exception) { if (best) runWith(ctx, bmp, false) else throw e }
    }

    @Synchronized
    fun downloadBest(ctx: Context, progress: (Int) -> Unit): Boolean {
        val dest = File(bestDir(ctx), "tessdata/ara.traineddata"); dest.parentFile?.mkdirs()
        val tmp = File(dest.path + ".part")
        return try {
            val c = URL(BEST_URL).openConnection() as HttpURLConnection
            c.connectTimeout = 15000; c.readTimeout = 30000
            val total = BEST_BYTES
            val md = MessageDigest.getInstance("SHA-256")
            try { c.inputStream.use { i -> tmp.outputStream().use { o ->
                val b = ByteArray(65536); var n = 0L; var r: Int
                var shown = -1
                while (i.read(b).also { r = it } > 0) {
                    n += r; if (n > total) throw java.io.IOException("model size mismatch")
                    o.write(b, 0, r); md.update(b, 0, r)
                    val pct = (n * 100 / total).toInt(); if (pct != shown) { shown = pct; progress(pct) }
                }
            } } } finally { c.disconnect() }
            if (tmp.length() != total || md.digest().joinToString("") { "%02x".format(it) } != BEST_SHA) { tmp.delete(); return false }
            // prove the engine can load it before it counts as installed
            val probeDir = File(ctx.cacheDir, "tessprobe/tessdata"); probeDir.mkdirs()
            tmp.copyTo(File(probeDir, "ara.traineddata"), true)
            val api = TessBaseAPI()
            val ok = try { api.init(probeDir.parentFile!!.absolutePath, "ara") } finally { api.recycle(); probeDir.parentFile?.deleteRecursively() }
            if (!ok) { tmp.delete(); return false }
            if (!tmp.renameTo(dest)) { tmp.delete(); return false }
            true
        } catch (e: Exception) { tmp.delete(); false }
    }
}

object Backup {
    private fun stamp() = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())

    fun backupTo(ctx: Context, store: Store, tree: Uri): Boolean {
        val tmp = File(ctx.cacheDir, "backup-" + java.util.UUID.randomUUID() + ".zip")
        var doc: Uri? = null
        return try {
            synchronized(store) {
                val docs = store.list()
                ZipOutputStream(tmp.outputStream().buffered()).use { z ->
                    val index = File(store.root, "index.json")
                    z.putNextEntry(ZipEntry("index.json"))
                    if (index.isFile) index.inputStream().use { it.copyTo(z) } else z.write("[]".toByteArray())
                    z.closeEntry()
                    for (d in docs) for (i in 0 until d.pages) {
                        val f = store.pageFile(d.id, i)
                        z.putNextEntry(ZipEntry("${d.id}/p$i.jpg")); f.inputStream().use { it.copyTo(z) }; z.closeEntry()
                    }
                }
            }
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            doc = DocumentsContract.createDocument(ctx.contentResolver, parent, "application/zip", "BPlus-Scanner-backup-${stamp()}.zip") ?: return false
            ctx.contentResolver.openOutputStream(doc)!!.use { o -> tmp.inputStream().use { it.copyTo(o) } }
            // read it back: the copy must have the same size as what we wrote
            var n = 0L
            ctx.contentResolver.openInputStream(doc)!!.use { i -> val b = ByteArray(65536); var r: Int; while (i.read(b).also { r = it } > 0) n += r }
            if (n != tmp.length()) throw java.io.IOException("backup size mismatch")
            true
        } catch (e: Exception) {
            try { doc?.let { DocumentsContract.deleteDocument(ctx.contentResolver, it) } } catch (x: Exception) { }
            false
        } finally { tmp.delete() }
    }

    /** Restores from a backup zip; existing documents with the same id are replaced, others stay.
     *  Everything is unpacked to a temp folder and checked first; the library is only touched for documents that are complete. */
    fun restore(ctx: Context, store: Store, zip: Uri): Int {
        val work = File(ctx.cacheDir, "restore-" + java.util.UUID.randomUUID()); work.mkdirs()
        return try {
            val canon = work.canonicalPath + File.separator
            ZipInputStream(ctx.contentResolver.openInputStream(zip)!!.buffered()).use { z ->
                var e = z.nextEntry
                while (e != null) {
                    val target = File(work, e.name)
                    if (target.canonicalPath.startsWith(canon) && !e.isDirectory) { target.parentFile?.mkdirs(); target.outputStream().use { z.copyTo(it) } }
                    e = z.nextEntry
                }
            }
            val idx = File(work, "index.json"); if (!idx.exists()) return -1
            val a = JSONArray(idx.readText()); var n = 0
            val ready = ArrayList<Doc>()
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val d = Doc(o.getString("id"), o.getString("name"), o.getLong("time"), o.getInt("pages"), o.optString("ocr", ""))
                if (!d.id.matches(Regex("[A-Za-z0-9_-]+"))) return -1
                if (d.pages <= 0 || (0 until d.pages).any { !File(work, "${d.id}/p$it.jpg").isFile }) return -1
                ready.add(d)
            }
            synchronized(store) {
                val merged = store.list()
                data class Replaced(val live: File, val previous: File?)
                val changes = mutableListOf<Replaced>()
                val ids = HashSet<String>()
                try {
                    for (d in ready) {
                        if (!ids.add(d.id)) throw java.io.IOException("duplicate backup document")
                        val token = java.util.UUID.randomUUID().toString()
                        val fresh = File(store.root, ".restore_new_$token")
                        val live = File(store.root, d.id)
                        val old = File(store.root, ".restore_old_$token")
                        try {
                            check(fresh.mkdir())
                            for (i in 0 until d.pages) File(work, "${d.id}/p$i.jpg").copyTo(File(fresh, "p$i.jpg"))
                            val previous = if (live.exists()) {
                                if (!live.renameTo(old)) throw java.io.IOException("restore could not move previous folder")
                                old
                            } else null
                            changes.add(Replaced(live, previous))
                            if (!fresh.renameTo(live)) throw java.io.IOException("restore could not move new folder")
                        } finally { fresh.deleteRecursively() }
                        merged.removeAll { it.id == d.id }; merged.add(d); n++
                    }
                    merged.sortByDescending { it.time }; store.save(merged)
                } catch (e: Exception) {
                    var rollbackOk = true
                    for ((live, previous) in changes.asReversed()) {
                        if (!live.deleteRecursively()) rollbackOk = false
                        if (previous != null && !previous.renameTo(live)) rollbackOk = false
                    }
                    if (!rollbackOk) throw java.io.IOException("restore rollback failed", e)
                    throw e
                }
                changes.forEach { it.previous?.deleteRecursively() }
            }
            n
        } catch (e: Exception) { -1 } finally { work.deleteRecursively() }
    }
}

data class Release(val version: String, val apkUrl: String, val size: Long, val sha256: String, val notes: String)

object Updater {
    private const val API = "https://api.github.com/repos/Bplus-Software/Bplus-Scanner/releases?per_page=10"

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 20000
        c.setRequestProperty("Accept", "application/vnd.github+json"); c.setRequestProperty("User-Agent", "BPlusScanner")
        return try {
            val status = c.responseCode
            if (status == 404) throw java.io.FileNotFoundException("release not found")
            if (status !in 200..299) throw java.io.IOException("GitHub HTTP $status")
            c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }

    fun newer(a: String, b: String): Boolean {
        val x = a.trimStart('v').split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.trimStart('v').split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) { val p = x.getOrElse(i) { 0 }; val q = y.getOrElse(i) { 0 }; if (p != q) return p > q }
        return false
    }

    private fun parse(r: JSONObject): Release? {
        if (r.optBoolean("draft")) return null
        val v = r.getString("tag_name").trimStart('v')
        val assets = r.getJSONArray("assets"); var apk: JSONObject? = null
        for (k in 0 until assets.length()) { val s = assets.getJSONObject(k); if (s.getString("name").endsWith(".apk")) apk = s }
        if (apk == null) return null
        val body = r.optString("body", "")
        val m = Regex("SHA-?256[^0-9a-fA-F]{0,10}([0-9a-fA-F]{64})", RegexOption.IGNORE_CASE).find(body)
        return Release(v, apk.getString("browser_download_url"), apk.optLong("size"), m?.groupValues?.get(1)?.lowercase() ?: "", body.take(300))
    }

    /** True when the last latest() could not reach part of what it needed (network, rate limit); "no newer version" is then not proven. */
    @Volatile var incomplete = false

    /** Returns the newest release (including pre-releases) that has an APK and a SHA-256, or null.
     *  GitHub's release list can lag behind a new release, so the next few version tags are also looked up directly.
     *  A 404 on a tag means "no such version"; any other failure marks the check incomplete. */
    fun latest(cur: String = ""): Release? {
        incomplete = false
        var best: Release? = null
        fun offer(rel: Release?) { if (rel != null && (best == null || newer(rel.version, best!!.version))) best = rel }
        try { val a = JSONArray(get(API)); for (i in 0 until a.length()) offer(parse(a.getJSONObject(i))) } catch (e: Exception) { incomplete = true }
        val base = (best?.version ?: cur).ifEmpty { cur }
        val parts = base.split('.').map { it.toIntOrNull() ?: 0 }
        if (parts.size >= 3) {
            val tags = ArrayList<String>()
            for (n in 1..3) tags.add("${parts[0]}.${parts[1]}.${parts[2] + n}")
            tags.add("${parts[0]}.${parts[1] + 1}.0")
            for (t in tags) try {
                offer(parse(JSONObject(get("https://api.github.com/repos/Bplus-Software/Bplus-Scanner/releases/tags/v$t"))))
            } catch (e: java.io.FileNotFoundException) { } catch (e: Exception) { incomplete = true }
        }
        return best
    }

    fun download(ctx: Context, r: Release, progress: (Int) -> Unit): File? {
        return try {
            val dir = File(ctx.cacheDir, "update"); dir.mkdirs(); dir.listFiles()?.forEach { it.delete() }
            val f = File(dir, "BPlus-Scanner-${r.version}.apk")
            val c = URL(r.apkUrl).openConnection() as HttpURLConnection
            c.connectTimeout = 15000; c.readTimeout = 30000; c.setRequestProperty("User-Agent", "BPlusScanner")
            val total = if (c.contentLengthLong > 0) c.contentLengthLong else r.size
            val md = MessageDigest.getInstance("SHA-256")
            c.inputStream.use { i -> f.outputStream().use { o ->
                val b = ByteArray(65536); var n = 0L; var k: Int
                while (i.read(b).also { k = it } > 0) { o.write(b, 0, k); md.update(b, 0, k); n += k; if (total > 0) progress((n * 100 / total).toInt()) }
            } }
            val hex = md.digest().joinToString("") { "%02x".format(it) }
            if (r.sha256.isEmpty() || hex != r.sha256) { f.delete(); null } else f
        } catch (e: Exception) { null }
    }

    private fun certs(ctx: Context, path: String?): Set<String> {
        val pm = ctx.packageManager
        val info = if (path == null) {
            if (Build.VERSION.SDK_INT >= 28) pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            else @Suppress("DEPRECATION") pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNATURES)
        } else {
            if (Build.VERSION.SDK_INT >= 28) pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNING_CERTIFICATES)
            else @Suppress("DEPRECATION") pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNATURES)
        } ?: return emptySet()
        val sigs = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else @Suppress("DEPRECATION") info.signatures
        return sigs?.map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b) } }?.toSet() ?: emptySet()
    }

    fun sameSigner(ctx: Context, apk: File): Boolean { val a = certs(ctx, apk.absolutePath); return a.isNotEmpty() && a == certs(ctx, null) }

    /** Returns false when the user must first allow installs from this app (settings screen is opened). */
    fun install(ctx: Context, apk: File): Boolean {
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return false
        }
        val uri = FileProvider.getUriForFile(ctx, "com.bplus.scanner.files", apk)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }
}
