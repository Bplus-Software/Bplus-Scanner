package com.bplus.scanner

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class Session(var target: Doc? = null) {
    val pages = mutableListOf<Bitmap>()
    val queue = ArrayDeque<Bitmap>()
    var filter = 1; var shadow = false; var bright = 0f; var contrast = 1f; var cur = 0
    var batch = false
}

class MainActivity : ComponentActivity() {
    lateinit var prefs: Prefs
    lateinit var store: Store
    private val ui = Handler(Looper.getMainLooper())
    private val estimateWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val estimateGeneration = java.util.concurrent.atomic.AtomicInteger()
    private val backStack = ArrayList<() -> Unit>()
    private val thumbnailWorker = java.util.concurrent.Executors.newFixedThreadPool(2)
    private var activeScanBack: (() -> Unit)? = null
    private fun markScanScreen() {
        if (backStack.lastOrNull() != activeScanBack || activeScanBack == null) {
            val marker: () -> Unit = { showLibrary() }
            activeScanBack = marker; backStack.add(marker)
        }
    }
    private var camProvider: ProcessCameraProvider? = null
    @Volatile private var cameraGeneration = 0
    private var camLoop: Runnable? = null
    private var anExec: java.util.concurrent.ExecutorService? = null
    private var pendingPdf: ByteArray? = null
    private var pendingTxt: String? = null
    private var afterPermission: (() -> Unit)? = null
    private var afterImport: ((List<Uri>) -> Unit)? = null

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val action = afterPermission; afterPermission = null
        if (ok) action?.invoke() else toast(L.t("الكاميرا مطلوبة للمسح", "Camera permission is needed to scan"))
    }
    private val pickImages = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { val action = afterImport; afterImport = null; action?.invoke(it) }
    private fun writeUri(u: Uri, b: ByteArray?) {
        val ok = b != null && try { contentResolver.openOutputStream(u, "wt")?.use { it.write(b); it.flush(); true } ?: false } catch (e: Exception) { false }
        toast(if (ok) L.t("تم الحفظ", "Saved") else L.t("تعذّر الحفظ، حاول مرة أخرى", "Could not save, try again"))
    }
    private val savePdf = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { u -> if (u != null) writeUri(u, pendingPdf) }
    private val saveTxt = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { u -> if (u != null) writeUri(u, pendingTxt?.toByteArray()) }
    private var anFails = 0
    private var afterTree: ((Uri) -> Unit)? = null
    private val pickTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u ->
        if (u != null) {
            val action = afterTree; afterTree = null
            try {
                contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                action?.invoke(u)
            } catch (e: SecurityException) { toast(L.t("تعذّر الوصول إلى المجلد", "Could not access the folder")) }
        }
    }
    private val pickZip = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) Sheet.confirm(this, L.t("قد تحلّ النسخة محل المستندات المطابقة في المكتبة. هل تريد الاستعادة؟", "The backup can replace matching documents in your library. Restore it?"), L.t("استعادة", "Restore"), false) {
            val rd = AlertDialog.Builder(this).setMessage(L.t("جاري الاستعادة...", "Restoring...")).setCancelable(false).show().also { rtlD(it) }
            thread {
                val n = Backup.restore(this, store, u)
                ui.post { rd.dismiss(); toast(if (n >= 0) L.t("تمت استعادة $n مستند", "Restored $n documents") else L.t("فشلت الاستعادة", "Restore failed")); if (n >= 0) showLibrary() }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this); store = Store(this)
        applyLook()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (backStack.size > 1) { backStack.removeLast(); stopCamera(); backStack.last().invoke() } else finish() }
        })
        showLibrary()
    }

    override fun onDestroy() {
        stopCamera(); estimateGeneration.incrementAndGet(); estimateWorker.shutdownNow(); thumbnailWorker.shutdownNow()
        super.onDestroy()
    }

    private fun applyLook() {
        L.mode = prefs.lang; L.resolve(this); Th.mode = prefs.theme; Th.resolve(this)
        window.decorView.layoutDirection = if (L.ar) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        window.statusBarColor = Th.bg; window.navigationBarColor = Th.bg
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (Th.dark) 0 else (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or 0x10)
    }

    /** targetSdk 35 draws edge to edge; pad every screen by the system bars so nothing hides under them. */
    override fun setContentView(view: View) {
        val box = FrameLayout(this)
        box.addView(view, FrameLayout.LayoutParams(-1, -1))
        box.setOnApplyWindowInsetsListener { v, ins ->
            @Suppress("DEPRECATION")
            v.setPadding(ins.systemWindowInsetLeft, ins.systemWindowInsetTop, ins.systemWindowInsetRight, ins.systemWindowInsetBottom)
            ins
        }
        super.setContentView(box)
        box.requestApplyInsets()
    }

    private fun rtlD(d: AlertDialog) { d.window?.decorView?.layoutDirection = if (L.ar) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR }
    fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    /** Shows a screen and records how to rebuild it for Back. root=true clears history. */
    private fun go(root: Boolean = false, build: () -> View) {
        stopCamera()
        val rebuild: () -> Unit = { setContentView(build()) }
        if (root) backStack.clear()
        backStack.add(rebuild); rebuild()
    }

    private fun back() { if (backStack.size > 1) { backStack.removeLast(); stopCamera(); backStack.last().invoke() } else showLibrary() }

    // ---------------- Library ----------------
    fun showLibrary() = go(true) { libraryView() }

    private fun libraryView(): View {
        val c = this
        val page = Ui.page(c, "B+ Scanner", null)
        val top = page.getChildAt(0) as LinearLayout
        top.addView(GearButton(c, L.t("الإعدادات", "Settings")) { showSettings() }, Ui.lp(Ui.dp(c, 40), Ui.dp(c, 40), 0f, 0, c))
        val search = EditText(c); search.hint = L.t("بحث في النص والأسماء", "Search names and text")
        search.setTextColor(Th.text); search.setHintTextColor(Th.muted); search.background = Ui.bg(Th.panel, 12, c)
        search.setPadding(Ui.dp(c, 14), Ui.dp(c, 10), Ui.dp(c, 14), Ui.dp(c, 10)); search.isSingleLine = true
        page.addView(search, Ui.lp(-1, -2, 0f, 4, c))
        val scroll = ScrollView(c); val list = Ui.col(c); scroll.addView(list)
        page.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val all = store.list()
        fun fill(q: String) {
            list.removeAllViews()
            val docs = all.filter { q.isBlank() || it.name.contains(q, true) || it.ocr.contains(q, true) }
            if (docs.isEmpty()) list.addView(Ui.tv(c, if (all.isEmpty()) L.t("لا توجد مستندات بعد. اضغط مسح.", "No documents yet. Tap Scan.") else L.t("لا نتائج", "No results"), 15f, Th.muted).apply { setPadding(0, Ui.dp(c, 30), 0, 0); gravity = Gravity.CENTER; textAlignment = View.TEXT_ALIGNMENT_CENTER })
            docs.chunked(2).forEach { pair ->
                val r = Ui.row(c); r.weightSum = 2f
                pair.forEach { d -> r.addView(docCard(d), Ui.lp(0, -2, 1f, 4, c)) }
                if (pair.size == 1) r.addView(View(c), Ui.lp(0, 1, 1f, 4, c))
                list.addView(r)
            }
        }
        fill("")
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) { fill(s.toString()) }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
        })
        val bar = Ui.row(c)
        bar.addView(Ui.btn(c, L.t("استيراد من المعرض", "Import from gallery")) { importGallery(Session()) }, Ui.lp(0, -2, 1f, 3, c))
        bar.addView(Ui.btn(c, L.t("مسح", "Scan"), true) { startScan(Session()) }, Ui.lp(0, -2, 1f, 3, c))
        page.addView(bar)
        return page
    }

    private fun docCard(d: Doc): View {
        val c = this
        val card = Ui.col(c); card.background = Ui.bg(Th.panel, 12, c); card.setPadding(Ui.dp(c, 8), Ui.dp(c, 8), Ui.dp(c, 8), Ui.dp(c, 8))
        val img = ImageView(c); img.scaleType = ImageView.ScaleType.CENTER_CROP; img.setBackgroundColor(0xFFE8E8E0.toInt())
        card.addView(img, LinearLayout.LayoutParams(-1, Ui.dp(c, 150)))
        thumbnailWorker.execute { val b = runCatching { store.load(d, 0, 400) }.getOrNull(); ui.post { if (img.isAttachedToWindow) img.setImageBitmap(b) } }
        card.addView(Ui.tv(c, d.name, 14f, Th.text, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        card.addView(Ui.tv(c, "${d.pages} " + L.t("صفحة", "pages") + " - " + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(d.time)), 11f, Th.muted))
        card.setOnClickListener { showDoc(d) }
        return card
    }

    // ---------------- Scan flow ----------------
    private fun startScan(s: Session) {
        if (s.pages.isEmpty()) s.filter = prefs.filter
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) showCamera(s)
        else { afterPermission = { showCamera(s) }; permLauncher.launch(Manifest.permission.CAMERA) }
    }

    private fun importGallery(s: Session, onCancel: () -> Unit = {}) {
        if (s.pages.isEmpty()) s.filter = prefs.filter
        afterImport = { uris ->
            if (uris.isEmpty()) onCancel() else thread {
                var bad = 0
                uris.forEach { u ->
                    try {
                        val f = File(cacheDir, "imp_${System.nanoTime()}.jpg")
                        contentResolver.openInputStream(u)?.use { i -> f.outputStream().use { o -> i.copyTo(o) } }
                        val bm = Img.decode(f.absolutePath, 3000); f.delete()
                        if (bm != null) s.queue.addLast(bm) else bad++
                    } catch (e: Throwable) { bad++ }
                }
                ui.post {
                    if (isDestroyed || isFinishing) return@post
                    if (bad > 0) toast(L.t("تعذّر فتح $bad من الصور", "$bad image(s) could not be opened"))
                    if (s.queue.isEmpty()) onCancel() else nextCrop(s)
                }
            }
        }
        pickImages.launch("image/*")
    }

    private fun nextCrop(s: Session, fromCamera: Boolean = false) {
        val b = s.queue.removeFirstOrNull()
        if (b == null) { if (s.pages.isEmpty()) showLibrary() else if (fromCamera && s.batch) showCamera(s) else showEdit(s); return }
        showCrop(s, b, fromCamera)
    }

    private fun showCamera(s: Session) {
        stopCamera()
        val token = cameraGeneration
        val c = this
        val root = FrameLayout(c); root.setBackgroundColor(0xFF000000.toInt())
        val pv = PreviewView(c); pv.implementationMode = PreviewView.ImplementationMode.COMPATIBLE; pv.scaleType = PreviewView.ScaleType.FIT_CENTER
        root.addView(pv, FrameLayout.LayoutParams(-1, -1))
        val ov = QuadOverlay(c); root.addView(ov, FrameLayout.LayoutParams(-1, -1))
        val hintTv = Ui.tv(c, "", 15f, 0xFFFFFFFF.toInt(), true); hintTv.gravity = Gravity.CENTER; hintTv.textAlignment = View.TEXT_ALIGNMENT_CENTER
        hintTv.background = Ui.bg(0xCC000000.toInt(), 14, c); hintTv.setPadding(Ui.dp(c, 16), Ui.dp(c, 8), Ui.dp(c, 16), Ui.dp(c, 8)); hintTv.visibility = View.GONE
        val hlp = FrameLayout.LayoutParams(-2, -2); hlp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; hlp.topMargin = Ui.dp(c, 70)
        root.addView(hintTv, hlp)
        val ctl = Ui.col(c); ctl.setPadding(Ui.dp(c, 10), Ui.dp(c, 8), Ui.dp(c, 10), Ui.dp(c, 12)); ctl.setBackgroundColor(0xFF000000.toInt())
        val modes = Ui.row(c)
        var auto = true
        val modeNames = listOf(L.t("مستند", "Document"), L.t("بطاقة هوية", "ID card"), L.t("كتاب", "Book"), L.t("إيصال", "Receipt"))
        val modeViews = mutableListOf<TextView>()
        modeNames.forEachIndexed { i, n ->
            val t = Ui.tv(c, n, 14f, if (i == 0) Th.accent else 0xFFBBBBBB.toInt()); t.gravity = Gravity.CENTER; t.textAlignment = View.TEXT_ALIGNMENT_CENTER; t.setPadding(0, Ui.dp(c, 8), 0, Ui.dp(c, 8))
            t.setOnClickListener { modeViews.forEachIndexed { k, v -> v.setTextColor(if (k == i) Th.accent else 0xFFBBBBBB.toInt()) }; s.filter = if (i == 1) 4 else prefs.filter }
            modeViews.add(t); modes.addView(t, Ui.lp(0, -2, 1f, 0, c))
        }
        ctl.addView(modes)
        val row = Ui.row(c)
        val counter = Ui.tv(c, "", 12f, 0xFFFFFFFF.toInt())
        var torch = false
        var camera: androidx.camera.core.Camera? = null
        val flash = Ui.btn(c, L.t("فلاش", "Flash")) { torch = !torch; camera?.cameraControl?.enableTorch(torch) }
        val gal = Ui.btn(c, L.t("معرض", "Gallery")) { stopCamera(); importGallery(s) { showCamera(s) } }
        val capture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build()
        var busy = false
        fun shoot() {
            if (busy || camera == null || token != cameraGeneration) return; busy = true
            capture.takePicture(ContextCompat.getMainExecutor(c), object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    try {
                        if (token != cameraGeneration) return
                        val deg = image.imageInfo.rotationDegrees
                        var bm = image.toBitmap()
                        if (deg != 0) bm = Img.rotate(bm, deg)
                        bm = Img.fit(bm, 3000)
                        stopCamera(); s.queue.addLast(bm); nextCrop(s, true)
                    } catch (e: Exception) { busy = false; toast(L.t("فشل الالتقاط", "Capture failed")) }
                    finally { image.close() }
                }
                override fun onError(e: ImageCaptureException) { busy = false; toast(L.t("فشل الالتقاط", "Capture failed")) }
            })
        }
        var focusing = false
        fun focusAt(vx: Float, vy: Float, then: (() -> Unit)?) {
            val cam = camera
            if (cam == null || pv.width == 0) { then?.invoke(); return }
            try {
                val pt = pv.meteringPointFactory.createPoint(vx, vy)
                val fut = cam.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(pt, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE).setAutoCancelDuration(3, java.util.concurrent.TimeUnit.SECONDS).build())
                var fired = false
                val fire = { if (!fired) { fired = true; then?.invoke() } }
                fut.addListener({ fire() }, ContextCompat.getMainExecutor(c))
                ui.postDelayed({ fire() }, 1500)
            } catch (e: Throwable) { then?.invoke() }
        }
        pv.setOnTouchListener { v, e -> if (e.action == android.view.MotionEvent.ACTION_UP && !busy) { focusAt(e.x, e.y, null); v.performClick() }; true }
        val shutter = Button(c); shutter.contentDescription = L.t("التقاط صورة", "Take photo"); shutter.background = Ui.bg(0xFFFFFFFF.toInt(), 40, c, Th.accent)
        shutter.setOnClickListener { val q0 = ov.quad; if (q0 != null) focusAt(q0.filterIndexed { i, _ -> i % 2 == 0 }.average().toFloat() * ov.width, q0.filterIndexed { i, _ -> i % 2 == 1 }.average().toFloat() * ov.height) { shoot() } else shoot() }
        row.addView(gal, Ui.lp(0, -2, 1f, 3, c)); row.addView(shutter, Ui.lp(Ui.dp(c, 76), Ui.dp(c, 76), 0f, 3, c)); row.addView(flash, Ui.lp(0, -2, 1f, 3, c))
        ctl.addView(row)
        val row2 = Ui.row(c)
        val autoBtn = Ui.btn(c, L.t("تلقائي", "Auto")) { }
        autoBtn.setOnClickListener { auto = !auto; autoBtn.text = if (auto) L.t("تلقائي", "Auto") else L.t("يدوي", "Manual") }
        val batchBtn = Ui.btn(c, if (s.batch) L.t("دفعة: نعم", "Batch: on") else L.t("دفعة: لا", "Batch: off")) { }
        batchBtn.setOnClickListener { s.batch = !s.batch; batchBtn.text = if (s.batch) L.t("دفعة: نعم", "Batch: on") else L.t("دفعة: لا", "Batch: off") }
        val done = Ui.btn(c, L.t("تم", "Done"), true) { stopCamera(); if (s.pages.isEmpty()) showLibrary() else showEdit(s) }
        row2.addView(autoBtn, Ui.lp(0, -2, 1f, 3, c)); row2.addView(batchBtn, Ui.lp(0, -2, 1f, 3, c)); row2.addView(done, Ui.lp(0, -2, 1f, 3, c))
        ctl.addView(row2)
        ctl.addView(counter)
        val lp = FrameLayout.LayoutParams(-1, -2); lp.gravity = Gravity.BOTTOM; root.addView(ctl, lp)
        // keep the picture above the control bar so the page bottom is never hidden
        ctl.addOnLayoutChangeListener { _, _, t, _, bt, _, _, _, _ ->
            val hgt = bt - t
            for (v in listOf<View>(pv, ov)) { val l = v.layoutParams as FrameLayout.LayoutParams; if (l.bottomMargin != hgt) { l.bottomMargin = hgt; v.layoutParams = l } }
        }
        markScanScreen()
        setContentView(root)
        counter.text = if (s.pages.isEmpty()) "" else L.t("صفحات: ${s.pages.size}", "Pages: ${s.pages.size}")

        val fut = ProcessCameraProvider.getInstance(c)
        fut.addListener({
            if (isDestroyed || isFinishing || token != cameraGeneration) return@addListener
            try {
            val p = fut.get(); camProvider = p
            val prev = Preview.Builder().build(); prev.setSurfaceProvider(pv.surfaceProvider)
            p.unbindAll()
            var steady = 0; val hist = ArrayList<FloatArray>(); var shown: FloatArray? = null; var lastGood = 0L
            anFails = 0; val exec = java.util.concurrent.Executors.newSingleThreadExecutor(); anExec = exec
            val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888).setTargetResolution(android.util.Size(480, 640)).build()
            analysis.setAnalyzer(exec) { img ->
                try {
                    if (token != cameraGeneration || busy) return@setAnalyzer
                    val deg = img.imageInfo.rotationDegrees
                    var bm = img.toBitmap()
                    if (deg != 0) bm = Img.rotate(bm, deg)
                    var q = Img.detectQuad(bm)
                    val vw = pv.width.toFloat(); val vh = pv.height.toFloat()
                    if (q != null && vw > 0 && vh > 0 && Math.abs(bm.width / bm.height.toFloat() - vw / vh) > 0.02f) {
                        val sc = minOf(vw / bm.width, vh / bm.height)
                        val ox = (vw - bm.width * sc) / 2; val oy = (vh - bm.height * sc) / 2
                        val bw = bm.width; val bh = bm.height; val q0 = q
                        q = FloatArray(8) { i -> if (i % 2 == 0) (ox + q0[i] * bw * sc) / vw else (oy + q0[i] * bh * sc) / vh }
                    }
                    var area = 1f
                    if (q != null) { var a2 = 0f; for (i in 0..3) { val j = (i + 1) % 4; a2 += q[i * 2] * q[j * 2 + 1] - q[j * 2] * q[i * 2 + 1] }; area = Math.abs(a2) / 2f }
                    val qq = q; val small = qq != null && area < 0.34f; val tooSmall = qq != null && area < 0.20f
                    ui.post {
                        if (token != cameraGeneration) return@post
                        if (qq != null) {
                            lastGood = android.os.SystemClock.uptimeMillis()
                            hist.add(qq); if (hist.size > 5) hist.removeAt(0)
                            // per-coordinate median of the last detections kills one-frame flips between candidate rectangles
                            val med = FloatArray(8) { i -> hist.map { it[i] }.sorted()[hist.size / 2] }
                            val sh = shown
                            val old = sh
                            if (sh == null) shown = med
                            else {
                                val dmax = (0 until 8).maxOf { Math.abs(med[it] - sh[it]) }
                                shown = if (dmax < 0.02f) sh else if (dmax > 0.08f) med else FloatArray(8) { sh[it] * 0.65f + med[it] * 0.35f }
                            }
                            val o2 = old; val n2 = shown!!
                            if (o2 != null && (0 until 8).maxOf { Math.abs(n2[it] - o2[it]) } < 0.01f) steady++ else steady = 0
                        } else { shown = null; hist.clear(); steady = 0 }
                        ov.quad = shown; ov.invalidate()
                        if (small) { hintTv.text = L.t("قرّب الورقة", "Move closer"); hintTv.visibility = View.VISIBLE } else hintTv.visibility = View.GONE
                        if (auto && steady >= 5 && !busy && !focusing && !tooSmall && shown != null) {
                            steady = 0; focusing = true
                            val sh2 = shown!!
                            focusAt(sh2.filterIndexed { i, _ -> i % 2 == 0 }.average().toFloat() * ov.width, sh2.filterIndexed { i, _ -> i % 2 == 1 }.average().toFloat() * ov.height) {
                                ui.postDelayed({ focusing = false; if (!busy && token == cameraGeneration) shoot() }, 250)
                            }
                        }
                    }
                } catch (e: Throwable) { if (++anFails == 20) ui.post { toast(L.t("الكشف التلقائي لا يعمل، استخدم زر الالتقاط", "Auto detection is not working, use the shutter button")) } } finally { img.close() }
            }
            camera = p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, prev, capture, analysis)
            // Watchdog: never keep a box on screen that is older than 600 ms.
            val r = object : Runnable {
                override fun run() {
                    if (camProvider == null) return
                    if (shown != null && android.os.SystemClock.uptimeMillis() - lastGood > 800) { shown = null; hist.clear(); steady = 0; ov.quad = null; ov.invalidate() }
                    ui.postDelayed(this, 150)
                }
            }
            camLoop = r; ui.postDelayed(r, 800)
            } catch (e: Exception) {
                stopCamera()
                toast(L.t("تعذّر فتح الكاميرا. يمكنك الاستيراد من المعرض.", "Camera unavailable. You can import from Gallery."))
            }
        }, ContextCompat.getMainExecutor(c))
    }

    private fun stopCamera() {
        cameraGeneration++
        camLoop?.let { ui.removeCallbacks(it) }; camLoop = null; anExec?.shutdown(); anExec = null
        try { camProvider?.unbindAll() } catch (e: Exception) { }
        camProvider = null
    }

    private fun showCrop(s: Session, src: Bitmap, fromCamera: Boolean) {
        val c = this
        var bmp = src
        var pts = Img.defaultQuad()
        markScanScreen()
        val page = Ui.page(c, L.t("ضبط الحواف", "Adjust edges"), null)
        val holder = FrameLayout(c)
        var view = CropView(c, bmp, pts)
        holder.addView(view)
        page.addView(holder, LinearLayout.LayoutParams(-1, 0, 1f))
        val hintCrop = Ui.tv(c, L.t("اسحب الزوايا لضبط الحواف", "Drag the corners to fit the page"), 13f, Th.muted)
        page.addView(hintCrop)
        val bar = Ui.row(c)
        fun reload() { holder.removeAllViews(); view = CropView(c, bmp, pts); holder.addView(view) }
        bar.addView(Ui.btn(c, L.t("تدوير", "Rotate")) {
            pts = view.pts; bmp = Img.rotate(bmp, 90)
            pts = floatArrayOf(pts[6], pts[7], pts[0], pts[1], pts[2], pts[3], pts[4], pts[5]).let { o ->
                // rotate 90 cw: (x,y) -> (1-y, x) for every point, reordered so the order stays TL,TR,BR,BL
                floatArrayOf(1 - o[1], o[0], 1 - o[3], o[2], 1 - o[5], o[4], 1 - o[7], o[6])
            }
            reload()
        }, Ui.lp(0, -2, 1f, 3, c))
        bar.addView(Ui.btn(c, L.t("الكل", "Full page")) { pts = Img.defaultQuad().also { it[0] = 0f; it[1] = 0f; it[2] = 1f; it[3] = 0f; it[4] = 1f; it[5] = 1f; it[6] = 0f; it[7] = 1f }; reload() }, Ui.lp(0, -2, 1f, 3, c))
        bar.addView(Ui.btn(c, L.t("تلقائي", "Auto")) {
            val src0 = bmp
            thread { val dq = Img.detectQuad(src0); ui.post {
                if (bmp !== src0) return@post
                if (dq == null) toast(L.t("تعذّر تحديد الورقة", "Could not find the page")) else { pts = dq; reload() }
            } }
        }, Ui.lp(0, -2, 1f, 3, c))
        bar.addView(Ui.btn(c, L.t("إعادة الالتقاط", "Retake")) { if (fromCamera) showCamera(s) else nextCrop(s) }, Ui.lp(0, -2, 1f, 3, c))
        val confirm = Ui.btn(c, L.t("تأكيد", "Confirm"), true) {}
        confirm.setOnClickListener {
            confirm.isEnabled = false
            val q = view.pts.copyOf(); val image = bmp
            thread {
                val warped = runCatching { Img.warp(image, q) }.getOrNull()
                ui.post {
                    if (!page.isAttachedToWindow) return@post
                    confirm.isEnabled = true
                    if (warped == null) toast(L.t("تعذّر قصّ الصفحة. اضبط الحواف وحاول مجددًا.", "Could not crop the page. Adjust the corners and try again."))
                    else { s.pages.add(warped); nextCrop(s, fromCamera) }
                }
            }
        }
        bar.addView(confirm, Ui.lp(0, -2, 1f, 3, c))
        page.addView(bar)
        setContentView(page)
        val first = bmp
        thread {
            val dq = Img.detectQuad(first)
            ui.post {
                if (bmp !== first) return@post
                if (dq == null) { hintCrop.text = L.t("تعذّر تحديد الورقة تلقائيًا، اسحب الزوايا يدويًا", "Could not find the page edges, drag the corners to fit it"); return@post }
                val cur = view.pts; val def = Img.defaultQuad()
                if (cur.indices.all { Math.abs(cur[it] - def[it]) < 0.001f }) { pts = dq; reload() }
            }
        }
    }

    // ---------------- Edit ----------------
    private fun showEdit(s: Session) {
        val c = this
        markScanScreen()
        val page = Ui.page(c, L.t("التحسين والفلاتر", "Enhance"), null)
        val img = EditImageView(c); img.setBackgroundColor(0xFF000000.toInt())
        page.addView(img, LinearLayout.LayoutParams(-1, 0, 1f))
        val info = Ui.tv(c, "", 12f, Th.muted); page.addView(info)
        var preview: Bitmap? = null
        var gen = 0
        fun refresh() {
            val my = ++gen
            val raw = s.pages[s.cur]
            thread {
                val small = Img.fit(raw, 1400)
                val out = Img.render(small, s.filter, s.shadow, s.bright, s.contrast)
                ui.post { if (my == gen) { preview = out; img.setImageBitmap(out); info.text = "${s.cur + 1} / ${s.pages.size}" } }
            }
        }
        // erase: paints white on raw page and the preview
        val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = -1 }
        img.onErase = { nx, ny ->
            val raw = s.pages[s.cur]
            if (!raw.isMutable) s.pages[s.cur] = raw.copy(Bitmap.Config.ARGB_8888, true)
            val r = s.pages[s.cur]
            Canvas(r).drawCircle(nx * r.width, ny * r.height, r.width * 0.025f, whitePaint)
            preview?.let { p -> if (p.isMutable) { Canvas(p).drawCircle(nx * p.width, ny * p.height, p.width * 0.025f, whitePaint); img.invalidate() } }
        }
        img.onEraseEnd = { refresh() }
        val filters = Ui.row(c)
        val fn = listOf(L.t("أصلي", "Original"), L.t("مستند", "Document"), L.t("أبيض وأسود", "B/W"), L.t("رمادي", "Gray"), L.t("ألوان", "Color"))
        val fv = mutableListOf<Button>()
        fun paintFilters() = fv.forEachIndexed { i, b -> b.background = Ui.bg(if (i == s.filter) Th.accent else Th.panel, 10, c); b.setTextColor(if (i == s.filter) -1 else Th.text) }
        fn.forEachIndexed { i, n ->
            val b = Ui.btn(c, n) { s.filter = i; paintFilters(); refresh() }; b.textSize = 11f; b.setPadding(2, 0, 2, 0)
            fv.add(b); filters.addView(b, Ui.lp(0, -2, 1f, 2, c))
        }
        paintFilters(); page.addView(filters)
        fun seek(label: String, max: Int, init: Int, on: (Int) -> Unit): View {
            val r = Ui.row(c); r.addView(Ui.tv(c, label, 13f, Th.muted), LinearLayout.LayoutParams(Ui.dp(c, 70), -2))
            val sb = SeekBar(c); sb.max = max; sb.progress = init
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(p0: SeekBar?, p: Int, u: Boolean) {}
                override fun onStartTrackingTouch(p0: SeekBar?) {}
                override fun onStopTrackingTouch(p0: SeekBar?) { on(sb.progress); refresh() }
            })
            r.addView(sb, LinearLayout.LayoutParams(0, -2, 1f)); return r
        }
        page.addView(seek(L.t("السطوع", "Brightness"), 100, 50) { s.bright = (it - 50) * 1.5f })
        page.addView(seek(L.t("التباين", "Contrast"), 100, 50) { s.contrast = 0.6f + it / 100f * 0.9f })
        val tools = Ui.row(c)
        val shadowBtn = Ui.btn(c, L.t("حذف الظلال", "Shadows")) { s.shadow = !s.shadow; toast(if (s.shadow) L.t("حذف الظلال: تشغيل", "Shadow removal on") else L.t("حذف الظلال: إيقاف", "Shadow removal off")); refresh() }
        val eraseBtn = Ui.btn(c, L.t("مسح علامات", "Erase")) { }
        eraseBtn.setOnClickListener { img.eraseOn = !img.eraseOn; eraseBtn.background = Ui.bg(if (img.eraseOn) Th.accent else Th.panel, 12, c) }
        val signBtn = Ui.btn(c, L.t("توقيع", "Sign")) { signDialog(s) { refresh() } }
        val rot = Ui.btn(c, L.t("تدوير", "Rotate")) { s.pages[s.cur] = Img.rotate(s.pages[s.cur], 90); refresh() }
        val ocrBtn = Ui.btn(c, L.t("استخراج نص", "Text")) { ocrNow(s.pages[s.cur]) }
        listOf(shadowBtn, eraseBtn, signBtn, rot, ocrBtn).forEach { it.textSize = 11f; it.setPadding(2, 0, 2, 0); tools.addView(it, Ui.lp(0, -2, 1f, 2, c)) }
        page.addView(tools)
        val nav = Ui.row(c)
        nav.addView(Ui.btn(c, "<") { if (s.cur > 0) { s.cur--; refresh() } }, Ui.lp(0, -2, 1f, 2, c))
        nav.addView(Ui.btn(c, L.t("حذف الصفحة", "Delete page")) { if (s.pages.size > 1) { s.pages.removeAt(s.cur); s.cur = s.cur.coerceAtMost(s.pages.size - 1); refresh() } else showLibrary() }, Ui.lp(0, -2, 2f, 2, c))
        nav.addView(Ui.btn(c, L.t("صفحة جديدة", "Add page")) { startScan(s) }, Ui.lp(0, -2, 2f, 2, c))
        nav.addView(Ui.btn(c, ">") { if (s.cur < s.pages.size - 1) { s.cur++; refresh() } }, Ui.lp(0, -2, 1f, 2, c))
        page.addView(nav)
        page.addView(Ui.btn(c, L.t("حفظ في المكتبة", "Save to library"), true) { saveSession(s) }, Ui.lp(-1, -2, 0f, 3, c))
        setContentView(page); refresh()
    }

    private fun signDialog(s: Session, done: () -> Unit) {
        val pad = SignPad(this)
        val box = Ui.col(this); box.addView(pad, LinearLayout.LayoutParams(-1, Ui.dp(this, 200)))
        AlertDialog.Builder(this).setTitle(L.t("وقّع هنا", "Sign here")).setView(box)
            .setPositiveButton(L.t("إضافة", "Add")) { _, _ ->
                if (pad.any) {
                    val sig = pad.bitmap(); val raw = s.pages[s.cur]
                    val r = if (raw.isMutable) raw else raw.copy(Bitmap.Config.ARGB_8888, true).also { s.pages[s.cur] = it }
                    val w = r.width * 0.3f; val h = w * sig.height / sig.width
                    Canvas(r).drawBitmap(sig, null, RectF(r.width * 0.65f, r.height - h - r.height * 0.04f, r.width * 0.65f + w, r.height - r.height * 0.04f), Paint(Paint.FILTER_BITMAP_FLAG))
                    done()
                }
            }.setNegativeButton(L.t("إلغاء", "Cancel"), null).create().also { rtlD(it) }.also { it.show() }
    }

    private fun ocrNow(b: Bitmap) {
        val dlg = AlertDialog.Builder(this).setMessage(L.t("جاري استخراج النص...", "Extracting text...")).setCancelable(false).create().also { rtlD(it) }.also { it.show() }
        thread {
            val t = try { Ocr.run(this, b, prefs.useBest) } catch (e: Throwable) { "" }
            ui.post { dlg.dismiss(); showText(t) }
        }
    }

    private fun showText(t: String) {
        val tv = Ui.tv(this, if (t.isBlank()) L.t("لم يُعثر على نص", "No text found") else t, 15f, 0xFF000000.toInt()); tv.setTextIsSelectable(true)
        val sv = ScrollView(this); sv.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), 0); sv.addView(tv)
        AlertDialog.Builder(this).setTitle(L.t("النص المستخرج", "Extracted text")).setView(sv)
            .setPositiveButton(L.t("نسخ", "Copy")) { _, _ ->
                (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText("ocr", t)); toast(L.t("تم النسخ", "Copied"))
            }.setNegativeButton(L.t("إغلاق", "Close"), null).create().also { rtlD(it) }.also { it.show() }
    }

    private fun saveSession(s: Session) {
        val def = L.t("مستند ", "Scan ") + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        Sheet.ask(this, L.t("اسم المستند", "Document name"), def, L.t("حفظ", "Save")) { txt ->
            val name = txt.ifBlank { "Scan" }
            val dlg = AlertDialog.Builder(this).setMessage(L.t("جاري الحفظ...", "Saving...")).setCancelable(false).create().also { rtlD(it) }.also { it.show() }
            thread {
                try {
                    val outs = s.pages.map { Img.render(it, s.filter, s.shadow, s.bright, s.contrast) }
                    val d = s.target?.also { store.appendPages(it, outs) } ?: store.addDoc(name, outs)
                    ui.post { dlg.dismiss(); showLibrary(); showDoc(d) }
                    runOcrFor(d)
                } catch (e: Throwable) {
                    // keep the scanned pages in the session so nothing is lost, and say so
                    ui.post { dlg.dismiss(); toast(L.t("تعذّر الحفظ (الذاكرة أو المساحة ممتلئة). الصفحات ما زالت هنا، حاول مرة أخرى.", "Could not save (memory or storage is full). Your pages are still here, try again.")) }
                }
            }
        }
    }

    private fun runOcrFor(d: Doc) {
        thread {
            try {
                val sb = StringBuilder()
                for (i in 0 until d.pages) { store.load(d, i, 2200)?.let { sb.append(Ocr.run(this, it, prefs.useBest)).append("\n") } }
                d.ocr = sb.toString().trim(); store.setOcr(d.id, d.ocr)
            } catch (e: Throwable) { }   // background indexing only: failing leaves the text empty, and Text/Export say so when asked
        }
    }

    // ---------------- Document ----------------
    fun showDoc(d0: Doc) = go {
        val d = store.list().firstOrNull { it.id == d0.id } ?: d0
        docView(d)
    }

    private fun documentAction(action: () -> Unit) {
        try { action() } catch (e: Exception) { toast(L.t("تعذّر تعديل المستند", "Could not change the document")) }
    }

    private fun docView(d: Doc): View {
        val c = this
        val page = Ui.page(c, d.name, { showLibrary() })
        val scroll = ScrollView(c); val list = Ui.col(c); scroll.addView(list)
        page.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        for (i in 0 until d.pages) {
            val r = Ui.row(c); r.background = Ui.bg(Th.panel, 12, c); r.setPadding(Ui.dp(c, 8), Ui.dp(c, 8), Ui.dp(c, 8), Ui.dp(c, 8))
            val im = ImageView(c); im.scaleType = ImageView.ScaleType.CENTER_CROP; im.setBackgroundColor(0xFFE8E8E0.toInt())
            r.addView(im, LinearLayout.LayoutParams(Ui.dp(c, 70), Ui.dp(c, 95)))
            thumbnailWorker.execute { val b = runCatching { store.load(d, i, 300) }.getOrNull(); ui.post { if (im.isAttachedToWindow) im.setImageBitmap(b) } }
            im.setOnClickListener {
                thread { val b = store.load(d, i, 1600); ui.post {
                    val v = ImageView(c); v.setImageBitmap(b)
                    AlertDialog.Builder(c).setView(v).setPositiveButton(L.t("إغلاق", "Close"), null).create().also { rtlD(it) }.also { it.show() } } }
            }
            r.addView(Ui.tv(c, L.t("صفحة ", "Page ") + (i + 1), 15f).apply { setPadding(Ui.dp(c, 10), 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
            r.addView(Ui.btn(c, "\u2191") { documentAction { store.swapPages(d, i, i - 1); backStack.removeLast(); showDoc(d) } }.apply { minimumWidth = 0; minWidth = 0; isEnabled = i > 0; contentDescription = L.t("نقل الصفحة لأعلى", "Move page up") })
            r.addView(Ui.btn(c, "\u2193") { documentAction { store.swapPages(d, i, i + 1); backStack.removeLast(); showDoc(d) } }.apply { minimumWidth = 0; minWidth = 0; isEnabled = i + 1 < d.pages; contentDescription = L.t("نقل الصفحة لأسفل", "Move page down") })
            r.addView(Ui.btn(c, "\u00D7") { Sheet.confirm(c, L.t("حذف هذه الصفحة؟", "Delete this page?"), L.t("حذف", "Delete"), true) { documentAction { store.deletePage(d, i); backStack.removeLast(); if (d.pages == 0) showLibrary() else showDoc(d) } } }.apply { minimumWidth = 0; minWidth = 0; contentDescription = L.t("حذف الصفحة", "Delete page") })
            list.addView(r, Ui.lp(-1, -2, 0f, 3, c))
        }
        val b1 = Ui.row(c)
        b1.addView(Ui.btn(c, L.t("تصدير", "Export"), true) { exportDialog(d) }, Ui.lp(0, Ui.dp(c, 52), 2f, 2, c))
        b1.addView(Ui.btn(c, L.t("إضافة صفحات", "Add pages")) { startScan(Session(d)) }, Ui.lp(0, Ui.dp(c, 52), 1.3f, 2, c))
        b1.addView(Ui.btn(c, "\u22EF") {
            Sheet.menu(c, null, listOf(
                Triple(L.t("النص", "Text"), Th.text) { docText(d) },
                Triple(L.t("دمج مع مستند", "Merge"), Th.text) { mergeDialog(d) },
                Triple(L.t("إعادة تسمية", "Rename"), Th.text) {
                    Sheet.ask(c, L.t("إعادة تسمية", "Rename"), d.name, L.t("حفظ", "Save")) { t -> documentAction { store.update(d.copy(name = t.ifBlank { d.name })); backStack.removeLast(); showDoc(d) } }
                },
                Triple(L.t("حذف", "Delete"), 0xFFFF8A8A.toInt()) {
                    Sheet.confirm(c, L.t("حذف هذا المستند؟", "Delete this document?"), L.t("حذف", "Delete"), true) { documentAction { store.delete(d); showLibrary() } }
                }
            ))
        }, Ui.lp(Ui.dp(c, 56), Ui.dp(c, 52), 0f, 2, c))
        page.addView(b1)
        return page
    }

    private fun docText(d: Doc) {
        if (d.ocr.isNotBlank()) { showText(d.ocr); return }
        val dlg = AlertDialog.Builder(this).setMessage(L.t("جاري استخراج النص...", "Extracting text...")).setCancelable(false).create().also { rtlD(it) }.also { it.show() }
        thread {
            val sb = StringBuilder(); var failed = false
            try { for (i in 0 until d.pages) store.load(d, i, 2200)?.let { sb.append(Ocr.run(this, it, prefs.useBest)).append("\n") } } catch (e: Throwable) { failed = true }
            val t = sb.toString().trim()
            if (!failed) { d.ocr = t; store.setOcr(d.id, t) }
            ui.post { dlg.dismiss(); if (failed) toast(L.t("تعذّر التعرف على النص", "Text recognition failed")) else if (t.isBlank()) toast(L.t("لم أجد نصًا في الصفحات", "No text found on the pages")) else showText(t) }
        }
    }

    private fun mergeDialog(d: Doc) {
        val others = store.list().filter { it.id != d.id }
        if (others.isEmpty()) { toast(L.t("لا يوجد مستند آخر للدمج", "No other document to merge")); return }
        Sheet.menu(this, L.t("دمج مستند في هذا المستند", "Merge a document into this one"),
            others.map { o -> Triple(o.name, Th.text) {
                Sheet.confirm(this, L.t("دمج «${o.name}» وحذفه كمستند منفصل؟", "Merge ‘${o.name}’ and remove the separate document?"), L.t("دمج", "Merge"), false) {
                    val dlg = AlertDialog.Builder(this).setMessage(L.t("جاري الدمج...", "Merging...")).setCancelable(false).show().also { rtlD(it) }
                    thread {
                        val ok = runCatching { store.merge(d, o) }.isSuccess
                        ui.post {
                            dlg.dismiss()
                            if (ok) { backStack.removeLast(); showDoc(d); runOcrFor(d) }
                            else toast(L.t("تعذّر دمج المستندين", "Could not merge the documents"))
                        }
                    }
                }
            } })
    }

    // ---------------- Export ----------------
    private fun requirePage(d: Doc, i: Int, side: Int): Bitmap =
        store.load(d, i, side) ?: throw java.io.IOException("Unreadable page ${i + 1}")

    private fun pageBytes(d: Doc, i: Int, level: Int): ByteArray {
        if (level == 2) return store.pageFile(d.id, i).readBytes().also {
            require(Export.dims(it).all { side -> side > 0 }) { "Unreadable page ${i + 1}" }
        }
        val b = requirePage(d, i, 2400)
        return Export.levelBytes(b, level)
    }

    private fun exportBytes(d: Doc, level: Int, targetMb: Double): List<ByteArray> {
        if (targetMb > 0) {
            return Export.targetBytes({ side, quality ->
                (0 until d.pages).map { i ->
                    val b = requirePage(d, i, side)
                    val fit = Img.fit(b, side)
                    try { Img.jpeg(fit, quality) } finally { if (fit !== b) fit.recycle(); b.recycle() }
                }
            }, (targetMb * 1_048_576).toLong())
        }
        return (0 until d.pages).map { pageBytes(d, it, level) }
    }

    private fun mb(n: Long) = String.format(Locale.US, "%.2f", n / 1048576.0)

    private fun exportDialog(d: Doc) {
        val c = this
        var level = prefs.level; var fmt = 0
        val box = Ui.col(c)
        val target = Sheet.input(c, "", L.t("حجم مستهدف بالميجا (اختياري)", "Target size in MB (optional)")); target.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        target.visibility = View.GONE
        val est = Ui.tv(c, "", 13f, Th.muted); est.setPadding(0, Ui.dp(c, 12), 0, 0)
        fun estimate() {
            val my = estimateGeneration.incrementAndGet()
            if (fmt == 2) { est.text = ""; return }
            val tm = if (target.visibility == View.VISIBLE) target.text.toString().toDoubleOrNull() ?: 0.0 else 0.0
            val currentLevel = level
            est.text = L.t("جاري حساب الحجم...", "Estimating size...")
            estimateWorker.execute {
                if (my != estimateGeneration.get()) return@execute
                var estFailed = false
                val bytes = try { exportBytes(d, currentLevel, tm) } catch (e: Throwable) { estFailed = true; emptyList() }
                val orig = (0 until d.pages).sumOf { store.pageFile(d.id, it).length() }
                val now = bytes.sumOf { it.size.toLong() }
                ui.post { if (my == estimateGeneration.get()) est.text = when {
                    estFailed -> L.t("تعذّر حساب الحجم", "Could not estimate the size")
                    tm > 0 && now > tm * 1_048_576 -> L.t("أفضل حجم متاح: ${mb(now)} ميجا، أكبر من المطلوب", "Smallest available: ${mb(now)} MB, above target")
                    else -> L.t("الحجم المتوقع: ${mb(now)} ميجا (الأصلي ${mb(orig)})", "Estimated: ${mb(now)} MB (original ${mb(orig)})")
                } }
            }
        }
        target.setOnEditorActionListener { _, _, _ -> estimate(); false }
        target.setOnFocusChangeListener { _, f -> if (!f) estimate() }
        estimate()
        fun doExport(share: Boolean) {
            val tm = if (target.visibility == View.VISIBLE) target.text.toString().toDoubleOrNull() ?: 0.0 else 0.0
            val prog = AlertDialog.Builder(c).setMessage(L.t("جاري التجهيز...", "Preparing...")).setCancelable(false).create().also { rtlD(it) }.also { it.show() }
            thread {
                try {
                    val root = File(cacheDir, "exports").apply { mkdirs() }
                    val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
                    root.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
                    val dir = File(root, java.util.UUID.randomUUID().toString()).apply { check(mkdir()) }
                    val safe = d.name.replace(Regex("[^\\p{L}\\p{N} _-]"), "_")
                    if (fmt == 0) {
                        val out = ByteArrayOutputStream(); Export.writePdf(out, exportBytes(d, level, tm), prefs.pageSize)
                        val bytes = out.toByteArray()
                        val file = if (share) File(dir, "$safe.pdf").apply { writeBytes(bytes) } else null
                        ui.post { prog.dismiss(); if (file != null) shareFiles(listOf(file), "application/pdf") else { pendingPdf = bytes; savePdf.launch("$safe.pdf") } }
                    } else if (fmt == 1) {
                        val bs = exportBytes(d, level, tm)
                        val files = bs.mapIndexed { i, b -> File(dir, "$safe-${i + 1}.jpg").also { it.writeBytes(b) } }
                        ui.post { prog.dismiss(); shareFiles(files, "image/jpeg") }
                    } else {
                        var t = d.ocr
                        if (t.isBlank()) { val sb = StringBuilder(); for (i in 0 until d.pages) store.load(d, i, 2200)?.let { sb.append(Ocr.run(c, it, prefs.useBest)).append("\n") }; t = sb.toString().trim(); d.ocr = t; store.setOcr(d.id, t) }
                        if (t.isBlank()) { ui.post { prog.dismiss(); toast(L.t("لم أجد نصًا في الصفحات", "No text found on the pages")) }; return@thread }
                        val file = if (share) File(dir, "$safe.txt").apply { writeText(t) } else null
                        ui.post { prog.dismiss(); if (file != null) shareFiles(listOf(file), "text/plain") else { pendingTxt = t; saveTxt.launch("$safe.txt") } }
                    }
                } catch (e: Throwable) { ui.post { prog.dismiss(); toast(L.t("فشل التصدير", "Export failed")) } }
            }
        }
        var dlg: android.app.Dialog? = null
        box.addView(Sheet.label(c, L.t("الصيغة", "Format")))
        box.addView(Sheet.chips(c, listOf("PDF", L.t("صور", "Images"), L.t("نص", "Text")), fmt) { fmt = it; estimate() })
        box.addView(Sheet.label(c, L.t("الجودة", "Quality")))
        box.addView(Sheet.chips(c, listOf(L.t("صغير", "Small"), L.t("متوسط", "Medium"), L.t("أصلي", "Original")), level) { level = it; prefs.level = it; estimate() })
        box.addView(est)
        box.addView(target, Ui.lp(-1, -2, 0f, 0, c).also { it.topMargin = Ui.dp(c, 8) })
        box.addView(Sheet.primary(c, L.t("مشاركة", "Share")) { dlg?.dismiss(); doExport(true) }, Ui.lp(-1, -2, 0f, 0, c).also { it.topMargin = Ui.dp(c, 16) })
        box.addView(Sheet.quiet(c, L.t("حفظ في الجهاز", "Save to device")) {
            if (fmt == 1) toast(L.t("الصور تُصدّر بالمشاركة فقط", "Images export through Share only")) else { dlg?.dismiss(); doExport(false) }
        })
        box.addView(Sheet.quiet(c, L.t("حجم مخصص", "Custom size"), Th.muted) { target.visibility = if (target.visibility == View.GONE) View.VISIBLE else View.GONE; estimate() })
        dlg = Sheet.show(c, L.t("تصدير", "Export"), box) { estimateGeneration.incrementAndGet() }
    }

    private fun shareFiles(files: List<File>, mime: String) {
        val uris = ArrayList(files.map { FileProvider.getUriForFile(this, "com.bplus.scanner.files", it) })
        val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        i.type = mime; i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(Intent.createChooser(i, L.t("مشاركة", "Share"))) }
        catch (e: Exception) { toast(L.t("تعذّرت المشاركة", "Could not share")) }
    }

    // ---------------- Settings ----------------
    fun showSettings() = go { settingsView() }

    private fun choice(title: String, items: List<String>, cur: Int, onPick: (Int) -> Unit) {
        Sheet.menu(this, title, items.mapIndexed { i, n -> Triple((if (i == cur) "\u2713  " else "") + n, if (i == cur) Th.accent else Th.text) { onPick(i) } })
    }

    private fun settingsView(): View {
        val c = this
        val page = Ui.page(c, L.t("الإعدادات", "Settings"), { back() })
        val sv = ScrollView(c); val l = Ui.col(c); sv.addView(l); page.addView(sv, LinearLayout.LayoutParams(-1, 0, 1f))
        fun relook() { applyLook(); backStack.removeLast(); showSettings() }
        l.addView(Ui.panelRow(c, L.t("اللغة", "Language"), listOf(L.t("لغة الجهاز", "Device language"), "العربية", "English")[prefs.lang], {
            choice(L.t("اللغة", "Language"), listOf(L.t("لغة الجهاز", "Device language"), "العربية", "English"), prefs.lang) { prefs.lang = it; relook() }
        }))
        l.addView(Ui.panelRow(c, L.t("المظهر", "Theme"), listOf(L.t("مظهر الجهاز", "Device"), L.t("فاتح", "Light"), L.t("داكن", "Dark"))[prefs.theme], {
            choice(L.t("المظهر", "Theme"), listOf(L.t("مظهر الجهاز", "Device"), L.t("فاتح", "Light"), L.t("داكن", "Dark")), prefs.theme) { prefs.theme = it; relook() }
        }))
        val folder = if (prefs.backupUri.isBlank()) L.t("لم يتم اختيار مجلد", "No folder chosen") else Uri.parse(prefs.backupUri).lastPathSegment ?: ""
        l.addView(Ui.panelRow(c, L.t("مجلد النسخ الاحتياطي", "Backup folder"), folder + L.t("  (اختر مجلدا، مثلا داخل درايف)", "  (pick a folder, e.g. inside Drive)"), {
            afterTree = { u -> prefs.backupUri = u.toString(); relook() }; pickTree.launch(null)
        }))
        l.addView(Ui.panelRow(c, L.t("نسخ احتياطي الآن", "Back up now"), L.t("يدوي: انسخ قبل حذف التطبيق", "Manual: back up before uninstalling"), {
            if (prefs.backupUri.isBlank()) toast(L.t("اختر مجلد النسخ الاحتياطي أولا", "Choose a backup folder first"))
            else { toast(L.t("جاري النسخ...", "Backing up...")); thread { val ok = Backup.backupTo(this, store, Uri.parse(prefs.backupUri)); ui.post { toast(if (ok) L.t("تم النسخ الاحتياطي", "Backup done") else L.t("فشل النسخ الاحتياطي", "Backup failed")) } } }
        }))
        l.addView(Ui.panelRow(c, L.t("استعادة من نسخة احتياطية", "Restore from backup"), "", { pickZip.launch(arrayOf("application/zip", "application/octet-stream")) }))
        l.addView(Ui.panelRow(c, L.t("التحديث", "Update"), L.t("التحقق من تحديث جديد", "Check for a new version"), { checkUpdate() }))
        l.addView(Ui.panelRow(c, L.t("حول", "About"), L.t("الإصدار والمطور", "Version and developer"), { showAbout() }))
        // advanced
        val adv = Ui.col(c); adv.visibility = View.GONE
        val toggle = Ui.panelRow(c, L.t("متقدم", "Advanced"), L.t("اضغط للإظهار", "Tap to show"), { adv.visibility = if (adv.visibility == View.GONE) View.VISIBLE else View.GONE })
        l.addView(toggle); l.addView(adv)
        val ocrState = if (Ocr.bestInstalled(c)) L.t("النموذج الأدق منزّل", "Best model installed") else L.t("مضمّن: النموذج السريع", "Bundled: fast model")
        adv.addView(Ui.panelRow(c, L.t("التعرف على النص العربي", "Arabic text recognition"), ocrState, null))
        adv.addView(Ui.panelRow(c, L.t("نموذج أدق للعربي", "More accurate Arabic model"),
            if (Ocr.bestInstalled(c)) (if (prefs.useBest) L.t("مفعّل - اضغط للإيقاف", "On - tap to turn off") else L.t("غير مفعّل - اضغط للتفعيل", "Off - tap to turn on")) else L.t("تنزيل (حوالي 13 ميجا)", "Download (about 13 MB)"), {
            if (Ocr.bestInstalled(c)) { prefs.useBest = !prefs.useBest; relook() }
            else {
                val dlg = AlertDialog.Builder(c).setMessage(L.t("جاري التنزيل 0%", "Downloading 0%")).setCancelable(false).create().also { rtlD(it) }.also { it.show() }
                thread {
                    val ok = Ocr.downloadBest(c) { p -> ui.post { dlg.setMessage(L.t("جاري التنزيل $p%", "Downloading $p%")) } }
                    ui.post { dlg.dismiss(); if (ok) { prefs.useBest = true; toast(L.t("تم التنزيل", "Downloaded")); relook() } else toast(L.t("فشل التنزيل", "Download failed")) }
                }
            }
        }))
        val lv = listOf(L.t("صغير", "Small"), L.t("متوسط", "Balanced"), L.t("أصلي", "Original"))
        adv.addView(Ui.panelRow(c, L.t("الضغط الافتراضي", "Default compression"), lv[prefs.level], { choice(L.t("الضغط الافتراضي", "Default compression"), lv, prefs.level) { prefs.level = it; relook() } }))
        val ps = listOf(L.t("ورقة قياسية", "Standard page (A4)"), L.t("حسب الصورة", "Fit to image"))
        adv.addView(Ui.panelRow(c, L.t("حجم صفحة الملف", "PDF page size"), ps[prefs.pageSize], { choice(L.t("حجم الصفحة", "Page size"), ps, prefs.pageSize) { prefs.pageSize = it; relook() } }))
        val fl = listOf(L.t("أصلي", "Original"), L.t("مستند", "Document"), L.t("أبيض وأسود", "B/W"), L.t("رمادي", "Gray"), L.t("ألوان", "Color"))
        adv.addView(Ui.panelRow(c, L.t("الفلتر الافتراضي", "Default filter"), fl[prefs.filter], { choice(L.t("الفلتر الافتراضي", "Default filter"), fl, prefs.filter) { prefs.filter = it; relook() } }))
        return page
    }

    private fun checkUpdate() {
        val dlg = AlertDialog.Builder(this).setMessage(L.t("جاري التحقق...", "Checking...")).setCancelable(false).create().also { rtlD(it) }.also { it.show() }
        thread {
            val cur = packageManager.getPackageInfo(packageName, 0).versionName ?: "0"
            val r = try { Updater.latest(cur) } catch (e: Exception) { null }
            ui.post {
                dlg.dismiss()
                if (r == null) { toast(L.t("تعذر التحقق من التحديث", "Could not check for updates")); return@post }
                if (!Updater.newer(r.version, cur) && Updater.incomplete) { toast(L.t("تعذّر إكمال التحقق من التحديث، حاول لاحقًا", "Could not finish checking for updates, try again later")); return@post }
                if (!Updater.newer(r.version, cur)) { toast(L.t("أنت على آخر إصدار ($cur)", "You are on the latest version ($cur)")); return@post }
                if (r.sha256.isEmpty()) { toast(L.t("هذا الإصدار بدون بصمة تحقق، لن يتم تثبيته", "This release has no checksum, it will not be installed")); return@post }
                val body = Ui.col(this)
                body.addView(Ui.tv(this, "$cur  >  ${r.version}", 22f, Th.text, true).apply { setPadding(0, Ui.dp(this@MainActivity, 4), 0, Ui.dp(this@MainActivity, 4)) })
                body.addView(Ui.tv(this, "${mb(r.size)} ${L.t("ميجا", "MB")}", 14f, Th.muted))
                body.addView(Ui.tv(this, L.t("بياناتك ومكتبتك تبقى كما هي.", "Your library and data stay."), 14f, Th.muted).apply { setPadding(0, Ui.dp(this@MainActivity, 6), 0, Ui.dp(this@MainActivity, 18)) })
                var sh: android.app.Dialog? = null
                body.addView(Sheet.primary(this, L.t("تنزيل وتثبيت", "Download and install")) { sh?.dismiss(); doUpdate(r) })
                body.addView(Sheet.quiet(this, L.t("لاحقًا", "Later"), Th.muted) { sh?.dismiss() })
                sh = Sheet.show(this, L.t("تحديث جديد متاح", "Update available"), body)
            }
        }
    }

    private fun doUpdate(r: Release) {
        val body = Ui.col(this)
        val pct = Ui.tv(this, "0%", 22f, Th.text, true)
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal); bar.max = 100
        bar.progressTintList = android.content.res.ColorStateList.valueOf(Th.accent)
        body.addView(pct); body.addView(bar, Ui.lp(-1, -2, 0f, 0, this).also { it.topMargin = Ui.dp(this, 10); it.bottomMargin = Ui.dp(this, 10) })
        val dlg = Sheet.show(this, L.t("جاري التنزيل", "Downloading"), body); dlg.setCancelable(false)
        thread {
            val f = Updater.download(this, r) { p -> ui.post { pct.text = "$p%"; bar.progress = p } }
            ui.post {
                dlg.dismiss()
                when {
                    f == null -> toast(L.t("فشل التنزيل أو التحقق من البصمة", "Download or checksum check failed"))
                    !Updater.sameSigner(this, f) -> { f.delete(); toast(L.t("توقيع الملف لا يطابق التطبيق، تم الإلغاء", "Signature does not match this app, cancelled")) }
                    else -> try { if (!Updater.install(this, f)) toast(L.t("اسمح بالتثبيت من هذا التطبيق ثم أعد المحاولة", "Allow installs from this app, then try again")) } catch (e: Exception) { toast(L.t("تعذّر بدء التثبيت", "Could not start the install")) }
                }
            }
        }
    }

    // ---------------- About ----------------
    private fun link(u: String) { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) } catch (e: Exception) { } }

    private fun showAbout() = go {
        val c = this
        val ver = packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        val page = Ui.page(c, L.t("حول", "About"), { back() })
        val sv = ScrollView(c); val l = Ui.col(c); sv.addView(l); page.addView(sv, LinearLayout.LayoutParams(-1, 0, 1f))
        val ic = ImageView(c); ic.setImageResource(R.mipmap.ic_launcher); l.addView(ic, LinearLayout.LayoutParams(Ui.dp(c, 84), Ui.dp(c, 84)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = Ui.dp(c, 10) })
        l.addView(Ui.tv(c, "B+ Scanner", 20f, Th.text, true).apply { gravity = Gravity.CENTER; textAlignment = View.TEXT_ALIGNMENT_CENTER })
        l.addView(Ui.tv(c, L.t("الإصدار $ver", "Version $ver"), 13f, Th.muted).apply { textAlignment = View.TEXT_ALIGNMENT_CENTER })
        l.addView(Ui.btn(c, L.t("التحقق من تحديث", "Check for update"), true) { checkUpdate() }, Ui.lp(-1, -2, 0f, 6, c))
        val dev = Ui.col(c); dev.background = Ui.bg(Th.panel, 12, c); dev.setPadding(Ui.dp(c, 16), Ui.dp(c, 14), Ui.dp(c, 16), Ui.dp(c, 14))
        dev.addView(Ui.tv(c, L.t("المطور", "Developer"), 13f, Th.muted))
        dev.addView(Ui.tv(c, L.t("باسم حلمي (أبو عمر)", "Basem Helmy (Abu Omar)"), 18f, Th.text, true).apply { setPadding(0, Ui.dp(c, 4), 0, Ui.dp(c, 2)) })
        dev.addView(Ui.tv(c, "Bplus Software", 14f))
        dev.addView(Ui.tv(c, "basem.sadoun@gmail.com", 14f, Th.muted).apply { setPadding(0, Ui.dp(c, 2), 0, 0); textDirection = View.TEXT_DIRECTION_LTR })
        l.addView(dev, Ui.lp(-1, -2, 0f, 4, c).also { it.topMargin = Ui.dp(c, 14); it.bottomMargin = Ui.dp(c, 10) })
        val contacts = Ui.row(c)
        listOf(L.t("البريد", "Email") to "mailto:basem.sadoun@gmail.com", L.t("فيسبوك", "Facebook") to "https://www.facebook.com/share/1Dc1WUNHUF/",
            L.t("يوتيوب", "YouTube") to "https://youtube.com/@basem.sadoun", L.t("جيت هب", "GitHub") to "https://github.com/Bplus-Software").forEach { (n, u) ->
            contacts.addView(Ui.btn(c, n) { link(u) }.apply { textSize = 13f; setPadding(Ui.dp(c, 4), 0, Ui.dp(c, 4), 0) }, Ui.lp(0, -2, 1f, 4, c))
        }
        l.addView(contacts)
        l.addView(Ui.tv(c, L.t("الرجاء الدعاء لوالدي (حلمي سعدون) بالرحمة والمغفرة.", "Please pray for mercy and forgiveness for my late father (Helmi Saadoun)."), 14f, Th.muted).apply { textAlignment = View.TEXT_ALIGNMENT_CENTER; setPadding(Ui.dp(c, 12), Ui.dp(c, 16), Ui.dp(c, 12), Ui.dp(c, 16)); background = Ui.bg(Th.panel, 12, c); layoutParams = Ui.lp(-1, -2, 0f, 4, c).also { it.topMargin = Ui.dp(c, 14) } })
        page
    }
}
