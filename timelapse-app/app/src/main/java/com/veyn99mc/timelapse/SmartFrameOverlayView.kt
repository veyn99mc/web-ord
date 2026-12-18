package com.veyn99mc.timelapse

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Overlay khung goi y "Khung dep": lam toi nhe ngoai khung, ngoac goc
 * trang sang kieu may anh chuyen nghiep, nhan nho "Khung đẹp · 3:4"
 * o goc tren trai khung. Khung duoc MainActivity noi suy muot theo
 * vsync roi set vao day, view chi ve.
 */
class SmartFrameOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** Khung hien tai theo toa do view, null = an. */
    var frameRect: RectF? = null
        set(value) {
            field = value
            invalidate()
        }
    var label: String = ""
        set(value) {
            field = value
            invalidate()
        }

    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(105, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val bracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        setShadowLayer(6f, 0f, 1f, Color.argb(160, 0, 0, 0))
    }
    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(165, 10, 10, 14)
        style = Paint.Style.FILL
    }
    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12f * resources.displayMetrics.scaledDensity
        typeface = android.graphics.Typeface.create(
            "sans-serif-medium", android.graphics.Typeface.NORMAL
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val rect = frameRect ?: return
        if (rect.width() < 24f || rect.height() < 24f) return
        val density = resources.displayMetrics.density

        // Lam toi ngoai khung (path even-odd)
        val dimPath = Path().apply {
            fillType = Path.FillType.EVEN_ODD
            addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
            addRoundRect(rect, 14f * density, 14f * density, Path.Direction.CW)
        }
        canvas.drawPath(dimPath, dimPaint)

        // Ngoac 4 goc
        val len = minOf(30f * density, rect.width() / 4f, rect.height() / 4f)
        val r = 14f * density
        val corners = listOf(
            // x, y, huong ngang, huong doc
            floatArrayOf(rect.left, rect.top, 1f, 1f),
            floatArrayOf(rect.right, rect.top, -1f, 1f),
            floatArrayOf(rect.left, rect.bottom, 1f, -1f),
            floatArrayOf(rect.right, rect.bottom, -1f, -1f)
        )
        for ((cx, cy, dx, dy) in corners) {
            val path = Path().apply {
                moveTo(cx + dx * len, cy)
                lineTo(cx + dx * r, cy)
                quadTo(cx, cy, cx, cy + dy * r)
                lineTo(cx, cy + dy * len)
            }
            canvas.drawPath(path, bracketPaint)
        }

        // Nhan ti le o goc tren trai, nam tren mep khung
        if (label.isNotEmpty()) {
            val padH = 10f * density
            val padV = 5f * density
            val textW = labelTextPaint.measureText(label)
            val textH = labelTextPaint.fontMetrics.let { it.descent - it.ascent }
            val bg = RectF(
                rect.left,
                rect.top - textH - padV * 2 - 8f * density,
                rect.left + textW + padH * 2,
                rect.top - 8f * density
            )
            if (bg.top < 8f * density) {
                val shift = 8f * density - bg.top
                bg.top += shift
                bg.bottom += shift
            }
            canvas.drawRoundRect(bg, bg.height() / 2f, bg.height() / 2f, labelBgPaint)
            canvas.drawText(
                label,
                bg.left + padH,
                bg.bottom - padV - labelTextPaint.fontMetrics.descent,
                labelTextPaint
            )
        }
    }
}
