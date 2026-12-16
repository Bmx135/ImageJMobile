package com.example.imagejmobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

class ImageCanvasView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Mode { PAN, PROBE, CALIBRATE, DISTANCE, ANGLE, POLYGON, CROP, NOTE }

    sealed class Meas {
        class Dist(val a: PointF, val b: PointF) : Meas()
        class Ang(val a: PointF, val v: PointF, val c: PointF) : Meas()
        class Poly(val pts: List<PointF>) : Meas()
    }

    class Note(val p: PointF, val text: String)

    interface Listener {
        fun onStatus(s: String)
        fun onPointsDone(mode: Mode, pts: List<PointF>)
        fun onPendingChanged(show: Boolean)
        fun onNoteRequested(p: PointF)
    }

    var listener: Listener? = null

    var bitmap: Bitmap? = null
        private set

    /** عدد البكسلات لكل وحدة قياس (0 = غير معايَر). */
    var pixelsPerUnit = 0.0
    var unit = "px"

    var previewFilter: ColorFilter? = null
        set(v) {
            field = v
            invalidate()
        }

    var mode = Mode.PAN
        set(v) {
            field = v
            clearPending()
            listener?.onStatus(hint(v))
            invalidate()
        }

    val measurements = mutableListOf<Meas>()
    val notes = mutableListOf<Note>()
    var particles: List<Particle> = emptyList()

    private val matrix = Matrix()
    private val inv = Matrix()
    private val vals = FloatArray(9)
    private var needsFit = true

    private val pending = mutableListOf<PointF>()
    private var cropStart: PointF? = null
    private var cropRect: RectF? = null
    private var probePt: PointF? = null

    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val bgPaint = Paint().apply { color = 0xAA000000.toInt() }

    // ---------------------------------------------------------------- units

    val unitLabel: String get() = if (pixelsPerUnit > 0) unit else "px"

    fun toUnits(px: Double): Double = if (pixelsPerUnit > 0) px / pixelsPerUnit else px

    fun lenText(px: Double): String = fmt(toUnits(px), 2) + " " + unitLabel

    fun areaText(px2: Double): String {
        val v = if (pixelsPerUnit > 0) px2 / (pixelsPerUnit * pixelsPerUnit) else px2
        return fmt(v, 2) + " " + unitLabel + "²"
    }

    fun areaUnits(px2: Double): Double =
        if (pixelsPerUnit > 0) px2 / (pixelsPerUnit * pixelsPerUnit) else px2

    fun dist(a: PointF, b: PointF): Double =
        hypot((a.x - b.x).toDouble(), (a.y - b.y).toDouble())

    fun angleDeg(a: PointF, v: PointF, c: PointF): Double {
        val x1 = (a.x - v.x).toDouble()
        val y1 = (a.y - v.y).toDouble()
        val x2 = (c.x - v.x).toDouble()
        val y2 = (c.y - v.y).toDouble()
        val d = hypot(x1, y1) * hypot(x2, y2)
        if (d == 0.0) return 0.0
        return Math.toDegrees(acos(((x1 * x2 + y1 * y2) / d).coerceIn(-1.0, 1.0)))
    }

    fun polyArea(p: List<PointF>): Double {
        var s = 0.0
        for (i in p.indices) {
            val a = p[i]
            val b = p[(i + 1) % p.size]
            s += a.x.toDouble() * b.y - b.x.toDouble() * a.y
        }
        return abs(s) / 2.0
    }

    fun polyPerimeter(p: List<PointF>): Double {
        var s = 0.0
        for (i in p.indices) s += dist(p[i], p[(i + 1) % p.size])
        return s
    }

    fun hint(m: Mode): String = when (m) {
        Mode.PAN -> "تحريك: اسحب بإصبع واحد • تكبير: قرص بإصبعين"
        Mode.PROBE -> "المس الصورة (أو اسحب) لقراءة قيمة البكسل"
        Mode.CALIBRATE -> "معايرة: المس نقطتين المسافة بينهما معروفة (بإصبعين: تكبير/تحريك)"
        Mode.DISTANCE -> "المس نقطة البداية ثم النهاية (بإصبعين: تكبير/تحريك)"
        Mode.ANGLE -> "المس ثلاث نقاط: طرف، ثم رأس الزاوية، ثم الطرف الآخر"
        Mode.POLYGON -> "المس رؤوس المنطقة ثم اضغط «تم» لحساب المساحة والمحيط"
        Mode.CROP -> "اسحب لرسم مستطيل القص ثم اضغط «تم»"
        Mode.NOTE -> "المس مكان الملاحظة"
    }

    // ---------------------------------------------------------------- image / view

    fun setImage(b: Bitmap, reset: Boolean) {
        val old = bitmap
        val sizeChanged = old == null || old.width != b.width || old.height != b.height
        bitmap = b
        if (sizeChanged) {
            measurements.clear()
            notes.clear()
            particles = emptyList()
            needsFit = true
        }
        if (reset) needsFit = true
        clearPending()
        invalidate()
    }

    private fun doFit() {
        val b = bitmap ?: return
        if (width == 0 || height == 0) return
        val s = min(width / b.width.toFloat(), height / b.height.toFloat())
        matrix.reset()
        matrix.postScale(s, s)
        matrix.postTranslate((width - b.width * s) / 2f, (height - b.height * s) / 2f)
        needsFit = false
    }

    fun fitToScreen() {
        doFit()
        invalidate()
    }

    fun actualSize() {
        val b = bitmap ?: return
        matrix.reset()
        matrix.postTranslate((width - b.width) / 2f, (height - b.height) / 2f)
        needsFit = false
        invalidate()
    }

    private fun curScale(): Float {
        matrix.getValues(vals)
        return vals[Matrix.MSCALE_X]
    }

    private fun toImage(x: Float, y: Float): PointF {
        matrix.invert(inv)
        val p = floatArrayOf(x, y)
        inv.mapPoints(p)
        return PointF(p[0], p[1])
    }

    private fun toView(p: PointF): PointF {
        val a = floatArrayOf(p.x, p.y)
        matrix.mapPoints(a)
        return PointF(a[0], a[1])
    }

    fun clearPending() {
        pending.clear()
        cropRect = null
        cropStart = null
        probePt = null
        listener?.onPendingChanged(false)
    }

    // ---------------------------------------------------------------- touch

    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val s = curScale()
                if (s <= 0f) return true
                val ns = (s * detector.scaleFactor).coerceIn(0.02f, 100f)
                val f = ns / s
                matrix.postScale(f, f, detector.focusX, detector.focusY)
                invalidate()
                return true
            }
        })

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var lastFx = 0f
    private var lastFy = 0f
    private var multi = false
    private var moved = false

    private fun avgX(e: MotionEvent): Float {
        var s = 0f
        for (i in 0 until e.pointerCount) s += e.getX(i)
        return s / e.pointerCount
    }

    private fun avgY(e: MotionEvent): Float {
        var s = 0f
        for (i in 0 until e.pointerCount) s += e.getY(i)
        return s / e.pointerCount
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val b = bitmap ?: return true
        scaleDetector.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y
                multi = false
                moved = false
                if (mode == Mode.CROP) {
                    cropStart = toImage(e.x, e.y)
                    cropRect = null
                    listener?.onPendingChanged(false)
                }
                if (mode == Mode.PROBE) probe(e.x, e.y)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                multi = true
                if (cropRect != null) {
                    cropRect = null
                    listener?.onPendingChanged(false)
                }
                lastFx = avgX(e)
                lastFy = avgY(e)
            }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount > 1) {
                    val fx = avgX(e)
                    val fy = avgY(e)
                    matrix.postTranslate(fx - lastFx, fy - lastFy)
                    lastFx = fx
                    lastFy = fy
                    invalidate()
                } else if (!multi) {
                    if (hypot(e.x - downX, e.y - downY) > slop) moved = true
                    when (mode) {
                        Mode.PAN -> {
                            matrix.postTranslate(e.x - lastX, e.y - lastY)
                            invalidate()
                        }
                        Mode.PROBE -> probe(e.x, e.y)
                        Mode.CROP -> updateCrop(e.x, e.y, b)
                        else -> {}
                    }
                    lastX = e.x
                    lastY = e.y
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                var sx = 0f
                var sy = 0f
                var n = 0
                for (i in 0 until e.pointerCount) {
                    if (i != e.actionIndex) {
                        sx += e.getX(i); sy += e.getY(i); n++
                    }
                }
                if (n > 0) {
                    lastFx = sx / n
                    lastFy = sy / n
                }
            }
            MotionEvent.ACTION_UP -> {
                if (!multi) {
                    if (!moved) handleTap(e.x, e.y)
                    if (mode == Mode.CROP) finishCropDrag()
                }
            }
        }
        return true
    }

    private fun probe(x: Float, y: Float) {
        val b = bitmap ?: return
        val p = toImage(x, y)
        val ix = p.x.toInt()
        val iy = p.y.toInt()
        if (p.x < 0 || p.y < 0 || ix >= b.width || iy >= b.height) return
        val c = b.getPixel(ix, iy)
        probePt = PointF(ix + 0.5f, iy + 0.5f)
        listener?.onStatus(
            "x=" + ix + "  y=" + iy + "   R=" + Color.red(c) + "  G=" + Color.green(c) +
                "  B=" + Color.blue(c) + "   رمادي=" + ImageProcessor.gray(c)
        )
        invalidate()
    }

    private fun updateCrop(x: Float, y: Float, b: Bitmap) {
        val s = cropStart ?: return
        val p = toImage(x, y)
        val bw = b.width.toFloat()
        val bh = b.height.toFloat()
        val l = min(s.x, p.x).coerceIn(0f, bw)
        val r = max(s.x, p.x).coerceIn(0f, bw)
        val t = min(s.y, p.y).coerceIn(0f, bh)
        val bt = max(s.y, p.y).coerceIn(0f, bh)
        cropRect = RectF(l, t, r, bt)
        invalidate()
    }

    private fun finishCropDrag() {
        val r = cropRect
        if (r != null && r.width() >= 3f && r.height() >= 3f) {
            listener?.onPendingChanged(true)
        } else {
            cropRect = null
        }
        invalidate()
    }

    private fun handleTap(x: Float, y: Float) {
        val p = toImage(x, y)
        when (mode) {
            Mode.CALIBRATE, Mode.DISTANCE -> {
                pending.add(p)
                if (pending.size == 2) {
                    val pts = pending.toList()
                    pending.clear()
                    listener?.onPointsDone(mode, pts)
                }
            }
            Mode.ANGLE -> {
                pending.add(p)
                if (pending.size == 3) {
                    val pts = pending.toList()
                    pending.clear()
                    listener?.onPointsDone(mode, pts)
                }
            }
            Mode.POLYGON -> {
                pending.add(p)
                listener?.onPendingChanged(pending.size >= 3)
            }
            Mode.NOTE -> listener?.onNoteRequested(p)
            else -> {}
        }
        invalidate()
    }

    /** يُستدعى عند الضغط على زر «تم». */
    fun finishAction() {
        when (mode) {
            Mode.POLYGON -> {
                if (pending.size >= 3) {
                    val pts = pending.toList()
                    pending.clear()
                    listener?.onPendingChanged(false)
                    listener?.onPointsDone(Mode.POLYGON, pts)
                    invalidate()
                }
            }
            Mode.CROP -> {
                val r = cropRect
                if (r != null) {
                    cropRect = null
                    listener?.onPendingChanged(false)
                    listener?.onPointsDone(Mode.CROP, listOf(PointF(r.left, r.top), PointF(r.right, r.bottom)))
                    invalidate()
                }
            }
            else -> {}
        }
    }

    // ---------------------------------------------------------------- drawing

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (needsFit) doFit()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xFF1E1E1E.toInt())
        val b = bitmap ?: return
        if (needsFit) doFit()
        bmpPaint.colorFilter = previewFilter
        bmpPaint.isFilterBitmap = curScale() < 3f
        canvas.drawBitmap(b, matrix, bmpPaint)
        drawOverlays(canvas, { toView(it) }, density, true)
    }

    private fun drawLabel(c: Canvas, text: String, x: Float, y: Float, s: Float, color: Int, k: Float = 1f) {
        textPaint.textSize = 13f * s * k
        textPaint.color = color
        val w = textPaint.measureText(text)
        val h = textPaint.textSize
        c.drawRect(x - 3 * s, y - h, x + w + 3 * s, y + 4 * s, bgPaint)
        c.drawText(text, x, y, textPaint)
    }

    private fun dot(c: Canvas, p: PointF, s: Float, color: Int) {
        fillPaint.color = color
        c.drawCircle(p.x, p.y, 3.5f * s, fillPaint)
    }

    private fun drawOverlays(c: Canvas, map: (PointF) -> PointF, s: Float, includePending: Boolean) {
        linePaint.strokeWidth = 1.5f * s
        val yellow = Color.YELLOW

        for (m in measurements) {
            when (m) {
                is Meas.Dist -> {
                    val a = map(m.a)
                    val b = map(m.b)
                    linePaint.color = yellow
                    c.drawLine(a.x, a.y, b.x, b.y, linePaint)
                    dot(c, a, s, yellow)
                    dot(c, b, s, yellow)
                    drawLabel(c, lenText(dist(m.a, m.b)), (a.x + b.x) / 2f, (a.y + b.y) / 2f - 6 * s, s, yellow)
                }
                is Meas.Ang -> {
                    val a = map(m.a)
                    val v = map(m.v)
                    val cc = map(m.c)
                    linePaint.color = yellow
                    c.drawLine(v.x, v.y, a.x, a.y, linePaint)
                    c.drawLine(v.x, v.y, cc.x, cc.y, linePaint)
                    dot(c, a, s, yellow)
                    dot(c, v, s, Color.RED)
                    dot(c, cc, s, yellow)
                    drawLabel(c, fmt(angleDeg(m.a, m.v, m.c), 1) + "°", v.x + 8 * s, v.y - 8 * s, s, yellow)
                }
                is Meas.Poly -> {
                    val path = Path()
                    var cx = 0f
                    var cy = 0f
                    for ((i, q) in m.pts.withIndex()) {
                        val p = map(q)
                        cx += p.x
                        cy += p.y
                        if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
                    }
                    path.close()
                    fillPaint.color = 0x33FFEB3B
                    c.drawPath(path, fillPaint)
                    linePaint.color = yellow
                    c.drawPath(path, linePaint)
                    cx /= m.pts.size
                    cy /= m.pts.size
                    drawLabel(c, areaText(polyArea(m.pts)), cx, cy, s, yellow)
                }
            }
        }

        for (n in notes) {
            val p = map(n.p)
            dot(c, p, s, Color.GREEN)
            drawLabel(c, n.text, p.x + 6 * s, p.y - 6 * s, s, Color.GREEN)
        }

        for (pt in particles) {
            val p = map(PointF(pt.cx, pt.cy))
            dot(c, p, s * 0.8f, Color.CYAN)
            drawLabel(c, pt.id.toString(), p.x + 4 * s, p.y - 4 * s, s, Color.CYAN, 0.8f)
        }

        if (!includePending) return

        val orange = 0xFFFF9800.toInt()
        linePaint.color = orange
        var prev: PointF? = null
        for (q in pending) {
            val p = toView(q)
            prev?.let { c.drawLine(it.x, it.y, p.x, p.y, linePaint) }
            dot(c, p, s, orange)
            prev = p
        }

        cropRect?.let { r ->
            val a = toView(PointF(r.left, r.top))
            val b = toView(PointF(r.right, r.bottom))
            linePaint.color = Color.WHITE
            c.drawRect(a.x, a.y, b.x, b.y, linePaint)
        }

        probePt?.let { q ->
            val p = toView(q)
            linePaint.color = Color.RED
            c.drawLine(p.x - 10 * s, p.y, p.x + 10 * s, p.y, linePaint)
            c.drawLine(p.x, p.y - 10 * s, p.x, p.y + 10 * s, linePaint)
        }
    }

    /** يرسم القياسات والملاحظات فوق نسخة من الصورة (للحفظ). */
    fun renderWithOverlays(src: Bitmap): Bitmap {
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out)
        drawOverlays(c, { it }, max(1f, src.width / 400f), false)
        return out
    }
}
