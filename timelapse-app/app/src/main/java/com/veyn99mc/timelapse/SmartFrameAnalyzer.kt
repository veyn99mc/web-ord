package com.veyn99mc.timelapse

import android.graphics.RectF
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Phan tich khung hinh truc tiep de goi y mot khung crop "dep" kieu
 * OPPO AI framing, bang heuristic tren anh thu nho (khong ML Kit):
 *
 * 1. Thu nho khung YUV ve luoi ~96 cot, tinh ban do saliency tung o:
 *    - bien (edge) tu gradient luma: chi tiet/canh vat noi bat
 *    - tuong phan cuc bo: lech khoi trung binh vung xung quanh
 *    - do bao hoa mau: khoang cach chroma U/V khoi 128
 *    - trong so gan tam khung (chu the thuong o giua)
 * 2. Sinh khung ung vien (ti le 4:3, 3:4, 16:9, 9:16, 1:1; kich thuoc
 *    45-85% khung; vi tri tren luoi), cham diem tung khung:
 *    - mat do saliency ben trong (integral image, nhanh)
 *    - tam saliency nam gan diem vang 1/3
 *    - duong chan troi (hang bien ngang manh) nam o 1/3 tren/duoi khung
 *    - phat khung cat ngang vung bien manh o mep (cat dut chu the)
 *    - thuong khung lon hon mot chut (giu nhieu canh, it crop qua tay)
 * 3. Tra khung tot nhat dang toa do chuan hoa 0..1 theo huong hien thi
 *    (da xoay theo rotationDegrees), kem nhan ti le va diem so.
 *
 * Chay tren executor nen, throttle ~5 lan/giay, STRATEGY_KEEP_ONLY_LATEST
 * o phia CameraX nen preview khong bi giat.
 */
