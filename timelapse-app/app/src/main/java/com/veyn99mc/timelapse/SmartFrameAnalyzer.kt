package com.veyn99mc.timelapse

import android.graphics.RectF
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.objects.DetectedObject
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.ObjectDetector
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Engine bo cuc "Khung Dep" v1.12: hoc cac quy tac chup anh kinh dien
 * truoc khi nhoi model AI (theo yeu cau nguoi dung). Khong ML Kit,
 * heuristic tren luoi anh thu nho ~96 cot, throttle ~5 lan/giay.
 *
 * Buoc 1 - Trich dac trung canh:
 *  - Ban do saliency (bien + tuong phan cuc bo + bao hoa mau + gan tam)
 *  - Tam saliency + do tap trung chu the (chu the don manh hay tan man)
 *  - Duong thang manh bang Hough-lite tren luoi: ngang, doc, cheo \ va /
 *    (chieu phoi canh theo tung huong, lay duong manh nhat moi huong)
 *  - Do doi xung trai-phai va tren-duoi (tuong quan guong, tim truc tot)
 *  - Duong chan troi (hang bien ngang dai)
 *  - Khoang trong: ti le vung sach (saliency thap) quanh chu the
 *
 * Buoc 2 - Cham khung ung vien theo TUNG quy tac bo cuc, chon cap
 * (khung + quy tac) diem cao nhat. Quy tac chi thang khi dac trung
 * canh that su manh (gate theo cuong do), mac dinh la 1/3:
 *  - 1/3          : tam saliency gan giao diem 1/3
 *  - Diem vang    : tam saliency gan diem ti le vang 0,382 / 0,618
 *  - Trung tam    : chu the don tap trung nam giua khung
 *  - Doi xung     : khung can theo truc doi xung cua canh
 *  - Duong dan    : duong thang manh huong vao trong khung, dan mat
 *                   toi chu the (duong, loi di, hang cay, lan can...)
 *  - Duong cheo   : duong cheo manh chay gan goc-toi-goc trong khung
 *  - Khoang trong : chu the nho, xung quanh sach, nhieu khong gian tho
 *  - Chan troi    : khung ngang, chan troi nam o 1/3 tren/duoi
 *  - Khung trong khung: vien bien manh bao quanh mep khung (cua, vom,
 *                   nhanh cay tao khung tu nhien) - thuong khi mep khung
 *                   trung vung bien manh lien tuc
 *
 * Nhan hien tren preview: "Khung dep · <quy tac> · <ti le>".
 */
