package com.cashfree.cashfreetestupi

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.min

/**
 * Dimmed camera mask with a rounded square cut-out and corner brackets,
 * like the scan frame in UPI apps. [frameRect] is exposed so the activity
 * can align the scan line and hint to it.
 */
class ScannerOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var frameSizeRatio = 0.68f
    var frameVerticalBias = 0.3f
    var onFrameChanged: ((RectF) -> Unit)? = null

    val frameRect = RectF()

    private val density = resources.displayMetrics.density
    private val cornerRadius = 20 * density
    private val cornerLength = 40 * density

    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.scanner_mask)
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.white)
        style = Paint.Style.STROKE
        strokeWidth = 4 * density
        strokeCap = Paint.Cap.ROUND
    }
    private val maskPath = Path()
    private val cornerPath = Path()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val size = min(w, h) * frameSizeRatio
        val left = (w - size) / 2f
        val top = (h - size) * frameVerticalBias
        frameRect.set(left, top, left + size, top + size)

        maskPath.reset()
        maskPath.fillType = Path.FillType.EVEN_ODD
        maskPath.addRect(0f, 0f, w.toFloat(), h.toFloat(), Path.Direction.CW)
        maskPath.addRoundRect(frameRect, cornerRadius, cornerRadius, Path.Direction.CW)

        buildCorners()
        onFrameChanged?.invoke(RectF(frameRect))
    }

    private fun buildCorners() {
        val r = cornerRadius
        val l = cornerLength
        val (left, top, right, bottom) = listOf(frameRect.left, frameRect.top, frameRect.right, frameRect.bottom)
        cornerPath.reset()
        // top-left
        cornerPath.moveTo(left, top + l)
        cornerPath.arcTo(RectF(left, top, left + 2 * r, top + 2 * r), 180f, 90f, false)
        cornerPath.lineTo(left + l, top)
        // top-right
        cornerPath.moveTo(right - l, top)
        cornerPath.arcTo(RectF(right - 2 * r, top, right, top + 2 * r), 270f, 90f, false)
        cornerPath.lineTo(right, top + l)
        // bottom-right
        cornerPath.moveTo(right, bottom - l)
        cornerPath.arcTo(RectF(right - 2 * r, bottom - 2 * r, right, bottom), 0f, 90f, false)
        cornerPath.lineTo(right - l, bottom)
        // bottom-left
        cornerPath.moveTo(left + l, bottom)
        cornerPath.arcTo(RectF(left, bottom - 2 * r, left + 2 * r, bottom), 90f, 90f, false)
        cornerPath.lineTo(left, bottom - l)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawPath(maskPath, maskPaint)
        canvas.drawPath(cornerPath, cornerPaint)
    }
}
