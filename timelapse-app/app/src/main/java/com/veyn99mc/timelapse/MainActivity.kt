package com.veyn99mc.timelapse

import android.Manifest
import android.animation.ValueAnimator
import android.content.ContentValues
import android.content.Context
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Size
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import android.annotation.SuppressLint
import android.media.MediaMetadataRetriever
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin

class MainActivity : ComponentActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var gridView: GridView
    private lateinit var statsText: TextView
    private lateinit var hintText: TextView
    private lateinit var lensRow: LinearLayout
    private lateinit var resRow: LinearLayout
    private lateinit var btnRecord: View
    private lateinit var recordInner: View
    private lateinit var btnLock: TextView
    private lateinit var btnGrid: TextView
    private lateinit var thumbView: ImageView
    private lateinit var encodingOverlay: View
    private lateinit var encodeProgress: ProgressBar
    private lateinit var encodeText: TextView
    private lateinit var permissionOverlay: View
    private lateinit var titleText: TextView
    private lateinit var subtitleText: TextView
    private lateinit var modeRow: LinearLayout
    private lateinit var vortexOptions: LinearLayout
    private lateinit var vortexAngleRow: LinearLayout
    private lateinit var vortexSpeedRow: LinearLayout

    private enum class Mode { TIMELAPSE, VORTEX }
    private var mode = Mode.TIMELAPSE

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var vortexRawFile: File? = null
    private var audioPermissionAsked = false

    // Tuy chon Quay Xoay
    private var vortexAngle = 180f
    private var vortexDirection = 1 // +1 theo chieu kim dong ho, -1 nguoc lai
    private var vortexSpeed = 30f // do/giay

    private var minZoom = 1f
    private var maxZoom = 1f
    private var currentZoom = 1f
    private var zoomAnimator: ValueAnimator? = null
    private var pinchDetector: ScaleGestureDetector? = null
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchDownMs = 0L
    private var pinchHappened = false

    // cameraId: ID camera vat ly cua ong kinh (null = khong mo thang duoc,
    // phai dung camera logical + zoom so du phong)
    private data class LensStop(val ratio: Float, val label: String, val cameraId: String? = null)
    private var lensStops: List<LensStop> = listOf(LensStop(1f, "1x"))
    private var selectedLens = 0
    private var lensDetected = false
    private var cameraProvider: ProcessCameraProvider? = null
    private var availableCameraIds: Set<String> = emptySet()
    // ID camera dang bind; null nghia la dang dung camera logical (du phong)
    private var boundCameraId: String? = null
    // Ty le zoom tuong doi cua ong dang bind so voi cam chinh (1f neu logical)
    private var boundLensRatio = 1f

    private var use4k = false
    private var aeAfLocked = false
    private var gridOn = false

    // Trang thai quay
    private var recording = false
    private var encoding = false
    private val frames = mutableListOf<File>()
    private var intervalMs = START_INTERVAL_MS
    private var recordStartMs = 0L
    private var frameCounter = 0
    private var sessionDir: File? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastVideoUri: Uri? = null

    private val handler = Handler(Looper.getMainLooper())
    private val statsRunnable = object : Runnable {
        override fun run() {
            if (recording) {
                updateStats()
                handler.postDelayed(this, 250)
            }
        }
    }

    // Preview Quay Xoay: xoay + phong to PreviewView theo dung ham goc cua
    // VortexTranscoder de thay hieu ung truc tiep luc quay. Chi PreviewView
    // xoay, UI (nut, pill) la view anh em nen dung yen; nen den + clip cua
    // FrameLayout cha cat phan tran.
    private var vortexPreviewResetAnimator: ValueAnimator? = null
    private val vortexPreviewRunnable = object : Runnable {
        override fun run() {
            if (mode != Mode.VORTEX || !recording) return
            val elapsedSec = (System.currentTimeMillis() - recordStartMs) / 1000f
            applyVortexPreviewTransform(vortexAngleAt(elapsedSec))
            handler.postDelayed(this, 16)
        }
    }

    /** Goc xoay tai thoi diem [seconds], giong het VortexTranscoder.angleAt. */
    private fun vortexAngleAt(seconds: Float): Float {
        if (vortexAngle <= 0f) return 0f
        val travelled = vortexSpeed * seconds
        val cycle = 2f * vortexAngle
        val phase = travelled % cycle
        val magnitude = if (phase <= vortexAngle) phase else cycle - phase
        return vortexDirection * magnitude
    }

    /** Scale cover toi thieu, cung cong thuc da sua trong VortexTranscoder. */
    private fun vortexCoverScale(angleDeg: Float, aspect: Float): Float {
        if (aspect <= 0f) return 1f
        val rad = Math.toRadians(abs(angleDeg).toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        return max(c + s / aspect, aspect * s + c).coerceAtLeast(1f)
    }

    private fun applyVortexPreviewTransform(angleDeg: Float) {
        val w = previewView.width
        val h = previewView.height
        if (w <= 0 || h <= 0) return
        // View.rotation duong = theo chieu kim dong ho, khop dau goc cua
        // transcoder (direction +1 = theo chieu kim dong ho).
        previewView.rotation = angleDeg
        val scale = vortexCoverScale(angleDeg, w.toFloat() / h.toFloat())
        previewView.scaleX = scale
        previewView.scaleY = scale
    }

    private fun startVortexPreview() {
        vortexPreviewResetAnimator?.cancel()
        vortexPreviewResetAnimator = null
        handler.removeCallbacks(vortexPreviewRunnable)
        applyVortexPreviewTransform(0f)
        handler.post(vortexPreviewRunnable)
    }

    /** Dung preview xoay, dua khung ve thang mem trong ~300ms. */
    private fun stopVortexPreview() {
        handler.removeCallbacks(vortexPreviewRunnable)
        val fromRotation = previewView.rotation
        val fromScale = previewView.scaleX
        if (abs(fromRotation) < 0.01f && abs(fromScale - 1f) < 0.001f) {
            resetVortexPreview()
            return
        }
        // Xoay tiep toi boi so 360 gan nhat de khong quay nguoc ca vong dai
        val targetRotation = Math.round(fromRotation / 360f) * 360f
        vortexPreviewResetAnimator?.cancel()
        vortexPreviewResetAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 300
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                previewView.rotation = fromRotation + (targetRotation - fromRotation) * t
                val s = fromScale + (1f - fromScale) * t
                previewView.scaleX = s
                previewView.scaleY = s
                if (t >= 1f) resetVortexPreview()
            }
            start()
        }
    }

    private fun resetVortexPreview() {
        handler.removeCallbacks(vortexPreviewRunnable)
        vortexPreviewResetAnimator?.cancel()
        vortexPreviewResetAnimator = null
        previewView.rotation = 0f
        previewView.scaleX = 1f
        previewView.scaleY = 1f
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                permissionOverlay.visibility = View.GONE
                startCamera()
            } else {
                permissionOverlay.visibility = View.VISIBLE
            }
        }

    private val audioPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Toast.makeText(
                    this,
                    "Chưa cấp quyền mic, video xoáy sẽ không có tiếng",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashHandler()
        setContentView(R.layout.activity_main)
        showPreviousCrashIfAny()

        previewView = findViewById(R.id.preview)
        gridView = findViewById(R.id.grid)
        statsText = findViewById(R.id.stats)
        hintText = findViewById(R.id.hint)
        lensRow = findViewById(R.id.lensRow)
        resRow = findViewById(R.id.resRow)
        btnRecord = findViewById(R.id.btnRecord)
        recordInner = findViewById(R.id.recordInner)
        btnLock = findViewById(R.id.btnLock)
        btnGrid = findViewById(R.id.btnGrid)
        thumbView = findViewById(R.id.thumb)
        encodingOverlay = findViewById(R.id.encodingOverlay)
        encodeProgress = findViewById(R.id.encodeProgress)
        encodeText = findViewById(R.id.encodeText)
        permissionOverlay = findViewById(R.id.permissionOverlay)
        titleText = findViewById(R.id.titleText)
        subtitleText = findViewById(R.id.subtitle)
        modeRow = findViewById(R.id.modeRow)
        vortexOptions = findViewById(R.id.vortexOptions)
        vortexAngleRow = findViewById(R.id.vortexAngleRow)
        vortexSpeedRow = findViewById(R.id.vortexSpeedRow)

        previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
        // COMPATIBLE dung TextureView: view transform (rotation/scale) cua
        // preview Quay Xoay moi render dung; SurfaceView (PERFORMANCE) co the
        // bo qua transform tren mot so may.
        previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE

        setupRecordButton()
        buildResolutionRow()
        styleSideButton(btnLock, false)
        styleSideButton(btnGrid, false)
        buildLensRow()
        buildModeRow()
        buildVortexRows()

        btnRecord.setOnClickListener {
            if (encoding) return@setOnClickListener
            if (mode == Mode.VORTEX) {
                if (recording) stopVortexRecording() else startVortexRecording()
            } else {
                if (recording) stopRecording() else startRecording()
            }
        }
        btnLock.setOnClickListener { toggleLock() }
        btnGrid.setOnClickListener {
            gridOn = !gridOn
            gridView.visibility = if (gridOn) View.VISIBLE else View.GONE
            styleSideButton(btnGrid, gridOn)
        }
        thumbView.setOnClickListener {
            val uri = lastVideoUri ?: return@setOnClickListener
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivity(intent)
            } catch (_: Exception) {
                Toast.makeText(this, "Không mở được trình xem video", Toast.LENGTH_SHORT).show()
            }
        }
        val btnPermission = findViewById<TextView>(R.id.btnPermission)
        styleSideButton(btnPermission, false)
        btnPermission.setOnClickListener {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
        pinchDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    if (recording || encoding) return false
                    pinchHappened = true
                    cancelZoomAnimation()
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (recording || encoding) return false
                    val newRatio = (currentZoom * detector.scaleFactor)
                        .coerceIn(minZoom, maxZoom)
                    currentZoom = newRatio
                    try {
                        camera?.cameraControl?.setZoomRatio(newRatio)
                    } catch (_: Exception) {
                    }
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    // Sang nut ong kinh gan nhat voi muc zoom hien tai
                    if (lensStops.isNotEmpty()) {
                        val effective = boundLensRatio * currentZoom
                        selectedLens = lensStops.indices.minByOrNull {
                            abs(ln(effective / lensStops[it].ratio))
                        } ?: selectedLens
                        buildLensRow()
                    }
                }
            }
        )
        previewView.setOnTouchListener { _, event ->
            pinchDetector?.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchDownX = event.x
                    touchDownY = event.y
                    touchDownMs = System.currentTimeMillis()
                    pinchHappened = false
                }
                MotionEvent.ACTION_POINTER_DOWN -> pinchHappened = true
                MotionEvent.ACTION_UP -> {
                    val moved = abs(event.x - touchDownX) + abs(event.y - touchDownY)
                    val heldMs = System.currentTimeMillis() - touchDownMs
                    // Dang quay xoay preview bi xoay nen toa do cham khong con
                    // khop diem lay net tren cam bien: tam tat cham lay net
                    val vortexPreviewActive = mode == Mode.VORTEX && recording
                    if (!pinchHappened && !vortexPreviewActive &&
                        moved < dp(24) && heldMs < 350
                    ) {
                        focusAt(event.x, event.y)
                    }
                }
            }
            true
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            permissionOverlay.visibility = View.VISIBLE
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // ---------- Chuan doan crash ----------

    private fun crashFile(): File =
        File(getExternalFilesDir(null) ?: filesDir, "crash.txt")

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                crashFile().writeText(
                    "Timelapse crash " + Date() + "\n" + sw.toString()
                )
            } catch (_: Exception) {
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun showPreviousCrashIfAny() {
        try {
            val file = crashFile()
            if (!file.exists()) return
            val text = file.readText().take(6000)
            file.delete()
            val view = TextView(this).apply {
                this.text = text
                textSize = 11f
                setPadding(dp(20), dp(16), dp(20), dp(8))
                setTextIsSelectable(true)
            }
            val scroll = android.widget.ScrollView(this).apply { addView(view) }
            AlertDialog.Builder(this)
                .setTitle("Lần mở trước app bị văng")
                .setMessage("Chụp màn hình này gửi lại để sửa lỗi nhé:")
                .setView(scroll)
                .setPositiveButton("Đã hiểu", null)
                .show()
        } catch (_: Exception) {
        }
    }

    private fun showCameraError(stage: String, e: Throwable) {
        val cause = generateSequence(e) { it.cause }.last()
        val message = "Không mở được camera ($stage): " +
            cause.javaClass.simpleName + " - " + (cause.message ?: "không rõ")
        try {
            AlertDialog.Builder(this)
                .setTitle("Lỗi camera")
                .setMessage(message + "\n\nChụp màn hình này gửi lại để sửa lỗi nhé.")
                .setPositiveButton("Đã hiểu", null)
                .show()
        } catch (_: Exception) {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        cancelZoomAnimation()
        handler.removeCallbacksAndMessages(null)
        releaseWakeLock()
        super.onDestroy()
    }

    // ---------- Camera ----------

    private fun startCamera() {
        try {
            val future = ProcessCameraProvider.getInstance(this)
            future.addListener({
                try {
                    val provider = future.get()
                    cameraProvider = provider
                    if (!lensDetected) {
                        lensDetected = true
                        availableCameraIds = queryAvailableCameraIds(provider)
                        lensStops = detectLensStops()
                        selectedLens = lensStops.indexOfFirst { abs(it.ratio - 1f) < 0.15f }
                            .takeIf { it >= 0 } ?: 0
                        buildLensRow()
                    }
                    val stop = lensStops.getOrNull(selectedLens)
                    val targetId = stop?.cameraId?.takeIf { it in availableCameraIds }
                    bindCamera(provider, targetId, if (targetId == null) stop?.ratio ?: 1f else 1f)
                } catch (e: Exception) {
                    showCameraError("khởi tạo CameraX", e)
                }
            }, ContextCompat.getMainExecutor(this))
        } catch (e: Exception) {
            showCameraError("khởi tạo CameraX", e)
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun queryAvailableCameraIds(provider: ProcessCameraProvider): Set<String> {
        return try {
            provider.availableCameraInfos.map { Camera2CameraInfo.from(it).cameraId }.toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun bindCamera(
        provider: ProcessCameraProvider,
        targetCameraId: String?,
        initialZoom: Float
    ) {
        try {
            bindCameraInternal(provider, targetCameraId, initialZoom)
        } catch (e: Exception) {
            showCameraError("gắn camera", e)
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindCameraInternal(
        provider: ProcessCameraProvider,
        targetCameraId: String?,
        initialZoom: Float
    ) {
        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(previewView.surfaceProvider)
        }
        val targetSize = if (use4k) Size(3840, 2160) else Size(1920, 1080)
        val resolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(
                AspectRatioStrategy(AspectRatio.RATIO_16_9, AspectRatioStrategy.FALLBACK_RULE_AUTO)
            )
            .setResolutionStrategy(
                ResolutionStrategy(
                    targetSize,
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setResolutionSelector(resolutionSelector)
            .setJpegQuality(92)
            .build()
        previewView.display?.let { capture.targetRotation = it.rotation }
        imageCapture = capture

        // Che do xoay bind VideoCapture thay ImageCapture (bind ca hai de
        // gay loi stream combination tren nhieu may, nhat la 4K)
        val videoCap: VideoCapture<Recorder>? = if (mode == Mode.VORTEX) {
            val qualities = if (use4k) {
                listOf(Quality.UHD, Quality.FHD, Quality.HD)
            } else {
                listOf(Quality.FHD, Quality.HD)
            }
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.fromOrderedList(qualities))
                .setAspectRatio(AspectRatio.RATIO_16_9)
                .build()
            VideoCapture.withOutput(recorder).also {
                previewView.display?.let { display -> it.targetRotation = display.rotation }
            }
        } else null
        videoCapture = videoCap

        val selector = if (targetCameraId != null) {
            CameraSelector.Builder()
                .requireLensFacing(CameraSelector.LENS_FACING_BACK)
                .addCameraFilter { cameras ->
                    cameras.filter { Camera2CameraInfo.from(it).cameraId == targetCameraId }
                }
                .build()
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }

        try {
            provider.unbindAll()
            camera = if (videoCap != null) {
                provider.bindToLifecycle(this, selector, preview, videoCap)
            } else {
                provider.bindToLifecycle(this, selector, preview, capture)
            }
        } catch (e: Exception) {
            if (targetCameraId != null) {
                // Mo thang ong vat ly that bai: am tham roi ve camera
                // logical + zoom so (khong thong bao, theo yeu cau nguoi dung)
                val stop = lensStops.getOrNull(selectedLens)
                bindCameraInternal(provider, null, stop?.ratio ?: 1f)
            } else {
                showCameraError("gắn camera", e)
            }
            return
        }

        boundCameraId = targetCameraId
        boundLensRatio = if (targetCameraId != null) {
            lensStops.firstOrNull { it.cameraId == targetCameraId }?.ratio ?: 1f
        } else {
            1f
        }
        // Bind lai thi khoá AE/AF cũ không còn hiệu lực
        if (aeAfLocked) {
            aeAfLocked = false
            styleSideButton(btnLock, false)
        }
        currentZoom = initialZoom
        if (abs(initialZoom - 1f) > 0.001f) {
            try {
                camera?.cameraControl?.setZoomRatio(initialZoom)
            } catch (_: Exception) {
            }
        }

        val boundCamera = camera
        boundCamera?.cameraInfo?.zoomState?.observe(this) { state ->
          try {
            if (state != null && camera === boundCamera) {
                minZoom = state.minZoomRatio
                maxZoom = state.maxZoomRatio
                currentZoom = state.zoomRatio
            }
          } catch (e: Exception) {
              showCameraError("đọc ống kính", e)
          }
        }
    }

    /**
     * Doc tieu cu cac ong kinh vat ly cua camera sau va gan moi moc zoom voi
     * ID camera vat ly tuong ung, de bind thang vao ong do. Tren vivo, HAL
     * khong tu chuyen ong vat ly khi app ngoai setZoomRatio tren camera
     * logical (chi crop so tu cam chinh), nen phai mo thang ID vat ly.
     * Neu ID vat ly khong nam trong danh sach CameraX bind duoc thi cameraId
     * de null va applyLens se dung du phong logical + zoom so.
     */
    private fun detectLensStops(): List<LensStop> {
        data class CamInfo(val id: String, val equiv: Float, val isLogical: Boolean)
        val backCams = mutableListOf<CamInfo>()
        var primaryPhysicalIds: Set<String> = emptySet()
        try {
            val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            var bestLogicalPhysicalCount = -1
            for (id in manager.cameraIdList) {
                val chars = manager.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING)
                    != CameraCharacteristics.LENS_FACING_BACK
                ) continue
                val physicalIds = chars.physicalCameraIds
                if (physicalIds.size > bestLogicalPhysicalCount) {
                    bestLogicalPhysicalCount = physicalIds.size
                    primaryPhysicalIds = physicalIds
                }
                val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    ?.firstOrNull() ?: continue
                val sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                    ?: continue
                if (sensor.width <= 0f) continue
                backCams.add(CamInfo(id, focal * 36f / sensor.width, physicalIds.isNotEmpty()))
            }
            // ID vat ly co the khong nam trong cameraIdList; doc them neu thieu
            for (pid in primaryPhysicalIds) {
                if (backCams.any { it.id == pid }) continue
                try {
                    val pChars = manager.getCameraCharacteristics(pid)
                    val focal = pChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                        ?.firstOrNull() ?: continue
                    val sensor = pChars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                        ?: continue
                    if (sensor.width <= 0f) continue
                    backCams.add(CamInfo(pid, focal * 36f / sensor.width, false))
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
            // roi xuong phuong an du phong ben duoi
        }

        // Ung vien ong kinh: cac ID vat ly cua logical chinh + camera sau
        // dung rieng (khong phai logical) neu co
        val candidates = backCams.filter { it.id in primaryPhysicalIds || !it.isLogical }
        if (candidates.size >= 2) {
            val mainEquiv = candidates.minByOrNull { abs(it.equiv - 24f) }?.equiv ?: 24f
            val sorted = candidates
                .map { it to it.equiv / mainEquiv }
                .filter { it.second in 0.4f..6f }
                .sortedBy { it.second }
            val stops = mutableListOf<LensStop>()
            for ((info, ratio) in sorted) {
                val existing = stops.indexOfFirst { abs(it.ratio - ratio) < 0.15f }
                val bindableId = info.id.takeIf { it in availableCameraIds }
                if (existing < 0) {
                    stops.add(LensStop(ratio, lensLabel(ratio), bindableId))
                } else if (stops[existing].cameraId == null && bindableId != null) {
                    // Cung moc zoom: uu tien ID bind thang duoc
                    stops[existing] = stops[existing].copy(cameraId = bindableId)
                }
            }
            if (stops.size >= 2) return stops
        }

        // Du phong: suy tu khoang zoom ma CameraX bao, khong co ID vat ly.
        val stops = mutableListOf<LensStop>()
        if (minZoom < 0.85f) stops.add(LensStop(minZoom, lensLabel(minZoom)))
        stops.add(LensStop(1f, "1x"))
        if (maxZoom >= 3.7f) stops.add(LensStop(3.7f, "3.7x"))
        else if (maxZoom > 1.5f) stops.add(LensStop(maxZoom, lensLabel(maxZoom)))
        return stops
    }

    private fun lensLabel(ratio: Float): String {
        return when {
            ratio in 3.3f..4.0f -> "3.7x"
            ratio in 0.9f..1.1f -> "1x"
            else -> {
                val text = String.format(Locale.US, "%.1f", ratio)
                (if (text.endsWith(".0")) text.dropLast(2) else text) + "x"
            }
        }
    }

    /**
     * Bam pill ong kinh: chuyen thang ngay lap tuc, khong hieu ung zoom dan
     * va khong thong bao du phong (yeu cau nguoi dung tu v1.5). Thu bind
     * thang ID vat ly cua ong; khong duoc thi am tham dung camera logical
     * + zoom so dung ti le cua ong do.
     */
    private fun applyLens(index: Int) {
        if (index !in lensStops.indices) return
        selectedLens = index
        buildLensRow()
        val stop = lensStops[index]
        val provider = cameraProvider
        val targetId = stop.cameraId?.takeIf { it in availableCameraIds }
        cancelZoomAnimation()

        if (provider != null && targetId != null && targetId != boundCameraId) {
            // Mo thang ong vat ly ngay, zoom 1.0 = khung goc cua ong
            bindCamera(provider, targetId, 1f)
            return
        }

        if (targetId != null && targetId == boundCameraId) {
            // Dang o dung ong nay: dua zoom ve 1.0 ngay lap tuc
            currentZoom = 1f
            try {
                camera?.cameraControl?.setZoomRatio(1f)
            } catch (_: Exception) {
            }
            return
        }

        // Du phong am tham: camera logical + zoom so dung ti le ong
        if (provider != null && boundCameraId != null) {
            bindCamera(provider, null, stop.ratio)
        } else {
            currentZoom = stop.ratio
            try {
                camera?.cameraControl?.setZoomRatio(stop.ratio)
            } catch (_: Exception) {
            }
        }
    }

    private fun cancelZoomAnimation() {
        // Dat null truoc khi cancel de onAnimationEnd khong chay onEnd
        val animator = zoomAnimator
        zoomAnimator = null
        animator?.cancel()
    }

    private fun focusAt(x: Float, y: Float) {
        val cam = camera ?: return
        val point = previewView.meteringPointFactory.createPoint(x, y)
        val builder = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB
        )
        if (aeAfLocked) {
            builder.disableAutoCancel()
        } else {
            builder.setAutoCancelDuration(3, TimeUnit.SECONDS)
        }
        cam.cameraControl.startFocusAndMetering(builder.build())
    }

    private fun toggleLock() {
        val cam = camera ?: return
        aeAfLocked = !aeAfLocked
        styleSideButton(btnLock, aeAfLocked)
        if (aeAfLocked) {
            val point = previewView.meteringPointFactory.createPoint(
                previewView.width / 2f, previewView.height / 2f
            )
            val action = FocusMeteringAction.Builder(
                point,
                FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB
            ).disableAutoCancel().build()
            cam.cameraControl.startFocusAndMetering(action)
            Toast.makeText(this, "Đã khoá nét + sáng", Toast.LENGTH_SHORT).show()
        } else {
            cam.cameraControl.cancelFocusAndMetering()
            Toast.makeText(this, "Đã mở khoá AE/AF", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------- Quay ----------

    private fun startRecording() {
        val capture = imageCapture
        if (capture == null) {
            Toast.makeText(this, "Camera chưa sẵn sàng", Toast.LENGTH_SHORT).show()
            return
        }
        val dir = File(cacheDir, "session").apply {
            deleteRecursively()
            mkdirs()
        }
        sessionDir = dir
        frames.clear()
        frameCounter = 0
        intervalMs = START_INTERVAL_MS
        recordStartMs = System.currentTimeMillis()
        recording = true
        cancelZoomAnimation()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        acquireWakeLock()
        updateRecordButton()
        setControlsEnabled(false)
        hintText.text = "Đang quay · bấm nút đỏ để dừng và xuất video"
        handler.post(statsRunnable)
        captureNextFrame(0L)
    }

    private fun captureNextFrame(delayMs: Long) {
        if (!recording) return
        handler.postDelayed({
            if (!recording) return@postDelayed
            val capture = imageCapture ?: return@postDelayed
            val dir = sessionDir ?: return@postDelayed
            val file = File(dir, String.format(Locale.US, "frame_%06d.jpg", frameCounter++))
            val startedAt = System.currentTimeMillis()
            val options = ImageCapture.OutputFileOptions.Builder(file).build()
            capture.takePicture(
                options,
                ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                        if (!recording) {
                            file.delete()
                            return
                        }
                        frames.add(file)
                        thinOutIfNeeded()
                        val spent = System.currentTimeMillis() - startedAt
                        captureNextFrame(max(0L, intervalMs - spent))
                    }

                    override fun onError(exception: ImageCaptureException) {
                        if (recording) captureNextFrame(intervalMs)
                    }
                }
            )
        }, delayMs)
    }

    /** Kieu iPhone: vuot tran khung thi bo cach mot khung va gap doi khoang cach. */
    private fun thinOutIfNeeded() {
        if (frames.size <= MAX_FRAMES) return
        val kept = mutableListOf<File>()
        frames.forEachIndexed { index, file ->
            if (index % 2 == 0) kept.add(file) else file.delete()
        }
        frames.clear()
        frames.addAll(kept)
        intervalMs *= 2
    }

    private fun stopRecording() {
        recording = false
        handler.removeCallbacks(statsRunnable)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        releaseWakeLock()
        updateRecordButton()
        setControlsEnabled(true)

        if (frames.size < 2) {
            Toast.makeText(this, "Quay quá ngắn, chưa đủ khung hình", Toast.LENGTH_SHORT).show()
            statsText.text = "Sẵn sàng"
            hintText.text = readyHint()
            cleanupSession()
            return
        }
        encodeAndSave(frames.toList())
    }

    private fun encodeAndSave(frameFiles: List<File>) {
        encoding = true
        encodingOverlay.visibility = View.VISIBLE
        encodeProgress.progress = 0
        encodeText.text = "0%"

        Thread {
            val firstSize = VideoEncoder.imageSize(frameFiles.first())
            val longEdgeCap = if (use4k) 3840 else 1920
            var outW = firstSize?.first ?: 1920
            var outH = firstSize?.second ?: 1080
            val longEdge = max(outW, outH)
            if (longEdge > longEdgeCap) {
                val scale = longEdgeCap.toFloat() / longEdge
                outW = (outW * scale).toInt()
                outH = (outH * scale).toInt()
            }
            outW = max(2, outW / 2 * 2)
            outH = max(2, outH / 2 * 2)
            val bitrate = (outW.toLong() * outH * 30 * 0.18).toInt()
                .coerceIn(4_000_000, 40_000_000)

            val tempFile = File(cacheDir, "timelapse_temp.mp4").apply { delete() }
            val encoder = VideoEncoder(tempFile, outW, outH, bitrate, FPS)
            val ok = encoder.encode(frameFiles) { done, total ->
                val percent = done * 100 / total
                runOnUiThread {
                    encodeProgress.progress = percent
                    encodeText.text = "$percent% · $done/$total khung"
                }
            }

            var savedUri: Uri? = null
            if (ok) {
                savedUri = saveToMediaStore(tempFile)
            }
            val thumbBitmap = try {
                val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                BitmapFactory.decodeFile(frameFiles.last().absolutePath, opts)
            } catch (_: Exception) {
                null
            }
            cleanupSession()
            tempFile.delete()

            runOnUiThread {
                encoding = false
                encodingOverlay.visibility = View.GONE
                statsText.text = "Sẵn sàng"
                hintText.text = readyHint()
                if (savedUri != null) {
                    lastVideoUri = savedUri
                    if (thumbBitmap != null) {
                        thumbView.setImageBitmap(thumbBitmap)
                        thumbView.visibility = View.VISIBLE
                    }
                    Toast.makeText(
                        this,
                        "Đã lưu video vào Movies/Timelapse",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(
                        this,
                        "Xuất video thất bại, thử quay lại với 1080p",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    private fun saveToMediaStore(
        tempFile: File,
        folder: String = "Movies/Timelapse",
        prefix: String = "Timelapse"
    ): Uri? {
        val name = prefix + "_" +
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, folder)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                tempFile.inputStream().use { input -> input.copyTo(out) }
            } ?: return null
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (_: Exception) {
            try { resolver.delete(uri, null, null) } catch (_: Exception) {}
            null
        }
    }

    private fun cleanupSession() {
        sessionDir?.deleteRecursively()
        sessionDir = null
        frames.clear()
    }

    private fun updateStats() {
        if (mode == Mode.VORTEX) {
            val elapsedSec = (System.currentTimeMillis() - recordStartMs) / 1000
            val elapsed = String.format(
                Locale.US, "%02d:%02d", elapsedSec / 60, elapsedSec % 60
            )
            val dirText = if (vortexDirection > 0) "↻" else "↺"
            statsText.text = "● $elapsed · xoáy ${vortexAngle.toInt()}° $dirText" +
                " · ${vortexSpeed.toInt()}°/giây"
            return
        }
        val elapsedSec = (System.currentTimeMillis() - recordStartMs) / 1000
        val elapsed = if (elapsedSec >= 3600) {
            String.format(
                Locale.US, "%d:%02d:%02d",
                elapsedSec / 3600, (elapsedSec % 3600) / 60, elapsedSec % 60
            )
        } else {
            String.format(Locale.US, "%02d:%02d", elapsedSec / 60, elapsedSec % 60)
        }
        val intervalText = if (intervalMs < 1000) {
            String.format(Locale.US, "%.1fs", intervalMs / 1000f)
        } else if (intervalMs < 60_000) {
            "${intervalMs / 1000}s"
        } else {
            String.format(Locale.US, "%.0f phút", intervalMs / 60000f)
        }
        val outputSec = frames.size.toFloat() / FPS
        statsText.text = "● $elapsed · ${frames.size} khung · mỗi $intervalText" +
            " · video ≈ ${String.format(Locale.US, "%.1f", outputSec)}s"
    }


    // ---------- Che do Quay Xoay ----------

    private fun readyHint(): String = if (mode == Mode.VORTEX) {
        "Để máy yên, bấm quay · khung hình sẽ tự xoay"
    } else {
        "Bấm để quay · chạm màn hình để lấy nét"
    }

    private fun switchMode(newMode: Mode) {
        if (recording || encoding || mode == newMode) return
        resetVortexPreview()
        mode = newMode
        buildModeRow()
        vortexOptions.visibility = if (mode == Mode.VORTEX) View.VISIBLE else View.GONE
        titleText.text = if (mode == Mode.VORTEX) "QUAY XOÁY" else "TIMELAPSE"
        subtitleText.text = if (mode == Mode.VORTEX) {
            "Khung hình tự xoay, máy để yên"
        } else {
            "Tự giãn khung hình kiểu iPhone"
        }
        statsText.text = "Sẵn sàng"
        hintText.text = readyHint()
        if (mode == Mode.VORTEX && !audioPermissionAsked &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            audioPermissionAsked = true
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        // Bind lai use case theo che do (ImageCapture <-> VideoCapture)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startVortexRecording() {
        val capture = videoCapture
        if (capture == null) {
            Toast.makeText(this, "Camera chưa sẵn sàng", Toast.LENGTH_SHORT).show()
            return
        }
        val rawFile = File(cacheDir, "vortex_raw.mp4").apply { delete() }
        vortexRawFile = rawFile
        val hasAudio = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        try {
            val pending = capture.output.prepareRecording(
                this, FileOutputOptions.Builder(rawFile).build()
            )
            if (hasAudio) pending.withAudioEnabled()
            recording = true
            recordStartMs = System.currentTimeMillis()
            cancelZoomAnimation()
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            acquireWakeLock()
            updateRecordButton()
            setControlsEnabled(false)
            hintText.text = "Đang quay xoáy · để máy yên · bấm nút đỏ để dừng"
            activeRecording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
                if (event is VideoRecordEvent.Finalize) {
                    onVortexFinalize(event, rawFile)
                }
            }
            handler.post(statsRunnable)
            // Xoay preview truc tiep dong bo voi goc se xu ly hau ky
            startVortexPreview()
        } catch (e: Exception) {
            recording = false
            resetVortexPreview()
            showCameraError("quay xoáy", e)
        }
    }

    private fun stopVortexRecording() {
        stopVortexPreview()
        hintText.text = "Đang dừng quay..."
        try {
            activeRecording?.stop()
        } catch (_: Exception) {
        }
        activeRecording = null
    }

    private fun onVortexFinalize(event: VideoRecordEvent.Finalize, rawFile: File) {
        recording = false
        stopVortexPreview()
        handler.removeCallbacks(statsRunnable)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        releaseWakeLock()
        updateRecordButton()
        setControlsEnabled(true)
        if (event.hasError() || !rawFile.exists() || rawFile.length() == 0L) {
            statsText.text = "Sẵn sàng"
            hintText.text = readyHint()
            Toast.makeText(
                this,
                "Quay xoáy thất bại (lỗi ${event.error}), thử lại với 1080p",
                Toast.LENGTH_LONG
            ).show()
            rawFile.delete()
            return
        }
        processVortex(rawFile)
    }

    private fun processVortex(rawFile: File) {
        encoding = true
        encodingOverlay.visibility = View.VISIBLE
        encodeProgress.progress = 0
        encodeText.text = "0%"
        statsText.text = "Đang xử lý xoáy..."
        val angle = vortexAngle
        val direction = vortexDirection
        val speed = vortexSpeed
        val longEdgeCap = if (use4k) 3840 else 1920
        Thread {
            val outTemp = File(cacheDir, "vortex_temp.mp4").apply { delete() }
            val transcoder = VortexTranscoder(
                rawFile, outTemp, angle, direction, speed, longEdgeCap
            )
            val result = transcoder.transcode { percent ->
                runOnUiThread {
                    encodeProgress.progress = percent
                    encodeText.text = "$percent% · đang xoay khung hình"
                }
            }
            var savedUri: Uri? = null
            if (result.ok) {
                savedUri = saveToMediaStore(outTemp, "Movies/QuayXoay", "QuayXoay")
            }
            val thumbBitmap = try {
                val retriever = MediaMetadataRetriever()
                retriever.setDataSource(
                    (if (result.ok) outTemp else rawFile).absolutePath
                )
                val frame = retriever.getFrameAtTime(500_000)
                retriever.release()
                frame
            } catch (_: Exception) {
                null
            }
            rawFile.delete()
            outTemp.delete()
            runOnUiThread {
                encoding = false
                encodingOverlay.visibility = View.GONE
                statsText.text = "Sẵn sàng"
                hintText.text = readyHint()
                if (savedUri != null) {
                    lastVideoUri = savedUri
                    if (thumbBitmap != null) {
                        thumbView.setImageBitmap(thumbBitmap)
                        thumbView.visibility = View.VISIBLE
                    }
                    Toast.makeText(
                        this,
                        if (result.hasAudio) {
                            "Đã lưu video vào Movies/QuayXoay"
                        } else {
                            "Đã lưu video vào Movies/QuayXoay (không có tiếng)"
                        },
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(
                        this,
                        "Xử lý xoáy thất bại, thử quay lại với 1080p",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    private fun buildModeRow() {
        modeRow.removeAllViews()
        listOf(Mode.TIMELAPSE to "TIMELAPSE", Mode.VORTEX to "QUAY XOÁY")
            .forEach { (m, label) ->
                val pill = makePill(label, mode == m, small = true)
                pill.setOnClickListener { switchMode(m) }
                modeRow.addView(pill)
            }
    }

    private fun buildVortexRows() {
        vortexAngleRow.removeAllViews()
        listOf(90f, 180f, 360f).forEach { angle ->
            val pill = makePill("${angle.toInt()}°", vortexAngle == angle, small = true)
            pill.setOnClickListener {
                if (recording || encoding) return@setOnClickListener
                vortexAngle = angle
                buildVortexRows()
            }
            vortexAngleRow.addView(pill)
        }
        vortexSpeedRow.removeAllViews()
        listOf(1 to "↻", -1 to "↺").forEach { (dir, label) ->
            val pill = makePill(label, vortexDirection == dir, small = true)
            pill.setOnClickListener {
                if (recording || encoding) return@setOnClickListener
                vortexDirection = dir
                buildVortexRows()
            }
            vortexSpeedRow.addView(pill)
        }
        listOf(15f to "Chậm", 30f to "Vừa", 60f to "Nhanh").forEach { (speed, label) ->
            val pill = makePill(label, vortexSpeed == speed, small = true)
            pill.setOnClickListener {
                if (recording || encoding) return@setOnClickListener
                vortexSpeed = speed
                buildVortexRows()
            }
            vortexSpeedRow.addView(pill)
        }
    }

    // ---------- Giao dien ----------

    private fun setupRecordButton() {
        val ring = findViewById<View>(R.id.recordRing)
        ring.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke(dp(4), Color.WHITE)
        }
        updateRecordButton()
    }

    private fun updateRecordButton() {
        val params = recordInner.layoutParams
        if (recording) {
            params.width = dp(34)
            params.height = dp(34)
            recordInner.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(9).toFloat()
                setColor(Color.parseColor("#FF3B30"))
            }
        } else {
            params.width = dp(62)
            params.height = dp(62)
            recordInner.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#FF3B30"))
            }
        }
        recordInner.layoutParams = params
    }

    private fun buildResolutionRow() {
        resRow.removeAllViews()
        listOf(false to "1080p", true to "4K").forEach { (is4k, label) ->
            val pill = makePill(label, use4k == is4k, small = true)
            pill.setOnClickListener {
                if (recording || encoding || use4k == is4k) return@setOnClickListener
                use4k = is4k
                buildResolutionRow()
                // startCamera bind lai dung ong kinh dang chon
                startCamera()
            }
            resRow.addView(pill)
        }
    }

    private fun buildLensRow() {
        lensRow.removeAllViews()
        lensStops.forEachIndexed { index, stop ->
            val pill = makePill(stop.label, index == selectedLens, small = false)
            pill.setOnClickListener {
                if (recording || encoding) return@setOnClickListener
                applyLens(index)
            }
            lensRow.addView(pill)
        }
    }

    private fun makePill(label: String, active: Boolean, small: Boolean): TextView {
        return TextView(this).apply {
            text = label
            textSize = if (small) 11f else 13f
            setTextColor(if (active) Color.parseColor("#111114") else Color.WHITE)
            typeface = android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL
            )
            gravity = android.view.Gravity.CENTER
            val padH = dp(if (small) 13 else 17)
            val padV = dp(if (small) 6 else 8)
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(999).toFloat()
                if (active) {
                    setColor(Color.WHITE)
                } else {
                    setColor(Color.parseColor("#40000000"))
                    setStroke(dp(1), Color.parseColor("#66FFFFFF"))
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
        }
    }

    private fun styleSideButton(button: TextView, active: Boolean) {
        button.setTextColor(if (active) Color.parseColor("#111114") else Color.WHITE)
        button.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999).toFloat()
            if (active) {
                setColor(Color.WHITE)
            } else {
                setColor(Color.parseColor("#40000000"))
                setStroke(dp(1), Color.parseColor("#66FFFFFF"))
            }
        }
        if (button.id == R.id.btnPermission) {
            button.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(999).toFloat()
                setColor(Color.parseColor("#FF3B30"))
            }
            button.setTextColor(Color.WHITE)
        }
    }

    private fun setControlsEnabled(enabled: Boolean) {
        val alpha = if (enabled) 1f else 0.35f
        lensRow.alpha = alpha
        resRow.alpha = alpha
        modeRow.alpha = alpha
        vortexOptions.alpha = alpha
    }

    private fun acquireWakeLock() {
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "Timelapse::Recording"
            ).apply { acquire(12 * 60 * 60 * 1000L) }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val FPS = 30
        private const val MAX_FRAMES = 1200 // 40 giay o 30fps
        private const val START_INTERVAL_MS = 500L
    }
}
