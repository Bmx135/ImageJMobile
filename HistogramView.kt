package com.example.imagejmobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

class HistogramView(context: Context) : View(context) {

    var hist = IntArray(256)

    private val paint = Paint().apply { color = 0xFF90CAF9.toInt() }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xFF111111.toInt())
        var mx = 1
        for (v in hist) if (v > mx) mx = v
        val bw = width / 256f
        for (i in 0..255) {
            val h = hist[i].toFloat() / mx * height
            canvas.drawRect(i * bw, height - h, (i + 1) * bw, height.toFloat(), paint)
        }
    }
}
