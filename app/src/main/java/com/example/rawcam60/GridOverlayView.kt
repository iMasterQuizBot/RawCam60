package com.example.rawcam60

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs

class GridOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var showGrid: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var showLevel: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var tiltDegrees: Float = 0f
        set(value) {
            field = value
            if (showLevel) invalidate()
        }

    // 0 = Full, 1 = 2.39:1 Cinema Scope, 2 = 16:9
    var cinemaAspectMode: Int = 0
        set(value) {
            field = value
            invalidate()
        }

    private var focusX: Float = -1f
    private var focusY: Float = -1f
    private var showFocusRing: Boolean = false

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55FFFFFF
        strokeWidth = 2f
    }

    private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAA38BDF8.toInt()
        strokeWidth = 3f
    }

    private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFFFFF.toInt()
        strokeWidth = 4f
    }

    private val levelAlignedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF22C55E.toInt()
        strokeWidth = 5f
    }

    private val barPaint = Paint().apply {
        color = 0xCC000000.toInt()
        style = Paint.Style.FILL
    }

    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF38BDF8.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    fun showFocusAt(x: Float, y: Float) {
        focusX = x
        focusY = y
        showFocusRing = true
        invalidate()
        removeCallbacks(hideFocusRunnable)
        postDelayed(hideFocusRunnable, 1200)
    }

    private val hideFocusRunnable = Runnable {
        showFocusRing = false
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f

        if (cinemaAspectMode == 1) {
            val barH = h * 0.14f
            canvas.drawRect(0f, 0f, w, barH, barPaint)
            canvas.drawRect(0f, h - barH, w, h, barPaint)
        } else if (cinemaAspectMode == 2) {
            val barH = h * 0.08f
            canvas.drawRect(0f, 0f, w, barH, barPaint)
            canvas.drawRect(0f, h - barH, w, h, barPaint)
        }

        if (showGrid) {
            canvas.drawLine(w / 3f, 0f, w / 3f, h, linePaint)
            canvas.drawLine(2f * w / 3f, 0f, 2f * w / 3f, h, linePaint)
            canvas.drawLine(0f, h / 3f, w, h / 3f, linePaint)
            canvas.drawLine(0f, 2f * h / 3f, w, 2f * h / 3f, linePaint)
        }

        // Apple iOS-style Live Horizon Level
        if (showLevel) {
            val isBalanced = abs(tiltDegrees) <= 1.8f
            val p = if (isBalanced) levelAlignedPaint else levelPaint
            canvas.drawLine(cx - 110f, cy, cx - 70f, cy, linePaint)
            canvas.drawLine(cx + 70f, cy, cx + 110f, cy, linePaint)

            canvas.save()
            canvas.rotate(-tiltDegrees, cx, cy)
            canvas.drawLine(cx - 60f, cy, cx + 60f, cy, p)
            canvas.restore()
        }

        if (showFocusRing && focusX >= 0f && focusY >= 0f) {
            canvas.drawCircle(focusX, focusY, 54f, focusPaint)
            canvas.drawCircle(focusX, focusY, 8f, centerPaint)
        }
    }
}
