package com.dmpro.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/** Tiny rolling-window speed sparkline (item 18) for the status strip. */
class SpeedGraphView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val samples = FloatArray(120)
    private var head = 0
    private var count = 0

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF6B83D.toInt()
        strokeWidth = 3f
        style = Paint.Style.STROKE
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33F6B83D
        style = Paint.Style.FILL
    }

    fun addSample(bytesPerSec: Float) {
        samples[head] = bytesPerSec
        head = (head + 1) % samples.size
        if (count < samples.size) count++
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (count < 2) return
        var max = 1f
        for (i in 0 until count) if (samples[i] > max) max = samples[i]
        val w = width.toFloat()
        val h = height.toFloat()
        val step = w / (samples.size - 1)
        val path = Path()
        val fill = Path()
        var started = false
        for (i in 0 until count) {
            val idx = (head - count + i + samples.size) % samples.size
            val x = w - (count - 1 - i) * step
            val y = h - (samples[idx] / max) * (h - 4f) - 2f
            if (!started) {
                path.moveTo(x, y)
                fill.moveTo(x, h)
                fill.lineTo(x, y)
                started = true
            } else {
                path.lineTo(x, y)
                fill.lineTo(x, y)
            }
        }
        fill.lineTo(w, h)
        fill.close()
        canvas.drawPath(fill, fillPaint)
        canvas.drawPath(path, linePaint)
    }
}