class SmartFrameAnalyzer(
    private val onSuggestion: (Suggestion) -> Unit
) : ImageAnalysis.Analyzer {

    data class Suggestion(
        val rect: RectF, // chuan hoa 0..1 theo huong hien thi
        val aspectLabel: String,
        val ruleLabel: String,
        val score: Float
    )

    /** Duong thang manh: diem (x,y) chuan hoa + huong (dx,dy) don vi + cuong do 0..1 */
    private data class Line(val x: Float, val y: Float, val dx: Float, val dy: Float, val strength: Float)

    private class Scene(
        val gw: Int, val gh: Int,
        val sal: FloatArray,
        val salIntegral: FloatArray,
        val salXIntegral: FloatArray,
        val salYIntegral: FloatArray,
        val edgeIntegral: FloatArray,
        val centroidX: Float, val centroidY: Float, // tam saliency toan canh
        val concentration: Float, // 0..1 chu the tap trung
        val cleanRatio: Float, // 0..1 ti le vung sach
        val horizonY: Float,
        val symAxisX: Float, val symScoreX: Float, // truc doi xung doc
        val symAxisY: Float, val symScoreY: Float, // truc doi xung ngang
        val lines: List<Line>,
        val diagStrength: Float,
        // Chan dung: vung da (skin-tone) xap xi nguoi/face khi chua co ML
        val skinRatio: Float,
        val skinCx: Float, val skinCy: Float,
        val skinTop: Float,
        val personTop: Float, val personBottom: Float,
        val facingDir: Int, // -1 nhin trai, 0 khong ro, 1 nhin phai
        val facingConf: Float,
        // ML Kit (v1.13): box chuan hoa 0..1 theo huong hien thi
        val mlFace: RectF?,
        val mlEulerY: Float,
        val mlObjects: List<RectF>
    )

    private var lastAnalyzeMs = 0L

    // --- ML Kit bundled (face + object), chay async, drop khung khi ban ---
    private val faceDetector: FaceDetector? by lazy {
        try {
            FaceDetection.getClient(
                FaceDetectorOptions.Builder()
                    .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                    .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                    .setMinFaceSize(0.08f)
                    .build()
            )
        } catch (_: Exception) { null }
    }
    private val objectDetector: ObjectDetector? by lazy {
        try {
            ObjectDetection.getClient(
                ObjectDetectorOptions.Builder()
                    .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
                    .enableMultipleObjects()
                    .enableClassification()
                    .build()
            )
        } catch (_: Exception) { null }
    }
    @Volatile private var mlFaceBox: RectF? = null
    @Volatile private var mlEulerY = 0f
    @Volatile private var mlObjectBoxes: List<RectF> = emptyList()
    @Volatile private var mlUpdatedMs = 0L
    @Volatile private var faceBusy = false
    @Volatile private var objectBusy = false
    private var lastFaceMs = 0L
    private var lastObjectMs = 0L

    override fun analyze(image: ImageProxy) {
        var handedToMl = false
        try {
            val now = System.currentTimeMillis()
            if (now - lastAnalyzeMs >= THROTTLE_MS) {
                lastAnalyzeMs = now
                analyzeFrame(image)?.let { onSuggestion(it) }
            }
            // ML Kit: mat ~10fps, vat the ~5fps, chi khi detector ranh
            val media = image.image
            if (media != null) {
                val rotation = image.imageInfo.rotationDegrees
                val orientedW = if (rotation == 90 || rotation == 270) image.height else image.width
                val orientedH = if (rotation == 90 || rotation == 270) image.width else image.height
                val wantFace = faceDetector != null && !faceBusy && now - lastFaceMs >= 100
                val wantObject = objectDetector != null && !objectBusy && now - lastObjectMs >= 200
                if (wantFace || wantObject) {
                    val input = InputImage.fromMediaImage(media, rotation)
                    var pending = 0
                    if (wantFace) {
                        faceBusy = true; lastFaceMs = now; pending++
                        faceDetector!!.process(input)
                            .addOnSuccessListener { faces ->
                                val f = faces.maxByOrNull {
                                    it.boundingBox.width() * it.boundingBox.height()
                                }
                                if (f != null) {
                                    mlFaceBox = normBox(f.boundingBox, orientedW, orientedH)
                                    mlEulerY = f.headEulerAngleY
                                } else {
                                    mlFaceBox = null; mlEulerY = 0f
                                }
                                mlUpdatedMs = System.currentTimeMillis()
                            }
                            .addOnCompleteListener {
                                faceBusy = false
                                if (--pending == 0) image.close()
                            }
                    }
                    if (wantObject) {
                        objectBusy = true; lastObjectMs = now; pending++
                        objectDetector!!.process(input)
                            .addOnSuccessListener { objects: List<DetectedObject> ->
                                mlObjectBoxes = objects
                                    .sortedByDescending {
                                        it.boundingBox.width() * it.boundingBox.height()
                                    }
                                    .take(5)
                                    .map { normBox(it.boundingBox, orientedW, orientedH) }
                                mlUpdatedMs = System.currentTimeMillis()
                            }
                            .addOnCompleteListener {
                                objectBusy = false
                                if (--pending == 0) image.close()
                            }
                    }
                    handedToMl = pending > 0
                }
            }
        } catch (_: Exception) {
            // Bo qua khung loi, khung sau phan tich tiep
        } finally {
            if (!handedToMl) image.close()
        }
    }

    private fun normBox(box: android.graphics.Rect, w: Int, h: Int): RectF = RectF(
        (box.left.toFloat() / w).coerceIn(0f, 1f),
        (box.top.toFloat() / h).coerceIn(0f, 1f),
        (box.right.toFloat() / w).coerceIn(0f, 1f),
        (box.bottom.toFloat() / h).coerceIn(0f, 1f)
    )

    private fun analyzeFrame(image: ImageProxy): Suggestion? {
        val rotation = image.imageInfo.rotationDegrees
        val srcW = image.width
        val srcH = image.height
        if (srcW < 32 || srcH < 32) return null
        val orientedW = if (rotation == 90 || rotation == 270) srcH else srcW
        val orientedH = if (rotation == 90 || rotation == 270) srcW else srcH

        val gw = GRID_W
        val gh = max(24, (GRID_W.toFloat() * orientedH / orientedW).toInt())
        val luma = FloatArray(gw * gh)
        val sat = FloatArray(gw * gh)
        val skin = FloatArray(gw * gh)

        val yPlane = image.planes[0]
        val uPlane = image.planes.getOrNull(1)
        val vPlane = image.planes.getOrNull(2)
        val yBuf = yPlane.buffer
        val uBuf = uPlane?.buffer
        val vBuf = vPlane?.buffer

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
                        // Skin-tone theo Cb/Cr kinh dien: Cr 133-173, Cb 77-127, Cr>Cb
                        val cb = du + 128
                        val cr = dv + 128
                        val yv = luma[gy * gw + gx]
                        if (yv > 0.25f && cr in 133..173 && cb in 77..127 && cr > cb) {
                            skin[gy * gw + gx] = 1f
                        }
                    }
                }
            }
        }

        val scene = buildScene(luma, sat, skin, gw, gh)

        val frameAspect = orientedW.toFloat() / orientedH.toFloat()
        var best: Suggestion? = null
        var bestScore = -Float.MAX_VALUE
        for ((aspect, label) in ASPECTS) {
            for (sizeFrac in SIZE_FRACS) {
                var wFrac = sqrt(sizeFrac * aspect / frameAspect)
                var hFrac = wFrac * frameAspect / aspect
                if (wFrac > 0.97f) { hFrac *= 0.97f / wFrac; wFrac = 0.97f }
                if (hFrac > 0.97f) { wFrac *= 0.97f / hFrac; hFrac = 0.97f }
                if (wFrac < 0.28f || hFrac < 0.28f) continue
                val steps = 8
                for (sy in 0..steps) {
                    for (sx in 0..steps) {
                        val left = (1f - wFrac) * sx / steps
                        val top = (1f - hFrac) * sy / steps
                        val (score, rule) = scoreCandidate(scene, left, top, wFrac, hFrac, aspect)
                        if (score > bestScore) {
                            bestScore = score
                            best = Suggestion(
                                RectF(left, top, left + wFrac, top + hFrac),
                                label, rule, score
                            )
                        }
                    }
                }
            }
        }
        val b = best ?: return null
        val mlUsed = scene.mlFace != null || scene.mlObjects.isNotEmpty()
        return if (mlUsed && !b.ruleLabel.contains("AI")) {
            b.copy(ruleLabel = b.ruleLabel + " · AI")
        } else b
    }

    // ------------------------------------------------------------------
    // Trich dac trung canh
    // ------------------------------------------------------------------

    private fun buildScene(luma: FloatArray, sat: FloatArray, skin: FloatArray, gw: Int, gh: Int): Scene {
        val sal = FloatArray(gw * gh)
        val edgeMag = FloatArray(gw * gh)
        val gradX = FloatArray(gw * gh)
        val gradY = FloatArray(gw * gh)
        val lumaIntegral = integral(luma, gw, gh)
        for (y in 0 until gh) {
            for (x in 0 until gw) {
                val i = y * gw + x
                val gx = luma[y * gw + min(gw - 1, x + 1)] - luma[y * gw + max(0, x - 1)]
                val gy = luma[min(gh - 1, y + 1) * gw + x] - luma[max(0, y - 1) * gw + x]
                gradX[i] = gx; gradY[i] = gy
                val edge = min(1f, (abs(gx) + abs(gy)) * 2.2f)
                edgeMag[i] = edge
                val localMean = boxMean(lumaIntegral, gw, gh, x - 4, y - 4, x + 5, y + 5)
                val contrast = min(1f, abs(luma[i] - localMean) * 3.2f)
                val dxn = (x + 0.5f) / gw - 0.5f
                val dyn = (y + 0.5f) / gh - 0.5f
                val centerW = 0.55f + 0.45f * exp(-(dxn * dxn + dyn * dyn) / 0.16f)
                sal[i] = (0.52f * edge + 0.30f * contrast + 0.34f * sat[i]) * centerW
            }
        }
        val salIntegral = integral(sal, gw, gh)
        val salX = FloatArray(gw * gh) { sal[it] * ((it % gw) + 0.5f) / gw }
        val salY = FloatArray(gw * gh) { sal[it] * ((it / gw) + 0.5f) / gh }

        // Tam saliency + do tap trung: ti le saliency trong vung 30%x30%
        // quanh tam so voi tong; cao = chu the don ro rang
        val totalSal = boxSum(salIntegral, gw, 0, 0, gw, gh).coerceAtLeast(0.001f)
        val cx = boxSum(integral(salX, gw, gh), gw, 0, 0, gw, gh) / totalSal
        val cy = boxSum(integral(salY, gw, gh), gw, 0, 0, gw, gh) / totalSal
        val bx0 = ((cx - 0.15f) * gw).toInt().coerceIn(0, gw - 1)
        val by0 = ((cy - 0.15f) * gh).toInt().coerceIn(0, gh - 1)
        val bx1 = ((cx + 0.15f) * gw).toInt().coerceIn(bx0 + 1, gw)
        val by1 = ((cy + 0.15f) * gh).toInt().coerceIn(by0 + 1, gh)
        val concentration = (boxSum(salIntegral, gw, bx0, by0, bx1, by1) / totalSal)
            .coerceIn(0f, 1f)

        var clean = 0
        for (v in sal) if (v < 0.06f) clean++
        val cleanRatio = clean.toFloat() / sal.size

        val (symAxisX, symScoreX) = symmetry(luma, gw, gh, vertical = true)
        val (symAxisY, symScoreY) = symmetry(luma, gw, gh, vertical = false)
        val lines = detectLines(gradX, gradY, edgeMag, gw, gh)
        val diagStrength = lines
            .filter { abs(it.dx) > 0.35f && abs(it.dy) > 0.35f }
            .maxOfOrNull { it.strength } ?: 0f

        // --- Chan dung: cum da + than nguoi xap xi ---
        var skinCount = 0f; var skinSx = 0f; var skinSy = 0f
        var skinTopRow = gh; var skinBotRow = -1
        for (y in 0 until gh) for (x in 0 until gw) {
            val v = skin[y * gw + x]
            if (v > 0f) {
                skinCount += v
                skinSx += v * (x + 0.5f) / gw
                skinSy += v * (y + 0.5f) / gh
                if (y < skinTopRow) skinTopRow = y
                if (y > skinBotRow) skinBotRow = y
            }
        }
        val skinRatio = skinCount / (gw * gh)
        val skinCx = if (skinCount > 0f) skinSx / skinCount else 0.5f
        val skinCy = if (skinCount > 0f) skinSy / skinCount else 0.5f
        val skinTop = if (skinBotRow >= 0) skinTopRow.toFloat() / gh else 0f
        // Than nguoi: cot quanh cum da, hang nao co saliency manh
        var personTop = skinTop
        var personBottom = if (skinBotRow >= 0) (skinBotRow + 1).toFloat() / gh else 1f
        if (skinCount > 4f) {
            val colHalf = max(3, (0.16f * gw).toInt())
            val ccx = (skinCx * gw).toInt()
            var topRow = gh; var botRow = -1
            for (y in 0 until gh) {
                var mass = 0f
                for (x in max(0, ccx - colHalf)..min(gw - 1, ccx + colHalf)) {
                    mass += sal[y * gw + x]
                }
                if (mass / (2 * colHalf + 1) > 0.10f) {
                    if (y < topRow) topRow = y
                    if (y > botRow) botRow = y
                }
            }
            if (botRow > topRow) {
                personTop = min(personTop, topRow.toFloat() / gh)
                personBottom = max(personBottom, (botRow + 1).toFloat() / gh)
            }
        }
        // Huong nhin xap xi: bat doi xung khoi luong bien/da trai-phai
        // quanh cum da (mat nghien ve huong nhin thuong nhieu chi tiet hon).
        // Yeu, chi dung khi bat doi xung ro; chinh xac can ML face sau nay.
        var facingDir = 0
        var facingConf = 0f
        if (skinCount > 8f) {
            val ccx = (skinCx * gw).toInt()
            val r0 = max(0, skinTopRow - 2)
            val r1 = min(gh - 1, skinBotRow + 4)
            var leftMass = 0f; var rightMass = 0f
            for (y in r0..r1) {
                for (x in max(0, ccx - 14) until ccx) leftMass += sal[y * gw + x] + skin[y * gw + x]
                for (x in ccx..min(gw - 1, ccx + 14)) rightMass += sal[y * gw + x] + skin[y * gw + x]
            }
            val tot = leftMass + rightMass
            if (tot > 0.01f) {
                val asym = (rightMass - leftMass) / tot
                if (abs(asym) > 0.16f) {
                    facingDir = if (asym > 0f) 1 else -1
                    facingConf = min(1f, (abs(asym) - 0.16f) / 0.25f)
                }
            }
        }

        return Scene(
            gw, gh, sal, salIntegral,
            integral(salX, gw, gh), integral(salY, gw, gh),
            integral(edgeMag, gw, gh),
            cx, cy, concentration, cleanRatio,
            detectHorizon(luma, gw, gh),
            symAxisX, symScoreX, symAxisY, symScoreY,
            lines, diagStrength,
            skinRatio, skinCx, skinCy, skinTop,
            personTop, personBottom, facingDir, facingConf,
            if (System.currentTimeMillis() - mlUpdatedMs < 1200) mlFaceBox else null,
            mlEulerY,
            if (System.currentTimeMillis() - mlUpdatedMs < 1200) mlObjectBoxes else emptyList()
        )
    }

    /**
     * Do doi xung guong: thu truc quanh giua khung, tinh sai khac trung
     * binh giua hai nua guong tren luma. Tra (vi tri truc 0..1, diem 0..1).
     * Canh doi xung that (mat tien nha, cau, bong nuoc) diem cao.
     */
    private fun symmetry(luma: FloatArray, gw: Int, gh: Int, vertical: Boolean): Pair<Float, Float> {
        var bestAxis = 0.5f
        var bestScore = 0f
        val dim = if (vertical) gw else gh
        for (off in -6..6) {
            val axis = dim / 2 + off
            var diff = 0f
            var n = 0
            val step = 2 // lay mau cach 2 o cho nhanh
            if (vertical) {
                for (y in 0 until gh step step) {
                    for (d in 2 until min(axis, gw - axis) step step) {
                        diff += abs(luma[y * gw + axis - d] - luma[y * gw + axis + d])
                        n++
                    }
                }
            } else {
                for (x in 0 until gw step step) {
                    for (d in 2 until min(axis, gh - axis) step step) {
                        diff += abs(luma[(axis - d) * gw + x] - luma[(axis + d) * gw + x])
                        n++
                    }
                }
            }
            if (n == 0) continue
            // Sai khac trung binh ~0.05 = doi xung tot; ~0.25 = khong doi xung
            val score = (1f - (diff / n) / 0.25f).coerceIn(0f, 1f)
            if (score > bestScore) {
                bestScore = score
                bestAxis = axis.toFloat() / dim
            }
        }
        return bestAxis to bestScore
    }

    /**
     * Hough-lite: chieu bien manh theo 4 huong duong (ngang, doc, cheo
     * xuong \, cheo len /), moi huong lay duong tich luy manh nhat.
     * O bien chi tinh khi huong gradient vuong goc huong duong.
     */
    private fun detectLines(
        gradX: FloatArray, gradY: FloatArray, edgeMag: FloatArray,
        gw: Int, gh: Int
    ): List<Line> {
        val lines = mutableListOf<Line>()
        // Duong ngang: gradient doc manh, tich luy theo hang
        run {
            var bestRow = -1; var best = 0f
            for (y in 1 until gh - 1) {
                var sum = 0f; var strong = 0
                for (x in 0 until gw) {
                    val g = abs(gradY[y * gw + x])
                    if (g > abs(gradX[y * gw + x])) { sum += g; if (g > 0.14f) strong++ }
                }
                val s = (sum / gw) * (strong.toFloat() / gw)
                if (s > best) { best = s; bestRow = y }
            }
            if (bestRow >= 0) lines += Line(
                0.5f, (bestRow + 0.5f) / gh, 1f, 0f,
                (best / 0.10f).coerceIn(0f, 1f)
            )
        }
        // Duong doc: gradient ngang manh, tich luy theo cot
        run {
            var bestCol = -1; var best = 0f
            for (x in 1 until gw - 1) {
                var sum = 0f; var strong = 0
                for (y in 0 until gh) {
                    val g = abs(gradX[y * gw + x])
                    if (g > abs(gradY[y * gw + x])) { sum += g; if (g > 0.14f) strong++ }
                }
                val s = (sum / gh) * (strong.toFloat() / gh)
                if (s > best) { best = s; bestCol = x }
            }
            if (bestCol >= 0) lines += Line(
                (bestCol + 0.5f) / gw, 0.5f, 0f, 1f,
                (best / 0.10f).coerceIn(0f, 1f)
            )
        }
        // Duong cheo: tich luy theo (x-y) cho \ va (x+y) cho /
        for (down in listOf(true, false)) {
            val bins = HashMap<Int, Float>()
            val counts = HashMap<Int, Int>()
            for (y in 0 until gh) {
                for (x in 0 until gw) {
                    val i = y * gw + x
                    if (edgeMag[i] < 0.22f) continue
                    // Gradient phai vuong goc duong cheo: gx ~ -gy (\) hoac gx ~ gy (/)
                    val gx = gradX[i]; val gy = gradY[i]
                    val align = if (down) abs(gx + gy) else abs(gx - gy)
                    val orth = if (down) abs(gx - gy) else abs(gx + gy)
                    if (align > orth) continue
                    val key = if (down) (x - y) / 2 else (x + y) / 2
                    bins[key] = (bins[key] ?: 0f) + edgeMag[i]
                    counts[key] = (counts[key] ?: 0) + 1
                }
            }
            val bestEntry = bins.maxByOrNull { it.value } ?: continue
            val diagLen = min(gw, gh).toFloat()
            val strength = ((counts[bestEntry.key] ?: 0) / diagLen).coerceIn(0f, 1f)
            if (strength < 0.18f) continue
            // Diem giua duong cheo trong khung chuan hoa
            val k = bestEntry.key * 2
            val (px, py) = if (down) {
                val x = ((k + gh / 2).coerceIn(0, gw - 1))
                x.toFloat() / gw to (x - k).coerceIn(0, gh - 1).toFloat() / gh
            } else {
                val x = ((k - gh / 2).coerceIn(0, gw - 1))
                x.toFloat() / gw to (k - x).coerceIn(0, gh - 1).toFloat() / gh
            }
            val inv = 1f / sqrt(2f)
            lines += Line(px, py, inv, if (down) inv else -inv, strength)
        }
        return lines
    }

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
            val coverage = strong.toFloat() / gw
            val strength = (sum / gw) * coverage
            val ny = (y + 0.5f) / gh
            if (ny in 0.12f..0.88f && coverage > 0.45f && strength > bestStrength) {
                bestStrength = strength
                bestRow = y
            }
        }
        return if (bestRow >= 0 && bestStrength > 0.035f) (bestRow + 0.5f) / gh else -1f
    }

    // ------------------------------------------------------------------
    // Cham khung theo tung quy tac bo cuc
    // ------------------------------------------------------------------

    private fun scoreCandidate(
        s: Scene, left: Float, top: Float, wFrac: Float, hFrac: Float, aspect: Float
    ): Pair<Float, String> {
        val gw = s.gw; val gh = s.gh
        val x0 = (left * gw).toInt().coerceIn(0, gw - 1)
        val y0 = (top * gh).toInt().coerceIn(0, gh - 1)
        val x1 = ((left + wFrac) * gw).toInt().coerceIn(x0 + 1, gw)
        val y1 = ((top + hFrac) * gh).toInt().coerceIn(y0 + 1, gh)
        val areaCells = (x1 - x0) * (y1 - y0)
        val salSum = boxSum(s.salIntegral, gw, x0, y0, x1, y1)
        val density = salSum / areaCells

        // Tam saliency trong khung (toa do tuong doi 0..1 trong khung)
        var rx = 0.5f; var ry = 0.5f
        if (salSum > 0.001f) {
            val cx = boxSum(s.salXIntegral, gw, x0, y0, x1, y1) / salSum
            val cy = boxSum(s.salYIntegral, gw, x0, y0, x1, y1) / salSum
            rx = (cx - left) / wFrac
            ry = (cy - top) / hFrac
        }

        // Diem nen: mat do chu the + khung lon - cat dut chu the o mep
        var borderPenalty = 0f
        var borderCount = 0
        var borderEdge = 0f
        if (left > 0.02f) for (y in y0 until y1) {
            borderPenalty += s.sal[y * gw + x0]; borderCount++
        }
        if (left + wFrac < 0.98f) for (y in y0 until y1) {
            borderPenalty += s.sal[y * gw + (x1 - 1)]; borderCount++
        }
        if (top > 0.02f) for (x in x0 until x1) {
            borderPenalty += s.sal[y0 * gw + x]; borderCount++
        }
        if (top + hFrac < 0.98f) for (x in x0 until x1) {
            borderPenalty += s.sal[(y1 - 1) * gw + x]; borderCount++
        }
        if (borderCount > 0) {
            borderEdge = borderPenalty / borderCount
            borderPenalty = borderEdge * 0.35f
        }
        val base = density * 1.6f + 0.10f * sqrt(wFrac * hFrac) - borderPenalty
        val edgeDist = min(min(rx, 1f - rx), min(ry, 1f - ry))
        val edgeCutPenalty = if (edgeDist < 0.10f) 0.10f * (0.10f - edgeDist) / 0.10f else 0f

        // --- Tung quy tac: diem thuong rieng, gate theo dac trung canh ---
        val rules = mutableListOf<Pair<Float, String>>()

        // 1/3: tam chu the gan giao diem 1/3 (mac dinh, luon kha dung)
        run {
            val tx = min(abs(rx - 1f / 3f), abs(rx - 2f / 3f))
            val ty = min(abs(ry - 1f / 3f), abs(ry - 2f / 3f))
            rules += 0.16f * exp(-(tx * tx + ty * ty) / 0.045f) to "1/3"
        }
        // Diem vang ti le vang: 0,382 / 0,618
        run {
            val tx = min(abs(rx - 0.382f), abs(rx - 0.618f))
            val ty = min(abs(ry - 0.382f), abs(ry - 0.618f))
            rules += 0.13f * exp(-(tx * tx + ty * ty) / 0.03f) to "Điểm vàng"
        }
        // Trung tam: chu the don tap trung, dat giua khung (doi xung phu tro)
        run {
            val d2 = (rx - 0.5f) * (rx - 0.5f) + (ry - 0.5f) * (ry - 0.5f)
            val gate = s.concentration * (0.6f + 0.4f * max(s.symScoreX, s.symScoreY))
            rules += 0.20f * gate * exp(-d2 / 0.03f) to "Trung tâm"
        }
        // Doi xung: tam khung trung truc doi xung manh cua canh
        run {
            val centerX = left + wFrac / 2f
            val centerY = top + hFrac / 2f
            val bx = if (s.symScoreX > 0.55f)
                0.22f * s.symScoreX * exp(-sq(centerX - s.symAxisX) / 0.01f) else 0f
            val by = if (s.symScoreY > 0.55f)
                0.22f * s.symScoreY * exp(-sq(centerY - s.symAxisY) / 0.01f) else 0f
            if (bx > 0f || by > 0f) rules += max(bx, by) to "Đối xứng"
        }
        // Duong dan: duong thang manh di qua khung va huong toi chu the
        run {
            var bestLead = 0f
            for (line in s.lines) {
                if (line.strength < 0.30f) continue
                // Khoang cach tu tam chu the (toan canh) toi duong thang
                val vx = s.centroidX - line.x
                val vy = s.centroidY - line.y
                val dist = abs(vx * line.dy - vy * line.dx)
                val along = vx * line.dx + vy * line.dy
                // Duong phai keo dai vao khung: diem tren duong nam trong khung
                val inFrame = line.x in left..(left + wFrac) && line.y in top..(top + hFrac)
                if (!inFrame) continue
                val score = line.strength *
                    exp(-dist * dist / 0.04f) *
                    (0.5f + 0.5f * exp(-sq(abs(along) - 0.25f) / 0.08f))
                if (score > bestLead) bestLead = score
            }
            if (bestLead > 0f) rules += 0.20f * bestLead to "Đường dẫn"
        }
        // Duong cheo: duong cheo manh chay xuyen khung gan goc-toi-goc
        run {
            if (s.diagStrength > 0.30f) {
                val diagLine = s.lines
                    .filter { abs(it.dx) > 0.35f && abs(it.dy) > 0.35f }
                    .maxByOrNull { it.strength }
                if (diagLine != null) {
                    val centerX = left + wFrac / 2f
                    val centerY = top + hFrac / 2f
                    val dist = abs(
                        (centerX - diagLine.x) * diagLine.dy -
                            (centerY - diagLine.y) * diagLine.dx
                    )
                    // Khung gan vuong/ngang de duong cheo dep hon
                    val aspectFit = exp(-sq(lnAspect(aspect)) / 0.8f)
                    rules += 0.20f * s.diagStrength * aspectFit *
                        exp(-dist * dist / 0.02f) to "Đường chéo"
                }
            }
        }
        // Khoang trong: chu the nho tap trung, khung rong sach xung quanh
        run {
            val gate = s.concentration * s.cleanRatio
            if (gate > 0.18f) {
                val roomy = sqrt(wFrac * hFrac) // khung lon = nhieu khoang tho
                val offCenter = exp(
                    -(sq(rx - 0.5f) + sq(ry - 0.5f)) / 0.12f
                )
                rules += 0.18f * gate * roomy * (0.4f + 0.6f * offCenter) to "Khoảng trống"
            }
        }
        // Chan troi: khung ngang, chan troi o 1/3
        run {
            if (s.horizonY >= 0f && aspect > 1.2f && s.horizonY in top..(top + hFrac)) {
                val hry = (s.horizonY - top) / hFrac
                val d = min(abs(hry - 1f / 3f), abs(hry - 2f / 3f))
                var bonus = 0.18f * exp(-d * d / 0.02f)
                if (abs(hry - 0.5f) < 0.06f) bonus -= 0.05f
                rules += bonus to "Chân trời 1/3"
            }
        }
        // Khung trong khung: mep khung trung vien bien manh lien tuc
        // (cua so, vom cong, nhanh cay tao khung tu nhien quanh chu the)
        run {
            if (borderEdge > 0.28f && density > 0.10f) {
                rules += 0.14f * min(1f, borderEdge / 0.5f) to "Khung trong khung"
            }
        }

        // Chu the AI (ML Kit object detection): khung chua tron vat the
        // chinh, tam vat the gan diem 1/3 hoac trung tam thi thuong;
        // cat ngang vat the o mep khung thi phat.
        run {
            var bestObj = 0f
            for (obj in s.mlObjects) {
                val ocx = obj.centerX(); val ocy = obj.centerY()
                if (ocx !in left..(left + wFrac) || ocy !in top..(top + hFrac)) continue
                val orx = (ocx - left) / wFrac
                val ory = (ocy - top) / hFrac
                val tx = min(abs(orx - 1f / 3f), abs(orx - 2f / 3f))
                val ty = min(abs(ory - 1f / 3f), abs(ory - 2f / 3f))
                var score = 0.16f * exp(-(tx * tx + ty * ty) / 0.04f)
                val dc = sq(orx - 0.5f) + sq(ory - 0.5f)
                score = max(score, 0.12f * exp(-dc / 0.03f))
                // Vat the bi cat o mep khung: phat
                val cut = (obj.left < left && obj.right > left) ||
                    (obj.left < left + wFrac && obj.right > left + wFrac) ||
                    (obj.top < top && obj.bottom > top) ||
                    (obj.top < top + hFrac && obj.bottom > top + hFrac)
                if (cut) score -= 0.08f
                if (score > bestObj) bestObj = score
            }
            if (bestObj > 0f) rules += bestObj to "Chủ thể"
        }

        // Chan dung nguoi: look room theo huong nhin, eye-line 1/3 tren,
        // headroom vua phai, tranh cat khop (co/goi/co chan)
        run {
            val face = s.mlFace
            val faceCx = face?.centerX() ?: s.skinCx
            val faceCy = face?.centerY() ?: s.skinCy
            val hasPerson = (face != null || s.skinRatio in 0.002f..0.20f) &&
                faceCy in top..(top + hFrac) && faceCx in left..(left + wFrac)
            if (hasPerson && aspect <= 1.34f) {
                // ML Kit: mat that, eye-line ~35% tu dinh box mat;
                // khong co ML thi xap xi vung da nhu v1.12
                val eyeY = if (face != null) face.top + face.height() * 0.35f else s.skinCy
                val headTop = face?.top ?: s.skinTop
                val eyeRel = (eyeY - top) / hFrac
                val headRel = (headTop - top) / hFrac
                val subjRx = (faceCx - left) / wFrac
                var bonus = 0f
                // Eye-line gan 1/3 tren
                bonus += 0.09f * exp(-sq(eyeRel - 0.34f) / 0.02f)
                // Headroom: dinh dau cach mep tren ~10% khung; cat dau/trong qua deu phat
                bonus += 0.06f * exp(-sq(headRel - 0.10f) / 0.012f)
                if (headRel < 0.02f) bonus -= 0.08f
                if (headRel > 0.30f) bonus -= 0.05f
                // Look room: nhin phai -> nguoi o 1/3 trai, 2/3 trong huong nhin
                // Huong nhin: ML Euler Y chinh xac hon bat doi xung da.
                // Euler Y duong = mat quay ve phia phai khung hinh
                // (can kiem chung tren may that, co the phai dao dau).
                val mlFacing = when {
                    face != null && s.mlEulerY > 12f -> 1
                    face != null && s.mlEulerY < -12f -> -1
                    else -> s.facingDir
                }
                val lookTarget = when {
                    mlFacing > 0 -> 0.34f
                    mlFacing < 0 -> 0.66f
                    else -> if (abs(subjRx - 1f / 3f) < abs(subjRx - 2f / 3f)) 1f / 3f else 2f / 3f
                }
                val lookWeight = if (face != null) 1f else 0.5f + 0.5f * s.facingConf
                bonus += 0.10f * lookWeight * exp(-sq(subjRx - lookTarget) / 0.03f)
                // Tranh cat khop: mep duoi khung roi vao co/goi/co chan thi phat,
                // roi vao nguc/eo/dui hoac het nguoi thi thuong
                val personH = (s.personBottom - s.personTop).coerceAtLeast(0.05f)
                val bottomRel = ((top + hFrac) - s.personTop) / personH
                if (bottomRel in 0.05f..1.05f) {
                    for (joint in listOf(0.16f, 0.72f, 0.92f)) {
                        bonus -= 0.07f * exp(-sq(bottomRel - joint) / 0.004f)
                    }
                    for (good in listOf(0.38f, 0.52f, 0.64f, 1.0f)) {
                        bonus += 0.035f * exp(-sq(bottomRel - good) / 0.01f)
                    }
                }
                // Khung doc hop chan dung hon khung ngang
                if (aspect < 1f) bonus += 0.03f
                rules += bonus to "Chân dung"
            }
        }

        val (ruleBonus, ruleName) = rules.maxByOrNull { it.first } ?: (0f to "1/3")
        return (base + ruleBonus - edgeCutPenalty) to ruleName
    }

    private fun sq(v: Float) = v * v
    private fun lnAspect(a: Float): Float =
        if (a >= 1f) kotlin.math.ln(a) else -kotlin.math.ln(1f / a)

    // ------------------------------------------------------------------
    // Integral image helpers
    // ------------------------------------------------------------------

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