class SmartFrameAnalyzer(
    private val onSuggestion: (Suggestion) -> Unit
) : ImageAnalysis.Analyzer {

    data class Suggestion(
        val rect: RectF, // chuan hoa 0..1 theo huong hien thi
        val aspectLabel: String,
        val score: Float
    )

    private var lastAnalyzeMs = 0L

    override fun analyze(image: ImageProxy) {
        try {
            val now = System.currentTimeMillis()
            if (now - lastAnalyzeMs < THROTTLE_MS) return
            lastAnalyzeMs = now
            val suggestion = analyzeFrame(image) ?: return
            onSuggestion(suggestion)
        } catch (_: Exception) {
            // Bo qua khung loi, khung sau phan tich tiep
        } finally {
            image.close()
        }
    }

    private fun analyzeFrame(image: ImageProxy): Suggestion? {
        val rotation = image.imageInfo.rotationDegrees
        val srcW = image.width
        val srcH = image.height
        if (srcW < 32 || srcH < 32) return null
        val orientedW = if (rotation == 90 || rotation == 270) srcH else srcW
        val orientedH = if (rotation == 90 || rotation == 270) srcW else srcH

        // Luoi phan tich: ~96 cot theo chieu ngang hien thi
        val gw = GRID_W
        val gh = max(24, (GRID_W.toFloat() * orientedH / orientedW).toInt())
        val luma = FloatArray(gw * gh)
        val sat = FloatArray(gw * gh)

        val yPlane = image.planes[0]
        val uPlane = image.planes.getOrNull(1)
        val vPlane = image.planes.getOrNull(2)
        val yBuf = yPlane.buffer
        val uBuf = uPlane?.buffer
        val vBuf = vPlane?.buffer

        // Lay mau theo toa do hien thi -> doi nguoc ve toa do cam bien
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                val nx = (gx + 0.5f) / gw
                val ny = (gy + 0.5f) / gh
                val (sx, sy) = when (rotation) {
                    90 -> ny to (1f - nx)
                    180 -> (1f - nx) to (1f - ny)
                    270 -> (1f - ny) to nx
                    else -> nx to ny
                }
                val px = (sx * (srcW - 1)).toInt().coerceIn(0, srcW - 1)
                val py = (sy * (srcH - 1)).toInt().coerceIn(0, srcH - 1)
                val yi = py * yPlane.rowStride + px * yPlane.pixelStride
                luma[gy * gw + gx] =
                    if (yi in 0 until yBuf.capacity()) (yBuf.get(yi).toInt() and 0xFF) / 255f else 0f
                if (uBuf != null && vBuf != null && uPlane != null && vPlane != null) {
                    val cx = px / 2
                    val cy = py / 2
                    val ui = cy * uPlane.rowStride + cx * uPlane.pixelStride
                    val vi = cy * vPlane.rowStride + cx * vPlane.pixelStride
                    if (ui in 0 until uBuf.capacity() && vi in 0 until vBuf.capacity()) {
                        val du = (uBuf.get(ui).toInt() and 0xFF) - 128
                        val dv = (vBuf.get(vi).toInt() and 0xFF) - 128
                        sat[gy * gw + gx] = min(1f, sqrt((du * du + dv * dv).toFloat()) / 110f)
                    }
                }
            }
        }

        // Ban do saliency
        val sal = FloatArray(gw * gh)
        // Trung binh cuc bo bang integral image cua luma
        val lumaIntegral = integral(luma, gw, gh)
        for (y in 0 until gh) {
            for (x in 0 until gw) {
                val i = y * gw + x
                val xl = luma[y * gw + max(0, x - 1)]
                val xr = luma[y * gw + min(gw - 1, x + 1)]
                val yu = luma[max(0, y - 1) * gw + x]
                val yd = luma[min(gh - 1, y + 1) * gw + x]
                val edge = min(1f, (abs(xr - xl) + abs(yd - yu)) * 2.2f)
                val localMean = boxMean(lumaIntegral, gw, gh, x - 4, y - 4, x + 5, y + 5)
                val contrast = min(1f, abs(luma[i] - localMean) * 3.2f)
                // Trong so gan tam: chu the thuong khong nam sat mep
                val dxn = (x + 0.5f) / gw - 0.5f
                val dyn = (y + 0.5f) / gh - 0.5f
                val centerW = 0.55f + 0.45f * exp(-(dxn * dxn + dyn * dyn) / 0.16f)
                sal[i] = (0.52f * edge + 0.30f * contrast + 0.34f * sat[i]) * centerW
            }
        }
        val salIntegral = integral(sal, gw, gh)
        // Tong saliency co trong so toa do, de tinh tam saliency trong khung
        val salX = FloatArray(gw * gh) { sal[it] * ((it % gw) + 0.5f) / gw }
        val salY = FloatArray(gw * gh) { sal[it] * ((it / gw) + 0.5f) / gh }
        val salXIntegral = integral(salX, gw, gh)
        val salYIntegral = integral(salY, gw, gh)

        // Duong chan troi: hang co bien ngang (gradient doc) manh va dai
        val horizonY = detectHorizon(luma, gw, gh)

        // Sinh va cham khung ung vien
        val frameAspect = orientedW.toFloat() / orientedH.toFloat()
        var best: Suggestion? = null
        var bestScore = -Float.MAX_VALUE
        for ((aspect, label) in ASPECTS) {
            for (sizeFrac in SIZE_FRACS) {
                // sizeFrac = ti le dien tich khung so voi khung goc
                var wFrac = sqrt(sizeFrac * aspect / frameAspect)
                var hFrac = wFrac * frameAspect / aspect
                if (wFrac > 0.97f) { hFrac *= 0.97f / wFrac; wFrac = 0.97f }
                if (hFrac > 0.97f) { wFrac *= 0.97f / hFrac; hFrac = 0.97f }
                if (wFrac < 0.30f || hFrac < 0.30f) continue
                val stepsX = 7
                val stepsY = 7
                for (sy in 0..stepsY) {
                    for (sx in 0..stepsX) {
                        val left = (1f - wFrac) * sx / stepsX
                        val top = (1f - hFrac) * sy / stepsY
                        val score = scoreCandidate(
                            left, top, wFrac, hFrac,
                            salIntegral, salXIntegral, salYIntegral,
                            sal, gw, gh, horizonY
                        )
                        if (score > bestScore) {
                            bestScore = score
                            best = Suggestion(
                                RectF(left, top, left + wFrac, top + hFrac),
                                label, score
                            )
                        }
                    }
                }
            }
        }
        return best
    }

    private fun scoreCandidate(
        left: Float, top: Float, wFrac: Float, hFrac: Float,
        salIntegral: FloatArray, salXIntegral: FloatArray, salYIntegral: FloatArray,
        sal: FloatArray, gw: Int, gh: Int, horizonY: Float
    ): Float {
        val x0 = (left * gw).toInt().coerceIn(0, gw - 1)
        val y0 = (top * gh).toInt().coerceIn(0, gh - 1)
        val x1 = ((left + wFrac) * gw).toInt().coerceIn(x0 + 1, gw)
        val y1 = ((top + hFrac) * gh).toInt().coerceIn(y0 + 1, gh)
        val areaCells = (x1 - x0) * (y1 - y0)
        val salSum = boxSum(salIntegral, gw, x0, y0, x1, y1)
        val density = salSum / areaCells

        // Tam saliency trong khung -> thuong gan diem vang 1/3
        var thirdsBonus = 0f
        if (salSum > 0.001f) {
            val cx = boxSum(salXIntegral, gw, x0, y0, x1, y1) / salSum
            val cy = boxSum(salYIntegral, gw, x0, y0, x1, y1) / salSum
            val rx = (cx - left) / wFrac
            val ry = (cy - top) / hFrac
            val tx = min(abs(rx - 1f / 3f), abs(rx - 2f / 3f))
            val ty = min(abs(ry - 1f / 3f), abs(ry - 2f / 3f))
            thirdsBonus = 0.16f * exp(-(tx * tx + ty * ty) / 0.045f)
            // Tam saliency sat mep khung: chu the bi cat -> phat
            val edgeDist = min(min(rx, 1f - rx), min(ry, 1f - ry))
            if (edgeDist < 0.10f) thirdsBonus -= 0.10f * (0.10f - edgeDist) / 0.10f
        }

        // Chan troi nam o 1/3 tren hoac duoi khung thi dep
        var horizonBonus = 0f
        if (horizonY >= 0f && horizonY in top..(top + hFrac)) {
            val ry = (horizonY - top) / hFrac
            val d = min(abs(ry - 1f / 3f), abs(ry - 2f / 3f))
            horizonBonus = 0.14f * exp(-d * d / 0.02f)
            // Chan troi chia doi khung dung giua: tru diem nhe
            if (abs(ry - 0.5f) < 0.06f) horizonBonus -= 0.05f
        }

        // Phat cat ngang vung saliency manh o mep khung (cat dut chu the),
        // tru mep trung voi mep khung goc (khong cat gi ca)
        var borderPenalty = 0f
        var borderCount = 0
        if (left > 0.02f) {
            for (y in y0 until y1) { borderPenalty += sal[y * gw + x0]; borderCount++ }
        }
        if (left + wFrac < 0.98f) {
            for (y in y0 until y1) { borderPenalty += sal[y * gw + (x1 - 1)]; borderCount++ }
        }
        if (top > 0.02f) {
            for (x in x0 until x1) { borderPenalty += sal[y0 * gw + x]; borderCount++ }
        }
        if (top + hFrac < 0.98f) {
            for (x in x0 until x1) { borderPenalty += sal[(y1 - 1) * gw + x]; borderCount++ }
        }
        if (borderCount > 0) borderPenalty = borderPenalty / borderCount * 0.35f

        // Thuong khung lon: giu nhieu canh, tranh crop qua tay vao chi tiet
        val sizeBonus = 0.10f * sqrt(wFrac * hFrac)

        return density * 1.6f + thirdsBonus + horizonBonus + sizeBonus - borderPenalty
    }

    /** Tra vi tri chan troi chuan hoa 0..1, hoac -1 neu khong ro. */
    private fun detectHorizon(luma: FloatArray, gw: Int, gh: Int): Float {
        var bestRow = -1
        var bestStrength = 0f
        for (y in 2 until gh - 2) {
            var sum = 0f
            var strong = 0
            for (x in 0 until gw) {
                val g = abs(luma[(y + 1) * gw + x] - luma[(y - 1) * gw + x])
                sum += g
                if (g > 0.16f) strong++
            }
            // Chan troi that: bien ngang keo dai gan het chieu ngang
            val coverage = strong.toFloat() / gw
            val strength = (sum / gw) * coverage
            // Bo qua sat mep tren/duoi (thuong la vat gan may)
            val ny = (y + 0.5f) / gh
            if (ny in 0.12f..0.88f && coverage > 0.45f && strength > bestStrength) {
                bestStrength = strength
                bestRow = y
            }
        }
        return if (bestRow >= 0 && bestStrength > 0.035f) (bestRow + 0.5f) / gh else -1f
    }

    private fun integral(src: FloatArray, gw: Int, gh: Int): FloatArray {
        val out = FloatArray((gw + 1) * (gh + 1))
        for (y in 0 until gh) {
            var rowSum = 0f
            for (x in 0 until gw) {
                rowSum += src[y * gw + x]
                out[(y + 1) * (gw + 1) + (x + 1)] =
                    out[y * (gw + 1) + (x + 1)] + rowSum
            }
        }
        return out
    }

    private fun boxSum(
        integral: FloatArray, gw: Int,
        x0: Int, y0: Int, x1: Int, y1: Int
    ): Float {
        val stride = gw + 1
        return integral[y1 * stride + x1] - integral[y0 * stride + x1] -
            integral[y1 * stride + x0] + integral[y0 * stride + x0]
    }

    private fun boxMean(
        integral: FloatArray, gw: Int, gh: Int,
        x0: Int, y0: Int, x1: Int, y1: Int
    ): Float {
        val cx0 = x0.coerceIn(0, gw)
        val cy0 = y0.coerceIn(0, gh)
        val cx1 = x1.coerceIn(cx0 + 1, gw)
        val cy1 = y1.coerceIn(cy0 + 1, gh)
        return boxSum(integral, gw, cx0, cy0, cx1, cy1) / ((cx1 - cx0) * (cy1 - cy0))
    }

    companion object {
        private const val GRID_W = 96
        private const val THROTTLE_MS = 180L
        private val ASPECTS = listOf(
            4f / 3f to "4:3",
            3f / 4f to "3:4",
            16f / 9f to "16:9",
            9f / 16f to "9:16",
            1f to "1:1"
        )
        private val SIZE_FRACS = listOf(0.45f, 0.58f, 0.72f, 0.85f)
    }
}
