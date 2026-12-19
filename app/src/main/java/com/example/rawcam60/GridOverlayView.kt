package com.example.rawcam60

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

class GridOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55FFFFFF
        strokeWidth = 2f
    }

    private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAA38BDF8.toInt()
        strokeWidth = 3f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()

        // Rule of Thirds lines
        canvas.drawLine(w / 3f, 0f, w / 3f, h, linePaint)
        canvas.drawLine(2f * w / 3f, 0f, 2f * w / 3f, h, linePaint)
        canvas.drawLine(0f, h / 3f, w, h / 3f, linePaint)
        canvas.drawLine(0f, 2f * h / 3f, w, 2f * h / 3f, linePaint)

        // Pro center crosshair
        val cx = w / 2f
        val cy = h / 2f
        canvas.drawLine(cx - 22f, cy, cx + 22f, cy, centerPaint)
        canvas.drawLine(cx, cy - 22f, cx, cy + 22f, centerPaint)
    }
}
