package com.veyn99mc.timelapse

import android.graphics.Bitmap
import android.graphics.ColorMatrix
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 3 LUT mau cong dong chuong nhat, mo phong bang duong cong tone +
 * split-tone + bao hoa chon loc (khong phai file .cube thuong mai goc):
 *
 * 1. TEAL_ORANGE - look dien anh blockbuster: bong do ngả teal/xanh
 *    ngoc, vung sang va da am cam. LUT pho bien nhat the gioi.
 * 2. PORTRA - mo phong phim Kodak Portra 400: am, highlight mem,
 *    tuong phan diu, da pastel. Hop gu mau mem nhe cua nguoi dung.
 * 3. FUJI - mo phong phim Fuji: xanh la ngả lanh/teal, den mo phai
 *    (faded), mau pastel travel/street.
 *
 * Preview dung ColorMatrix gan dung; anh chup ap dung day du tung pixel.
 */
enum class ColorGrade(val label: String) {
    NONE("Gốc"),
    TEAL_ORANGE("Teal&Orange"),
    PORTRA("Portra"),
    FUJI("Fuji");

    /** Ma tran mau gan dung cho preview truc tiep. */
    fun previewMatrix(): ColorMatrix? = when (this) {
        NONE -> null
        TEAL_ORANGE -> ColorMatrix(
            floatArrayOf(
                1.08f, -0.04f, -0.04f, 0f, 6f,
                -0.02f, 1.02f, 0.02f, 0f, 2f,
                -0.06f, 0.06f, 1.10f, 0f, 10f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        PORTRA -> ColorMatrix(
            floatArrayOf(
                1.04f, 0.02f, -0.02f, 0f, 10f,
                0.01f, 1.00f, 0.00f, 0f, 7f,
                -0.03f, 0.00f, 0.94f, 0f, 4f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        FUJI -> ColorMatrix(
            floatArrayOf(
                0.98f, 0.00f, 0.02f, 0f, 8f,
                0.00f, 1.03f, 0.02f, 0f, 7f,
                0.02f, 0.04f, 1.02f, 0f, 10f,
                0f, 0f, 0f, 1f, 0f
            )
        )
    }

    /** Ap dung grade day du len bitmap, tra bitmap moi (hoac chinh no neu NONE). */
    fun apply(src: Bitmap): Bitmap {
        if (this == NONE) return src
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val p = pixels[i]
            var r = ((p shr 16) and 0xFF) / 255f
            var g = ((p shr 8) and 0xFF) / 255f
            var b = (p and 0xFF) / 255f
            val lum = 0.299f * r + 0.587f * g + 0.114f * b
            when (this) {
                TEAL_ORANGE -> {
                    // Tuong phan S nhe
                    r = sCurve(r, 0.16f); g = sCurve(g, 0.16f); b = sCurve(b, 0.16f)
                    val shadow = (1f - lum) * (1f - lum)
                    val high = lum * lum
                    // Bong do -> teal, vung sang -> am cam
                    r += -0.05f * shadow + 0.045f * high
                    g += 0.035f * shadow + 0.010f * high
                    b += 0.065f * shadow - 0.045f * high
                    val sat = saturation(r, g, b, 1.14f)
                    r = sat[0]; g = sat[1]; b = sat[2]
                }
                PORTRA -> {
                    // Nang den nhe, highlight mem, tuong phan diu
                    r = liftSoft(r, 0.045f); g = liftSoft(g, 0.040f); b = liftSoft(b, 0.030f)
                    // Am tong the, da pastel
                    r *= 1.045f; g *= 1.005f; b *= 0.945f
                    val sat = saturation(r, g, b, 0.92f)
                    r = sat[0]; g = sat[1]; b = sat[2]
                    // Xanh la diu lai (dac trung Portra)
                    if (g > r && g > b) { g *= 0.97f; r += 0.012f }
                }
                FUJI -> {
                    // Den phai (faded), highlight mem
                    r = liftSoft(r, 0.075f); g = liftSoft(g, 0.075f); b = liftSoft(b, 0.080f)
                    // Xanh la ngả lanh teal
                    if (g >= r && g >= b) { b += 0.035f; r -= 0.015f }
                    // Bong do hoi lanh
                    val shadow = (1f - lum) * (1f - lum)
                    b += 0.025f * shadow; r -= 0.015f * shadow
                    val sat = saturation(r, g, b, 0.90f)
                    r = sat[0]; g = sat[1]; b = sat[2]
                }
                NONE -> Unit
            }
            val ri = (clamp01(r) * 255f).toInt()
            val gi = (clamp01(g) * 255f).toInt()
            val bi = (clamp01(b) * 255f).toInt()
            pixels[i] = (p and 0xFF000000.toInt()) or (ri shl 16) or (gi shl 8) or bi
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun clamp01(v: Float) = min(1f, max(0f, v))

    /** Duong cong chu S: tang tuong phan giua, giu dau cuoi. */
    private fun sCurve(v: Float, amount: Float): Float {
        val x = clamp01(v)
        val s = x * x * (3f - 2f * x)
        return x + (s - x) * amount * 2f
    }

    /** Nang diem den + mem highlight kieu phim. */
    private fun liftSoft(v: Float, lift: Float): Float {
        val x = clamp01(v)
        val lifted = lift + x * (1f - lift)
        // Nen highlight mem: tren 0.8 keo lai nhe
        return if (lifted > 0.8f) {
            0.8f + (lifted - 0.8f).pow(1.25f) * 0.92f
        } else lifted
    }

    private fun saturation(r: Float, g: Float, b: Float, factor: Float): FloatArray {
        val lum = 0.299f * r + 0.587f * g + 0.114f * b
        return floatArrayOf(
            lum + (r - lum) * factor,
            lum + (g - lum) * factor,
            lum + (b - lum) * factor
        )
    }
}
