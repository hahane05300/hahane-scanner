package com.hahane.scanner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * 스캔 가이드 박스(어두운 바깥 영역 + 초록 모서리 + 깜빡이는 빨간 스캔 선)를 그리는 오버레이.
 */
class ScanOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val scanRect = RectF()

    private val dimPaint = Paint().apply {
        color = Color.argb(150, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        alpha = 200
    }

    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4ADE80")
        style = Paint.Style.STROKE
        strokeWidth = 6f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF3B30")
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        strokeCap = Paint.Cap.ROUND
    }

    var scanning: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val boxWidth = w * 0.84f
        val boxHeight = min(boxWidth * 0.52f, h * 0.30f)
        val left = (w - boxWidth) / 2f
        val top = h * 0.30f
        scanRect.set(left, top, left + boxWidth, top + boxHeight)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (scanRect.isEmpty) return
        val w = width.toFloat()
        val h = height.toFloat()

        // 바깥 어둡게
        canvas.drawRect(0f, 0f, w, scanRect.top, dimPaint)
        canvas.drawRect(0f, scanRect.bottom, w, h, dimPaint)
        canvas.drawRect(0f, scanRect.top, scanRect.left, scanRect.bottom, dimPaint)
        canvas.drawRect(scanRect.right, scanRect.top, w, scanRect.bottom, dimPaint)

        // 박스 테두리
        val radius = 16f * density
        canvas.drawRoundRect(scanRect, radius, radius, borderPaint)

        // 초록 모서리 브래킷
        val len = 28f * density
        // 좌상
        canvas.drawLine(scanRect.left, scanRect.top + len, scanRect.left, scanRect.top, cornerPaint)
        canvas.drawLine(scanRect.left, scanRect.top, scanRect.left + len, scanRect.top, cornerPaint)
        // 우상
        canvas.drawLine(scanRect.right - len, scanRect.top, scanRect.right, scanRect.top, cornerPaint)
        canvas.drawLine(scanRect.right, scanRect.top, scanRect.right, scanRect.top + len, cornerPaint)
        // 좌하
        canvas.drawLine(scanRect.left, scanRect.bottom - len, scanRect.left, scanRect.bottom, cornerPaint)
        canvas.drawLine(scanRect.left, scanRect.bottom, scanRect.left + len, scanRect.bottom, cornerPaint)
        // 우하
        canvas.drawLine(scanRect.right - len, scanRect.bottom, scanRect.right, scanRect.bottom, cornerPaint)
        canvas.drawLine(scanRect.right, scanRect.bottom, scanRect.right, scanRect.bottom - len, cornerPaint)

        // 깜빡이는 빨간 스캔 선
        if (scanning) {
            val period = 1800L
            val t = (SystemClock.uptimeMillis() % period) / period.toFloat()
            val p = if (t < 0.5f) t * 2f else (1f - t) * 2f
            val y = scanRect.top + scanRect.height() * p
            val inset = 10f * density
            canvas.drawLine(scanRect.left + inset, y, scanRect.right - inset, y, linePaint)
            postInvalidateOnAnimation()
        }
    }
}
