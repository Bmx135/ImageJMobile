package com.example.imagejmobile

import android.content.ActivityNotFoundException
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import com.example.imagejmobile.ImageCanvasView.Mode
import java.io.File
import kotlin.math.max

class SliderRow(val view: View, val bar: SeekBar)

class MainActivity : AppCompatActivity(), ImageCanvasView.Listener {

    private lateinit var canvas: ImageCanvasView
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var btnDone: Button

    private var bmp: Bitmap? = null
    private val undo = ArrayDeque<Bitmap>()
    private val redo = ArrayDeque<Bitmap>()
    private val results = mutableListOf<List<String>>()

    private var cameraUri: Uri? = null
    private var saveWithOverlay = false

    // ------------------------------------------------------------ launchers

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) loadUri(uri)
    }
    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val u = cameraUri
        if (ok && u != null) loadUri(u)
    }
    private val savePng = registerForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        if (uri != null) writeImage(uri)
    }
    private val saveCsv = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) writeCsv(uri)
    }

    // ------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        canvas = findViewById(R.id.canvas)
        status = findViewById(R.id.status)
        progress = findViewById(R.id.progress)
        btnDone = findViewById(R.id.btnDone)
        canvas.listener = this

        findViewById<Button>(R.id.btnFile).setOnClickListener { showMenu(it, fileMenu()) }
        findViewById<Button>(R.id.btnEdit).setOnClickListener { showMenu(it, editMenu()) }
        findViewById<Button>(R.id.btnFilters).setOnClickListener { showMenu(it, filterMenu()) }
        findViewById<Button>(R.id.btnAnalyze).setOnClickListener { showMenu(it, analyzeMenu()) }
        findViewById<Button>(R.id.btnTools).setOnClickListener { showMenu(it, toolsMenu()) }
        findViewById<Button>(R.id.btnUndo).setOnClickListener { doUndo() }
        findViewById<Button>(R.id.btnRedo).setOnClickListener { doRedo() }
        btnDone.setOnClickListener { canvas.finishAction() }

        status.text = "افتح صورة من قائمة «ملف»"
    }

    // ------------------------------------------------------------ helpers

    private fun toast(s: String) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun img(): Bitmap? {
        if (bmp == null) toast("افتح صورة أولًا")
        return bmp
    }

    private fun mi(title: String, f: () -> Unit): Pair<String, () -> Unit> = Pair(title, f)

    private fun showMenu(anchor: View, items: List<Pair<String, () -> Unit>>) {
        val pm = PopupMenu(this, anchor)
        for ((i, it) in items.withIndex()) pm.menu.add(0, i, i, it.first)
        pm.setOnMenuItemClickListener { item ->
            items[item.itemId].second()
            true
        }
        pm.show()
    }

    private fun vbox(): LinearLayout {
        val l = LinearLayout(this)
        l.orientation = LinearLayout.VERTICAL
        l.setPadding(dp(16), dp(8), dp(16), dp(8))
        return l
    }

    private fun sliderRow(label: String, min: Int, max: Int, init: Int, onChange: (Int) -> Unit): SliderRow {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(0, dp(6), 0, dp(6))
        val tv = TextView(this)
        tv.text = label + ": " + init
        val sb = SeekBar(this)
        sb.max = max - min
        sb.progress = init - min
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                val v = p + min
                tv.text = label + ": " + v
                onChange(v)
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        col.addView(tv)
        col.addView(sb)
        return SliderRow(col, sb)
    }

    private fun numEdit(hintText: String, initial: String = ""): EditText {
        val e = EditText(this)
        e.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        e.hint = hintText
        e.setText(initial)
        return e
    }

    /** يحوّل الأرقام العربية إلى لاتينية ثم يقرأ الرقم. */
    private fun parseNum(s: String): Double? {
        val sb = StringBuilder()
        for (ch in s.trim()) {
            when (ch) {
                in '٠'..'٩' -> sb.append('0' + (ch - '٠'))
                '٫', '،', ',' -> sb.append('.')
                else -> sb.append(ch)
            }
        }
        return sb.toString().toDoubleOrNull()
    }

    /** نافذة في أسفل الشاشة بدون تعتيم لتبقى المعاينة الحيّة مرئية. */
    private fun showFloating(b: AlertDialog.Builder) {
        val d = b.create()
        d.setCanceledOnTouchOutside(false)
        d.setOnDismissListener { canvas.previewFilter = null }
        d.show()
        d.window?.let { w ->
            w.setGravity(Gravity.BOTTOM)
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        }
    }

    private fun runAsync(work: () -> Bitmap, clearOverlays: Boolean = false) {
        progress.visibility = View.VISIBLE
        Thread {
            try {
                val r = work()
                runOnUiThread {
                    progress.visibility = View.GONE
                    commit(r, clearOverlays)
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    progress.visibility = View.GONE
                    toast("خطأ: " + t.message)
                }
            }
        }.start()
    }

    private fun commit(nb: Bitmap, clearOverlays: Boolean) {
        bmp?.let {
            undo.addLast(it)
            if (undo.size > 6) undo.removeFirst()
        }
        redo.clear()
        bmp = nb
        canvas.particles = emptyList()
        if (clearOverlays) {
            canvas.measurements.clear()
            canvas.notes.clear()
        }
        canvas.setImage(nb, false)
        status.text = nb.width.toString() + "×" + nb.height + " بكسل"
    }

    private fun doUndo() {
        if (undo.isEmpty()) {
            toast("لا يوجد ما يمكن التراجع عنه")
            return
        }
        val prev = undo.removeLast()
        bmp?.let { redo.addLast(it) }
        bmp = prev
        canvas.particles = emptyList()
        canvas.setImage(prev, false)
    }

    private fun doRedo() {
        if (redo.isEmpty()) {
            toast("لا يوجد ما يمكن إعادته")
            return
        }
        val nxt = redo.removeLast()
        bmp?.let { undo.addLast(it) }
        bmp = nxt
        canvas.particles = emptyList()
        canvas.setImage(nxt, false)
    }

    private fun setNewImage(b: Bitmap) {
        undo.clear()
        redo.clear()
        results.clear()
        bmp = b
        canvas.measurements.clear()
        canvas.notes.clear()
        canvas.particles = emptyList()
        canvas.pixelsPerUnit = 0.0
        canvas.unit = "px"
        canvas.setImage(b, true)
        canvas.mode = Mode.PAN
        status.text = b.width.toString() + "×" + b.height + " بكسل — " + canvas.hint(Mode.PAN)
    }

    // ------------------------------------------------------------ menus

    private fun fileMenu() = listOf(
        mi("فتح صورة") { pickImage.launch("image/*") },
        mi("التقاط بالكاميرا") { openCamera() },
        mi("حفظ الصورة (PNG)") { startSave(false) },
        mi("حفظ مع القياسات والملاحظات") { startSave(true) },
        mi("تصدير النتائج (CSV)") { startCsv() },
        mi("مسح جدول النتائج") { results.clear(); toast("تم مسح الجدول") }
    )

    private fun editMenu() = listOf(
        mi("السطوع والتباين") { dlgBrightness() },
        mi("تحويل إلى تدرّج رمادي") { doGray() },
        mi("قلب أفقي") { doTransform(Matrix().apply { postScale(-1f, 1f) }) },
        mi("قلب عمودي") { doTransform(Matrix().apply { postScale(1f, -1f) }) },
        mi("تدوير 90° يمين") { doTransform(Matrix().apply { postRotate(90f) }) },
        mi("تدوير 90° يسار") { doTransform(Matrix().apply { postRotate(270f) }) },
        mi("تدوير 180°") { doTransform(Matrix().apply { postRotate(180f) }) },
        mi("قص (اسحب مستطيلًا)") { if (img() != null) canvas.mode = Mode.CROP },
        mi("ملائمة الشاشة") { canvas.fitToScreen() },
        mi("الحجم الحقيقي 100%") { canvas.actualSize() }
    )

    private fun filterMenu() = listOf(
        mi("تمويه (Gaussian Blur)") { dlgBlur() },
        mi("شحذ (Sharpen)") { dlgSharpen() },
        mi("كشف الحواف (Sobel)") { doEdges() },
        mi("عتبة / صورة ثنائية") { dlgThreshold() }
    )

    private fun analyzeMenu() = listOf(
        mi("المدرّج التكراري (Histogram)") { dlgHistogram() },
        mi("عدّ الأجسام (Analyze Particles)") { dlgParticles() },
        mi("جدول النتائج") { showResults() },
        mi("مسح القياسات والملاحظات") {
            canvas.measurements.clear()
            canvas.notes.clear()
            canvas.particles = emptyList()
            canvas.invalidate()
        }
    )

    private fun toolsMenu() = listOf(
        mi("تحريك وتكبير") { canvas.mode = Mode.PAN },
        mi("قراءة قيمة البكسل") { if (img() != null) canvas.mode = Mode.PROBE },
        mi("معايرة المقياس") { if (img() != null) canvas.mode = Mode.CALIBRATE },
        mi("قياس مسافة") { if (img() != null) canvas.mode = Mode.DISTANCE },
        mi("قياس زاوية") { if (img() != null) canvas.mode = Mode.ANGLE },
        mi("قياس مساحة ومحيط") { if (img() != null) canvas.mode = Mode.POLYGON },
        mi("إضافة ملاحظة") { if (img() != null) canvas.mode = Mode.NOTE }
    )

    // ------------------------------------------------------------ file IO

    private fun openCamera() {
        try {
            val dir = File(cacheDir, "camera")
            dir.mkdirs()
            val f = File(dir, "photo_" + System.currentTimeMillis() + ".jpg")
            val uri = FileProvider.getUriForFile(this, packageName + ".fileprovider", f)
            cameraUri = uri
            takePhoto.launch(uri)
        } catch (e: ActivityNotFoundException) {
            toast("لا يوجد تطبيق كاميرا")
        } catch (e: Exception) {
            toast("تعذّر فتح الكاميرا")
        }
    }

    private fun loadUri(uri: Uri) {
        progress.visibility = View.VISIBLE
        Thread {
            val r = try {
                decode(uri)
            } catch (t: Throwable) {
                null
            }
            runOnUiThread {
                progress.visibility = View.GONE
                if (r == null) toast("تعذّر فتح الصورة") else setNewImage(r)
            }
        }.start()
    }

    private fun decode(uri: Uri): Bitmap? {
        val opts = BitmapFactory.Options()
        opts.inJustDecodeBounds = true
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        var sample = 1
        val maxDim = 2560
        while (max(opts.outWidth, opts.outHeight) / sample > maxDim) sample *= 2
        val o2 = BitmapFactory.Options()
        o2.inSampleSize = sample
        var bm: Bitmap = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, o2)
        } ?: return null
        if (bm.config != Bitmap.Config.ARGB_8888) {
            bm = bm.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        }
        val orient = try {
            contentResolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val m = Matrix()
        when (orient) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                m.postRotate(90f); m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                m.postRotate(270f); m.postScale(-1f, 1f)
            }
        }
        if (!m.isIdentity) bm = Bitmap.createBitmap(bm, 0, 0, bm.width, bm.height, m, true)
        return bm
    }

    private fun startSave(withOverlay: Boolean) {
        if (img() == null) return
        saveWithOverlay = withOverlay
        savePng.launch("image.png")
    }

    private fun writeImage(uri: Uri) {
        val b = bmp ?: return
        val withOverlay = saveWithOverlay
        progress.visibility = View.VISIBLE
        Thread {
            var ok = true
            try {
                val out = if (withOverlay) canvas.renderWithOverlays(b) else b
                contentResolver.openOutputStream(uri)?.use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } catch (t: Throwable) {
                ok = false
            }
            runOnUiThread {
                progress.visibility = View.GONE
                toast(if (ok) "تم الحفظ" else "فشل الحفظ")
            }
        }.start()
    }

    private fun startCsv() {
        if (results.isEmpty()) {
            toast("لا توجد نتائج لتصديرها")
            return
        }
        saveCsv.launch("results.csv")
    }

    private fun csvEsc(s: String): String =
        if (s.contains(',') || s.contains('"') || s.contains('\n')) "\"" + s.replace("\"", "\"\"") + "\"" else s

    private fun writeCsv(uri: Uri) {
        try {
            val sb = StringBuilder("\uFEFF")
            sb.append("No,Type,Value,Unit,Extra\n")
            for (r in results) sb.append(r.joinToString(",") { csvEsc(it) }).append("\n")
            contentResolver.openOutputStream(uri)?.use { it.write(sb.toString().toByteArray(Charsets.UTF_8)) }
            toast("تم تصدير النتائج")
        } catch (t: Throwable) {
            toast("فشل التصدير")
        }
    }

    private fun addResult(type: String, value: Double, unitTxt: String, extra: String) {
        results.add(listOf((results.size + 1).toString(), type, fmt(value, 4), unitTxt, extra))
    }

    // ------------------------------------------------------------ edit ops

    private fun doGray() {
        val b = img() ?: return
        runAsync({ ImageProcessor.grayscale(b) })
    }

    private fun doEdges() {
        val b = img() ?: return
        runAsync({ ImageProcessor.sobel(b) })
    }

    private fun doTransform(m: Matrix) {
        val b = img() ?: return
        runAsync({ ImageProcessor.transform(b, m) }, true)
    }

    private fun doCrop(r: Rect) {
        val b = img() ?: return
        canvas.mode = Mode.PAN
        runAsync({ ImageProcessor.crop(b, r) }, true)
    }

    private fun dlgBrightness() {
        val b = img() ?: return
        var br = 0
        var ct = 0
        fun preview() {
            canvas.previewFilter = ColorMatrixColorFilter(ImageProcessor.brightnessContrastMatrix(br, ct))
        }
        val col = vbox()
        col.addView(sliderRow("السطوع", -100, 100, 0) { br = it; preview() }.view)
        col.addView(sliderRow("التباين", -100, 100, 0) { ct = it; preview() }.view)
        showFloating(
            AlertDialog.Builder(this).setTitle("السطوع والتباين").setView(col)
                .setPositiveButton("تطبيق") { _, _ ->
                    val cm = ImageProcessor.brightnessContrastMatrix(br, ct)
                    runAsync({ ImageProcessor.applyColorMatrix(b, cm) })
                }
                .setNegativeButton("إلغاء", null)
        )
    }

    private fun dlgBlur() {
        val b = img() ?: return
        var s = 20
        val row = sliderRow("نصف القطر (×0.1)", 5, 80, 20) { s = it }
        AlertDialog.Builder(this).setTitle("تمويه Gaussian").setView(row.view)
            .setPositiveButton("تطبيق") { _, _ ->
                val sg = s / 10f
                runAsync({ ImageProcessor.gaussianBlur(b, sg) })
            }
            .setNegativeButton("إلغاء", null).show()
    }

    private fun dlgSharpen() {
        val b = img() ?: return
        var a = 4
        val row = sliderRow("القوة", 1, 12, 4) { a = it }
        AlertDialog.Builder(this).setTitle("شحذ").setView(row.view)
            .setPositiveButton("تطبيق") { _, _ ->
                val amount = a / 4f
                runAsync({ ImageProcessor.unsharp(b, 1.5f, amount) })
            }
            .setNegativeButton("إلغاء", null).show()
    }

    private fun dlgThreshold() {
        val b = img() ?: return
        val auto = ImageProcessor.otsu(ImageProcessor.histogram(b))
        var thr = auto
        val col = vbox()
        val row = sliderRow("العتبة", 0, 255, auto) {
            thr = it
            canvas.previewFilter = ColorMatrixColorFilter(ImageProcessor.thresholdMatrix(it))
        }
        canvas.previewFilter = ColorMatrixColorFilter(ImageProcessor.thresholdMatrix(auto))
        col.addView(row.view)
        val btnAuto = Button(this)
        btnAuto.text = "تلقائي (Otsu)"
        btnAuto.setOnClickListener { row.bar.progress = auto }
        col.addView(btnAuto)
        showFloating(
            AlertDialog.Builder(this).setTitle("عتبة / صورة ثنائية").setView(col)
                .setPositiveButton("تطبيق") { _, _ ->
                    val t = thr
                    runAsync({ ImageProcessor.threshold(b, t) })
                }
                .setNegativeButton("إلغاء", null)
        )
    }

    // ------------------------------------------------------------ analysis

    private fun dlgHistogram() {
        val b = img() ?: return
        val h = ImageProcessor.histogram(b)
        val st = ImageProcessor.stats(h)
        val col = vbox()
        val hv = HistogramView(this)
        hv.hist = h
        col.addView(hv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(160)))
        val tv = TextView(this)
        tv.setPadding(0, dp(8), 0, 0)
        tv.text = "المتوسط: " + fmt(st.mean, 2) +
            "\nالانحراف المعياري: " + fmt(st.std, 2) +
            "\nالأدنى: " + st.min + "   الأعلى: " + st.max +
            "\nالأكثر تكرارًا: " + st.mode +
            "\nعدد البكسلات: " + st.count
        col.addView(tv)
        AlertDialog.Builder(this).setTitle("المدرّج التكراري (تدرّج رمادي)").setView(col)
            .setPositiveButton("إغلاق", null).show()
    }

    private fun dlgParticles() {
        val b = img() ?: return
        val auto = ImageProcessor.otsu(ImageProcessor.histogram(b))
        var thr = auto
        val col = vbox()
        val row = sliderRow("العتبة", 0, 255, auto) {
            thr = it
            canvas.previewFilter = ColorMatrixColorFilter(ImageProcessor.thresholdMatrix(it))
        }
        canvas.previewFilter = ColorMatrixColorFilter(ImageProcessor.thresholdMatrix(auto))
        col.addView(row.view)
        val btnAuto = Button(this)
        btnAuto.text = "تلقائي (Otsu)"
        btnAuto.setOnClickListener { row.bar.progress = auto }
        col.addView(btnAuto)

        val rg = RadioGroup(this)
        val rb1 = RadioButton(this)
        rb1.text = "الأجسام فاتحة على خلفية داكنة"
        rb1.id = View.generateViewId()
        val rb2 = RadioButton(this)
        rb2.text = "الأجسام داكنة على خلفية فاتحة"
        rb2.id = View.generateViewId()
        rg.addView(rb1)
        rg.addView(rb2)
        rb1.isChecked = true
        col.addView(rg)

        val etMin = numEdit("أصغر مساحة (بكسل)", "10")
        col.addView(etMin)

        showFloating(
            AlertDialog.Builder(this).setTitle("عدّ الأجسام").setView(col)
                .setPositiveButton("تحليل") { _, _ ->
                    val t = thr
                    val bright = rb1.isChecked
                    val minA = (parseNum(etMin.text.toString()) ?: 1.0).toInt()
                    progress.visibility = View.VISIBLE
                    Thread {
                        try {
                            val ps = ImageProcessor.analyzeParticles(b, t, bright, minA)
                            runOnUiThread {
                                progress.visibility = View.GONE
                                showParticles(b, ps)
                            }
                        } catch (e: Throwable) {
                            runOnUiThread {
                                progress.visibility = View.GONE
                                toast("خطأ: " + e.message)
                            }
                        }
                    }.start()
                }
                .setNegativeButton("إلغاء", null)
        )
    }

    private fun showParticles(b: Bitmap, ps: List<Particle>) {
        canvas.particles = ps
        canvas.invalidate()
        var total = 0.0
        for (p in ps) {
            total += p.area
            addResult(
                "Particle", canvas.areaUnits(p.area.toDouble()), canvas.unitLabel + "^2",
                "id=" + p.id + ";area_px=" + p.area + ";perimeter=" + fmt(canvas.toUnits(p.perimeter.toDouble()), 2) +
                    ";cx=" + fmt(p.cx.toDouble(), 1) + ";cy=" + fmt(p.cy.toDouble(), 1)
            )
        }
        val n = ps.size
        val mean = if (n > 0) total / n else 0.0
        val frac = total / (b.width.toDouble() * b.height) * 100.0
        val msg = "عدد الأجسام: " + n +
            "\nالمساحة الكلية: " + canvas.areaText(total) +
            "\nمتوسط المساحة: " + canvas.areaText(mean) +
            "\nنسبة المساحة: " + fmt(frac, 2) + "%" +
            "\n(المحيط تقريبي)"
        status.text = "عدد الأجسام: " + n
        AlertDialog.Builder(this).setTitle("نتيجة التحليل").setMessage(msg)
            .setPositiveButton("جدول النتائج") { _, _ -> showResults() }
            .setNegativeButton("إغلاق", null).show()
    }

    private fun showResults() {
        if (results.isEmpty()) {
            toast("لا توجد نتائج بعد")
            return
        }
        val tv = TextView(this)
        tv.typeface = Typeface.MONOSPACE
        tv.textSize = 12f
        tv.setPadding(dp(12), dp(8), dp(12), dp(8))
        tv.text = results.joinToString("\n") { it.joinToString("  ") }
        val sv = ScrollView(this)
        sv.addView(tv)
        AlertDialog.Builder(this).setTitle("النتائج (" + results.size + ")").setView(sv)
            .setPositiveButton("تصدير CSV") { _, _ -> startCsv() }
            .setNegativeButton("إغلاق", null).show()
    }

    // ------------------------------------------------------------ canvas callbacks

    override fun onStatus(s: String) {
        status.text = s
    }

    override fun onPendingChanged(show: Boolean) {
        btnDone.visibility = if (show) View.VISIBLE else View.GONE
    }

    override fun onNoteRequested(p: PointF) {
        val et = EditText(this)
        et.hint = "نص الملاحظة"
        AlertDialog.Builder(this).setTitle("ملاحظة").setView(et)
            .setPositiveButton("إضافة") { _, _ ->
                val t = et.text.toString().trim()
                if (t.isNotEmpty()) {
                    canvas.notes.add(ImageCanvasView.Note(p, t))
                    canvas.invalidate()
                }
            }
            .setNegativeButton("إلغاء", null).show()
    }

    override fun onPointsDone(mode: Mode, pts: List<PointF>) {
        when (mode) {
            Mode.CALIBRATE -> askCalibration(canvas.dist(pts[0], pts[1]))
            Mode.DISTANCE -> {
                val d = canvas.dist(pts[0], pts[1])
                canvas.measurements.add(ImageCanvasView.Meas.Dist(pts[0], pts[1]))
                addResult("Distance", canvas.toUnits(d), canvas.unitLabel, "pixels=" + fmt(d, 2))
                status.text = "المسافة: " + canvas.lenText(d)
            }
            Mode.ANGLE -> {
                val a = canvas.angleDeg(pts[0], pts[1], pts[2])
                canvas.measurements.add(ImageCanvasView.Meas.Ang(pts[0], pts[1], pts[2]))
                addResult("Angle", a, "deg", "")
                status.text = "الزاوية: " + fmt(a, 2) + "°"
            }
            Mode.POLYGON -> {
                val area = canvas.polyArea(pts)
                val per = canvas.polyPerimeter(pts)
                canvas.measurements.add(ImageCanvasView.Meas.Poly(pts))
                addResult(
                    "Area", canvas.areaUnits(area), canvas.unitLabel + "^2",
                    "perimeter=" + fmt(canvas.toUnits(per), 3) + " " + canvas.unitLabel + ";area_px=" + fmt(area, 1)
                )
                status.text = "المساحة: " + canvas.areaText(area) + "  |  المحيط: " + canvas.lenText(per)
            }
            Mode.CROP -> {
                doCrop(Rect(pts[0].x.toInt(), pts[0].y.toInt(), pts[1].x.toInt(), pts[1].y.toInt()))
            }
            else -> {}
        }
        canvas.invalidate()
    }

    private fun askCalibration(pxDist: Double) {
        if (pxDist <= 0.0) {
            toast("النقطتان متطابقتان")
            return
        }
        val col = vbox()
        val info = TextView(this)
        info.text = "المسافة المرسومة: " + fmt(pxDist, 1) + " بكسل"
        val etD = numEdit("المسافة الحقيقية")
        val etU = EditText(this)
        etU.setText(if (canvas.unit != "px") canvas.unit else "mm")
        etU.hint = "الوحدة (mm, cm, µm ...)"
        col.addView(info)
        col.addView(etD)
        col.addView(etU)
        AlertDialog.Builder(this).setTitle("معايرة المقياس").setView(col)
            .setPositiveButton("تطبيق") { _, _ ->
                val known = parseNum(etD.text.toString())
                if (known == null || known <= 0.0) {
                    toast("قيمة غير صحيحة")
                } else {
                    val u = etU.text.toString().trim().ifEmpty { "mm" }
                    canvas.pixelsPerUnit = pxDist / known
                    canvas.unit = u
                    addResult("Calibration", known, u, "pixels_per_unit=" + fmt(canvas.pixelsPerUnit, 4))
                    status.text = "تمت المعايرة: 1 " + u + " = " + fmt(canvas.pixelsPerUnit, 3) + " بكسل"
                    canvas.invalidate()
                }
            }
            .setNegativeButton("إلغاء", null).show()
    }
}
