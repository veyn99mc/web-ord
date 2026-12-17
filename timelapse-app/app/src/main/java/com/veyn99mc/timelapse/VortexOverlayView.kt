package com.veyn99mc.timelapse

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Lop phu Quay Xoay kieu app doi thu: khung camera day du (4:3) hien ro
 * nhung bi lam toi, ben trong la khung ngang 16:9 sang ro co dau ngoac goc
 * xoay truc tiep. Khung ngang la vung crop se xuat ra video: kich thuoc lon
 * nhat ma duong cheo van nam trong canh ngan cua khung nguon, nen xoay o
 * goc nao cung du hinh, khong lo goc den, khong meo.
 *
 * [displayAspect] = ti le rong/cao cua khung hien thi (sau rotation).
 * [angleDeg] = goc xoay cua NOI DUNG video xuat ra (duong = theo chieu kim
 * dong ho). Cua so crop trong khung nguon xoay nguoc lai (-angleDeg) de noi
 * dung ben trong xoay dung chieu do, khop voi VortexTranscoder.
 */
class VortexOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var displayAspect: Float = 0.75f
        set(value) {
            if (value > 0f) {
                field = value
                invalidate()
            }
        }

    var angleDeg: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    private val dimPaint = Paint().apply {
        color = Color.argb(165, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint().apply {
        color = Color.argb(200, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * resources.displayMetrics.density
        isAntiAlias = true
    }
    private val bracketPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3.5f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        isAntiAlias = true
    }
    private val dimPath = Path()
    private val rectPath = Path()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return

        // Vung preview thuc te (FIT_CENTER letterbox theo displayAspect)
        val fitW: Float
        val fitH: Float
        if (viewW / viewH > displayAspect) {
            fitH = viewH
            fitW = viewH * displayAspect
        } else {
            fitW = viewW
            fitH = viewW / displayAspect
        }
        val cx = viewW / 2f
        val cy = viewH / 2f

        // Khung crop ngang 16:9 lon nhat xoay duoc moi goc trong khung nguon:
        // duong cheo khung crop = canh ngan khung nguon.
        // cropW = minDim / sqrt(1 + (9/16)^2), cropH = cropW * 9/16
        val minDim = min(fitW, fitH)
        val cropW = minDim / sqrt(1f + (9f / 16f) * (9f / 16f))
        val cropH = cropW * 9f / 16f
        val hw = cropW / 2f
        val hh = cropH / 2f

        // Toa do 4 goc khung crop sau khi xoay -angleDeg (canvas y huong xuong,
        // rotate duong = theo chieu kim dong ho; cua so crop xoay nguoc noi dung)
        val rad = Math.toRadians((-angleDeg).toDouble())
        val c = kotlin.math.cos(rad).toFloat()
        val s = kotlin.math.sin(rad).toFloat()
        val corners = arrayOf(
            floatArrayOf(-hw, -hh), floatArrayOf(hw, -hh),
            floatArrayOf(hw, hh), floatArrayOf(-hw, hh)
        )
        rectPath.reset()
        corners.forEachIndexed { i, p ->
            val x = cx + c * p[0] - s * p[1]
            val y = cy + s * p[0] + c * p[1]
            if (i == 0) rectPath.moveTo(x, y) else rectPath.lineTo(x, y)
        }
        rectPath.close()

        // Lam toi moi thu ngoai khung crop (ke ca vung letterbox)
        dimPath.reset()
        dimPath.fillType = Path.FillType.EVEN_ODD
        dimPath.addRect(0f, 0f, viewW, viewH, Path.Direction.CW)
        dimPath.addPath(rectPath)
        canvas.drawPath(dimPath, dimPaint)

        // Vien khung crop
        canvas.drawPath(rectPath, strokePaint)

        // Dau ngoac 4 goc
        val bracketLen = min(30f * resources.displayMetrics.density, cropW / 4f)
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(-angleDeg)
        // Moi goc: hai doan thang doc theo hai canh ke
        val xs = floatArrayOf(-hw, hw, hw, -hw)
        val ys = floatArrayOf(-hh, -hh, hh, hh)
        val dxs = floatArrayOf(1f, -1f, -1f, 1f)
        val dys = floatArrayOf(1f, 1f, -1f, -1f)
        for (i in 0 until 4) {
            canvas.drawLine(xs[i], ys[i], xs[i] + dxs[i] * bracketLen, ys[i], bracketPaint)
            canvas.drawLine(xs[i], ys[i], xs[i], ys[i] + dys[i] * bracketLen, bracketPaint)
        }
        canvas.restore()
    }
}
