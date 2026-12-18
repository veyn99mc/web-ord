package com.veyn99mc.timelapse

import android.Manifest
import android.animation.ValueAnimator
import android.content.ContentValues
import android.content.Context
import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Choreographer
import android.view.MotionEvent
import android.view.ScaleGestureDetector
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
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageAnalysis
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
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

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
    private lateinit var lutRow: LinearLayout
    private var selectedLut: ColorGrade = ColorGrade.NONE
    private lateinit var vortexSpeedRow: LinearLayout
    private lateinit var smartFrameOverlay: SmartFrameOverlayView
    private lateinit var btnExitFrame: TextView

    private enum class Mode { TIMELAPSE, VORTEX, KHUNGDEP }
    private var mode = Mode.TIMELAPSE

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var vortexRawFile: File? = null
    private var audioPermissionAsked = false

    // Tuy chon Quay Xoay: mot lan bam = dung mot vong 360 do.
    private var vortexDirection = 1 // +1 theo chieu kim dong ho, -1 nguoc lai
    private var vortexDurationSec = 10f // thoi gian cua mot vong
    // Bam nut do giua vong = dung som va xuat video toi diem do
    private var vortexStoppedEarly = false
    private var vortexAutoStopping = false
    private var previewDisplayAspect = 0.75f
    private var vortexPreviewAngleDeg = 0f
    private var vortexPreviewScale = 1f
    // Huong xuat video chot luc bam quay: doc 9:16 hay ngang 16:9
    private var vortexOutputLandscape = false
    private var vortexReturnAnimator: ValueAnimator? = null

    // Che do Khung Dep: AI goi y mot khung crop tren preview, cham khung
    // thi zoom muot toi khung do (KHONG chup), nguoi dung tu bam nut chup
    // sau. Ba buoc tach rieng theo yeu cau nguoi dung.
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private var smartAnalyzer: SmartFrameAnalyzer? = null
    // Khung goi y dang hien (chuan hoa 0..1 theo khung hien thi) va dich
    private var khungTargetRect: RectF? = null
    private var khungDisplayRect: RectF? = null
    private var khungTargetLabel = ""
    private var khungTargetScore = 0f
    private var khungLastAcceptMs = 0L
    // Da zoom vao khung goi y chua; khung da chot de crop khi chup
    private var khungZoomed = false
    private var khungLockedRect: RectF? = null
    private var khungZoomAnimator: ValueAnimator? = null
    private var khungCapturing = false
    private var lastPhotoUri: Uri? = null
    // Noi suy khung goi y theo vsync cho muot, khong nhay tung khung
    private val khungFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (mode != Mode.KHUNGDEP) return
            val target = khungTargetRect
            if (target != null && !khungZoomed) {
                val cur = khungDisplayRect ?: RectF(target)
                val k = 0.16f // he so noi suy moi frame ~60Hz
                cur.left += (target.left - cur.left) * k
                cur.top += (target.top - cur.top) * k
                cur.right += (target.right - cur.right) * k
                cur.bottom += (target.bottom - cur.bottom) * k
                khungDisplayRect = cur
                smartFrameOverlay.frameRect = normalizedToViewRect(cur)
                smartFrameOverlay.label = "Khung đẹp · $khungTargetLabel"
                smartFrameOverlay.visibility = View.VISIBLE
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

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
    private data class LensStop(val ratio: Float, val label: String, val cameraId: String? = null, val physicalId: String? = null)
    private var lensStops: List<LensStop> = listOf(LensStop(1f, "1x"))
    private var selectedLens = 0
    private var lensDetected = false
    private var cameraProvider: ProcessCameraProvider? = null
    private var availableCameraIds: Set<String> = emptySet()
    // ID camera dang bind; null nghia la dang dung camera logical (du phong)
    private var boundCameraId: String? = null
    // Ty le zoom tuong doi cua ong dang bind so voi cam chinh (1f neu logical)
    private var boundLensRatio = 1f
    private var boundPhysicalId: String? = null
    private var cameraDebugReport: String = ""

    private var use4k = false
    // Da chon pill chat luong trong che do xoay chua; chua chon thi vao
    // Quay Xoay mac dinh 4K de video xuat du 1080x1920 / 1920x1080.
    private var vortexQualityChosen = false
    // FPS yeu cau khi quay xoay (60 neu cam ho tro, khong thi 30)
    private var vortexCaptureFps = 60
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
                handler.postDelayed(this, if (mode == Mode.VORTEX) 100 else 250)
            }
        }
    }

    // Preview Quay Xoay kieu vivo Vortex Shot: preview doc full khung,
    // noi dung canh xoay trong khung. Idle dung yen dung thang o goc 0 voi
    // cung khung crop doc 9:16 se xuat ra; bam quay moi xoay dung mot vong.
    private var vortexAnimStartUptimeMs = 0L
    private val vortexPreviewFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (mode != Mode.VORTEX || !recording) return
            // Goc tinh tu thoi gian thuc tai dung frame vsync, khong cong don
            // tung buoc nen khong bi giat/step khi frame bi tre.
            val elapsedSec =
                (frameTimeNanos / 1_000_000L - vortexAnimStartUptimeMs) / 1000f
            updateVortexPreviewTransform(
                VortexMotion.angleAt(elapsedSec, vortexDurationSec, vortexDirection)
            )
            if (recording) {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }
    private val vortexAutoStopRunnable = Runnable {
        if (mode == Mode.VORTEX && recording) {
            stopVortexRecording(autoStop = true)
        }
    }

    /**
     * Bien doi PreviewView de preview khop khung crop doc 9:16 cua video
     * xuat ra. Nguon preview la khung 4:3 FIT_CENTER; cua so crop doc lon
     * nhat xoay duoc moi goc co be rong min(fitW,fitH)/sqrt(1+(16/9)^2).
     * Phong deu (scale khong doi theo goc) de cua so do lap day man hinh va
     * xoay ca anh nguon theo [angleDeg]: cua so crop trong nguon dang xoay
     * nguoc chieu noi dung, nen xoay anh nguon theo chieu noi dung se dua
     * cua so ve dung thang, noi dung ben trong xoay dung [angleDeg].
     * Android View.rotation duong = theo chieu kim dong ho, cung quy uoc
     * VortexMotion/VortexTranscoder (duong = noi dung xoay theo kim dong ho).
     */
    private fun updateVortexPreviewTransform(angleDeg: Float) {
        if (mode != Mode.VORTEX) {
            resetPreviewTransform()
            return
        }
        val viewW = previewView.width.toFloat()
        val viewH = previewView.height.toFloat()
        if (viewW <= 0f || viewH <= 0f) {
            previewView.post { updateVortexPreviewTransform(angleDeg) }
            return
        }
        val fitW: Float
        val fitH: Float
        if (viewW / viewH > previewDisplayAspect) {
            fitH = viewH
            fitW = viewH * previewDisplayAspect
        } else {
            fitW = viewW
            fitH = viewW / previewDisplayAspect
        }
        // Ti le khung xuat theo huong cam may: doc 9:16, ngang 16:9.
        // cropW = minDim / sqrt(1 + (1/cropAspect)^2), duong cheo khung
        // crop = canh ngan khung nguon nen xoay goc nao cung du hinh.
        val cropAspect = if (isVortexLandscape()) 16f / 9f else 9f / 16f
        val cropW = min(fitW, fitH) / sqrt(1f + (1f / cropAspect) * (1f / cropAspect))
        val cropH = cropW / cropAspect
        val scale = max(viewW / cropW, viewH / cropH)
        vortexPreviewAngleDeg = angleDeg
        vortexPreviewScale = scale
        previewView.pivotX = viewW / 2f
        previewView.pivotY = viewH / 2f
        previewView.rotation = angleDeg
        previewView.scaleX = scale
        previewView.scaleY = scale
    }

    private fun resetPreviewTransform() {
        vortexPreviewAngleDeg = 0f
        vortexPreviewScale = 1f
        if (::previewView.isInitialized) {
            previewView.rotation = 0f
            previewView.scaleX = 1f
            previewView.scaleY = 1f
        }
    }

    /**
     * Huong khung xuat: luc dang quay thi chot theo huong cam may luc bam
     * quay; luc idle thi theo huong hien tai de preview khop truoc.
     */
    private fun isVortexLandscape(): Boolean {
        return if (recording && mode == Mode.VORTEX) {
            vortexOutputLandscape
        } else {
            previewView.width > previewView.height
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (mode == Mode.VORTEX && !recording && !encoding) {
            // Xoay may luc idle: bind lai de targetRotation/aspect dung huong
            // moi, preview tinh lai khung crop theo huong do.
            previewView.post {
                if (ContextCompat.checkSelfPermission(
                        this, Manifest.permission.CAMERA
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    startCamera()
                }
                showVortexPreviewStatic()
            }
        }
    }

    /** Idle Quay Xoay: khung dung thang, dung yen o 0 do. */
    private fun showVortexPreviewStatic() {
        Choreographer.getInstance().removeFrameCallback(vortexPreviewFrameCallback)
        vortexReturnAnimator?.cancel()
        vortexReturnAnimator = null
        updateVortexPreviewTransform(0f)
    }

    /** Bat dau xoay preview, goi dung luc bam quay, pha goc tu 0. */
    private fun startVortexPreviewAnimation() {
        Choreographer.getInstance().removeFrameCallback(vortexPreviewFrameCallback)
        vortexReturnAnimator?.cancel()
        vortexReturnAnimator = null
        vortexAnimStartUptimeMs = SystemClock.uptimeMillis()
        updateVortexPreviewTransform(0f)
        Choreographer.getInstance().postFrameCallback(vortexPreviewFrameCallback)
    }

    private fun stopVortexPreviewAnimation() {
        Choreographer.getInstance().removeFrameCallback(vortexPreviewFrameCallback)
        vortexReturnAnimator?.cancel()
        vortexReturnAnimator = null
        if (mode == Mode.VORTEX) updateVortexPreviewTransform(0f) else resetPreviewTransform()
    }

    /** Dung giua vong: khung preview xoay mem ve dung thang gan nhat. */
    private fun returnVortexPreviewToUpright() {
        Choreographer.getInstance().removeFrameCallback(vortexPreviewFrameCallback)
        vortexReturnAnimator?.cancel()
        val from = vortexPreviewAngleDeg
        val target = Math.round(from / 360f) * 360f
        if (from == target) {
            updateVortexPreviewTransform(0f)
            return
        }
        vortexReturnAnimator = ValueAnimator.ofFloat(from, target).apply {
            duration = 320
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener {
                updateVortexPreviewTransform(it.animatedValue as Float)
            }
            start()
        }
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
        lutRow = findViewById(R.id.lutRow)
        buildLutRow()
        vortexSpeedRow = findViewById(R.id.vortexSpeedRow)
        smartFrameOverlay = findViewById(R.id.smartFrameOverlay)
        btnExitFrame = findViewById(R.id.btnExitFrame)
        styleSideButton(btnExitFrame, false)
        btnExitFrame.setOnClickListener { exitKhungZoom(animated = true) }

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
            if (mode == Mode.KHUNGDEP) {
                // Nut chup rieng: chi chup khi nguoi dung bam nut nay,
                // cham khung goi y chi zoom, khong bao gio tu chup.
                captureKhungPhoto()
            } else if (mode == Mode.VORTEX) {
                if (recording) stopVortexRecording(autoStop = false) else startVortexRecording()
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
            val photoUri = lastPhotoUri
            val uri = photoUri ?: lastVideoUri ?: return@setOnClickListener
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, if (photoUri != null) "image/jpeg" else "video/mp4")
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
                    if (recording || encoding || khungZoomed) return false
                    pinchHappened = true
                    cancelZoomAnimation()
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (recording || encoding || khungZoomed) return false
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
                    if (!pinchHappened && moved < dp(24) && heldMs < 350) {
                        if (mode == Mode.KHUNGDEP) {
                            handleKhungTap(event.x, event.y)
                        } else if (mode == Mode.VORTEX) {
                            // Preview da phong/xoay: doi diem cham ve toa do
                            // PreviewView chua bien doi de lay net dung cho.
                            val cx = previewView.width / 2f
                            val cy = previewView.height / 2f
                            val dx = (event.x - cx) / vortexPreviewScale
                            val dy = (event.y - cy) / vortexPreviewScale
                            val rad = Math.toRadians((-vortexPreviewAngleDeg).toDouble())
                            val c = kotlin.math.cos(rad).toFloat()
                            val sn = kotlin.math.sin(rad).toFloat()
                            focusAt(cx + c * dx - sn * dy, cy + sn * dx + c * dy)
                        } else {
                            focusAt(event.x, event.y)
                        }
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
        khungZoomAnimator?.cancel()
        lensZoomAnimator?.cancel()
        Choreographer.getInstance().removeFrameCallback(vortexPreviewFrameCallback)
        Choreographer.getInstance().removeFrameCallback(khungFrameCallback)
        analysisExecutor.shutdown()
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
                    bindCamera(provider, targetId, if (targetId == null && stop?.physicalId == null) stop?.ratio ?: 1f else 1f, if (targetId == null) stop?.physicalId else null)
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
        initialZoom: Float,
        physicalId: String? = null
    ) {
        try {
            bindCameraInternal(provider, targetCameraId, initialZoom, physicalId)
        } catch (e: Exception) {
            showCameraError("gắn camera", e)
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindCameraInternal(
        provider: ProcessCameraProvider,
        targetCameraId: String?,
        initialZoom: Float,
        physicalId: String? = null
    ) {
        val previewBuilder = Preview.Builder().apply {
            if (mode == Mode.KHUNGDEP) {
                // Khung Dep: preview 16:9 FILL_CENTER gan full man hinh,
                // khung goi y tinh tren cung ti le nay.
                setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(
                            AspectRatioStrategy(
                                AspectRatio.RATIO_16_9,
                                AspectRatioStrategy.FALLBACK_RULE_AUTO
                            )
                        )
                        .build()
                )
            }
            if (mode == Mode.VORTEX) {
                // Quay Xoay: nguon full khung 4:3; preview FIT_CENTER roi
                // bien doi phong/xoay de hien dung khung crop doc 9:16.
                setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(
                            AspectRatioStrategy(
                                AspectRatio.RATIO_4_3,
                                AspectRatioStrategy.FALLBACK_RULE_AUTO
                            )
                        )
                        .build()
                )
            }
        }
        // Thu mo ong tele that qua physical stream tren camera logical
        // (vivo khoa tele voi app ngoai; neu HAL tu choi se roi ve du phong)
        if (physicalId != null) {
            try {
                Camera2Interop.Extender(previewBuilder).setPhysicalCameraId(physicalId)
            } catch (_: Exception) {
            }
        }
        val preview = previewBuilder.build().also {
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
        val captureBuilder = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setResolutionSelector(resolutionSelector)
            .setJpegQuality(92)
        if (physicalId != null) {
            try {
                Camera2Interop.Extender(captureBuilder).setPhysicalCameraId(physicalId)
            } catch (_: Exception) {
            }
        }
        val capture = captureBuilder.build()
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
            // Quay FULL khung 4:3 (khung dung khi cam doc) de crop khung
            // doc 9:16 xoay ben trong, luon du hinh khong meo. Pill
            // 1080p/4K o che do nay la chat luong khung nguon.
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.fromOrderedList(qualities))
                .setAspectRatio(AspectRatio.RATIO_4_3)
                .build()
            val builder = VideoCapture.Builder(recorder)
            if (physicalId != null) {
                try {
                    Camera2Interop.Extender(builder).setPhysicalCameraId(physicalId)
                } catch (_: Exception) {
                }
            }
            // 60fps tron goi theo yeu cau: yeu cau AE range co dinh
            // 60-60 neu cam bao ho tro (CONTROL_AE_AVAILABLE_TARGET_
            // FPS_RANGES co upper >= 60), khong thi 30-30. Recorder
            // 1.4.1 chua co setTargetFrameRate nen dung Camera2Interop.
            // Danh doi: pill 4K giu UHD 4:3 truoc de xuat du 1080x1920;
            // neu HAL khong ghep duoc UHD 4:3 + 60fps thi no co the tu
            // ha fps nguon, luc do pill 1080p (FHD 4:3) de dat 60 that
            // hon. Du nguon 30 hay 60, VortexTranscoder van xuat luoi
            // 60fps co dinh, goc tinh tung khung 60Hz.
            vortexCaptureFps = try {
                val infos = provider.availableCameraInfos
                val info = infos.firstOrNull {
                    targetCameraId != null &&
                        Camera2CameraInfo.from(it).cameraId == targetCameraId
                } ?: infos.firstOrNull {
                    it.lensFacing == CameraSelector.LENS_FACING_BACK
                }
                val ranges = info?.let {
                    Camera2CameraInfo.from(it).getCameraCharacteristic(
                        CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
                    )
                }
                if (ranges?.any { it.upper >= 60 } == true) 60 else 30
            } catch (_: Exception) {
                30
            }
            try {
                Camera2Interop.Extender(builder).setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                    Range(vortexCaptureFps, vortexCaptureFps)
                )
            } catch (_: Exception) {
            }
            builder.build().also {
                previewView.display?.let { display -> it.targetRotation = display.rotation }
            }
        } else null
        videoCapture = videoCap

        // Phan tich khung truc tiep cho Khung Dep: anh nho 640x360,
        // KEEP_ONLY_LATEST + throttle trong analyzer, chay thread nen.
        val analysis: ImageAnalysis? = if (mode == Mode.KHUNGDEP) {
            val analyzer = SmartFrameAnalyzer { suggestion ->
                runOnUiThread { onKhungSuggestion(suggestion) }
            }
            smartAnalyzer = analyzer
            val analysisBuilder = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(
                            AspectRatioStrategy(
                                AspectRatio.RATIO_16_9,
                                AspectRatioStrategy.FALLBACK_RULE_AUTO
                            )
                        )
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                Size(640, 360),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                            )
                        )
                        .build()
                )
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            if (physicalId != null) {
                try {
                    Camera2Interop.Extender(analysisBuilder).setPhysicalCameraId(physicalId)
                } catch (_: Exception) {
                }
            }
            analysisBuilder.build()
                .also { it.setAnalyzer(analysisExecutor, analyzer) }
        } else null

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
            camera = when {
                videoCap != null ->
                    provider.bindToLifecycle(this, selector, preview, videoCap)
                analysis != null -> try {
                    provider.bindToLifecycle(this, selector, preview, capture, analysis)
                } catch (_: Exception) {
                    // May khong ghep duoc 3 use case o do phan giai nay:
                    // bo phan tich, van chup duoc khung goc.
                    provider.unbindAll()
                    provider.bindToLifecycle(this, selector, preview, capture)
                }
                else ->
                    provider.bindToLifecycle(this, selector, preview, capture)
            }
        } catch (e: Exception) {
            if (targetCameraId != null || physicalId != null) {
                // Mo thang ong vat ly / physical stream that bai: am tham
                // roi ve camera logical + zoom so (khong thong bao)
                val stop = lensStops.getOrNull(selectedLens)
                bindCameraInternal(provider, null, stop?.ratio ?: 1f, null)
            } else {
                showCameraError("gắn camera", e)
            }
            return
        }

        boundCameraId = targetCameraId
        boundPhysicalId = physicalId
        boundLensRatio = when {
            targetCameraId != null ->
                lensStops.firstOrNull { it.cameraId == targetCameraId }?.ratio ?: 1f
            physicalId != null ->
                lensStops.firstOrNull { it.physicalId == physicalId }?.ratio ?: 1f
            else -> 1f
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

        // Ti le khung hien thi that (sau rotation) cho overlay ve dung
        // vung letterbox va kich thuoc khung crop
        try {
            val resInfo = preview.resolutionInfo
            if (resInfo != null) {
                val res = resInfo.resolution
                val rot = resInfo.rotationDegrees
                previewDisplayAspect = if (rot == 90 || rot == 270) {
                    res.height.toFloat() / res.width.toFloat()
                } else {
                    res.width.toFloat() / res.height.toFloat()
                }
                if (mode == Mode.VORTEX && !recording) showVortexPreviewStatic()
            }
        } catch (_: Exception) {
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
            // Quet ID an: vivo co the giau ong tele khoi cameraIdList
            // (MotionCam Pro tim thay ID an tren X300 Ultra bang cach quet).
            // Thu ID so 0..40 chua biet, doc duoc dac tinh thi ghi nhan.
            for (n in 0..40) {
                val hid = n.toString()
                if (backCams.any { it.id == hid }) continue
                try {
                    val hChars = manager.getCameraCharacteristics(hid)
                    if (hChars.get(CameraCharacteristics.LENS_FACING)
                        != CameraCharacteristics.LENS_FACING_BACK
                    ) continue
                    val focal = hChars.get(
                        CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS
                    )?.firstOrNull() ?: continue
                    val sensor = hChars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                        ?: continue
                    if (sensor.width <= 0f) continue
                    backCams.add(
                        CamInfo(hid, focal * 36f / sensor.width,
                            hChars.physicalCameraIds.isNotEmpty())
                    )
                } catch (_: Exception) {
                    // ID khong ton tai / bi khoa: bo qua
                }
            }
            cameraDebugReport = buildCameraDebugReport(manager, backCams.map {
                Triple(it.id, it.equiv, it.isLogical)
            }, primaryPhysicalIds)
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
                val physId = if (bindableId == null && (ratio > 1.4f || ratio < 0.85f)) info.id else null
                if (existing < 0) {
                    stops.add(LensStop(ratio, lensLabel(ratio), bindableId, physId))
                } else if (stops[existing].cameraId == null && bindableId != null) {
                    // Cung moc zoom: uu tien ID bind thang duoc
                    stops[existing] = stops[existing].copy(cameraId = bindableId, physicalId = null)
                } else if (stops[existing].cameraId == null &&
                    stops[existing].physicalId == null && physId != null
                ) {
                    stops[existing] = stops[existing].copy(physicalId = physId)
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

    /**
     * Bao cao debug camera: moi ID (ke ca ID an quet duoc), tieu cu quy
     * doi, logical/physical, CameraX co bind duoc khong. Ghi logcat tag
     * TimelapseCam + file camera-debug.txt trong bo nho app.
     */
    private fun buildCameraDebugReport(
        manager: CameraManager,
        cams: List<Triple<String, Float, Boolean>>,
        primaryPhysicalIds: Set<String>
    ): String {
        val sb = StringBuilder()
        sb.append("CameraX bind duoc: ").append(availableCameraIds.sorted().joinToString())
        sb.append("\nPhysical cua logical chinh: ")
            .append(primaryPhysicalIds.sorted().joinToString())
        sb.append("\n---\n")
        for ((id, equiv, isLogical) in cams.sortedBy { it.second }) {
            sb.append("ID ").append(id)
                .append(" · ").append(String.format(Locale.US, "%.0f", equiv)).append("mm")
                .append(if (isLogical) " · logical" else " · vat ly")
                .append(if (id in availableCameraIds) " · CameraX OK" else " · CameraX KHONG")
                .append(if (id in primaryPhysicalIds) " · physical chinh" else "")
                .append("\n")
            try {
                val chars = manager.getCameraCharacteristics(id)
                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                if (caps != null && caps.contains(
                        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA
                    )
                ) {
                    sb.append("   logical-multi, physical=")
                        .append(chars.physicalCameraIds.sorted().joinToString())
                        .append("\n")
                }
            } catch (_: Exception) {
            }
        }
        val report = sb.toString()
        try {
            android.util.Log.i("TimelapseCam", report)
            java.io.File(filesDir, "camera-debug.txt").writeText(report)
        } catch (_: Exception) {
        }
        return report
    }

    private fun showCameraDebugDialog() {
        val base = cameraDebugReport.ifEmpty {
            "Chua quet xong camera. Chup man hinh nay gui lai nhe."
        }
        // Trang thai bind THAT tai thoi diem mo dialog (v1.12 bao trong
        // vi report dung luc quet, truoc khi bind xong)
        val stop = lensStops.getOrNull(selectedLens)
        val report = base + "\n---\nDang bind: cameraId=" + (boundCameraId ?: "-") +
            " physicalId=" + (boundPhysicalId ?: "-") +
            "\nPill: " + (stop?.label ?: "-") +
            " ratio=" + String.format(Locale.US, "%.2f", boundLensRatio) +
            " zoom=" + String.format(Locale.US, "%.2f", currentZoom)
        AlertDialog.Builder(this)
            .setTitle("Debug ống kính (chụp màn hình gửi mình)")
            .setMessage(report)
            .setPositiveButton("Đóng", null)
            .show()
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
    private var lensZoomAnimator: ValueAnimator? = null

    /**
     * Bam pill ong kinh (v1.13): hieu ung zoom muot truoc, mo cam that sau
     * (yeu cau nguoi dung: an 3.7x zoom ra roi moi mo cam tele; ve 0.6x
     * zoom nguoc lai roi mo ultrawide ID vat ly). Zoom vao: phong preview
     * dan toi dung khung ong dich roi chuyen ong, reset scale khong nhay.
     * Zoom ra: chuyen ong truoc, preview dang phong to dung khung cu roi
     * thu dan ve 1. Bam pill khac giua chung: huy va nham lai muc tieu.
     */
    private fun applyLens(index: Int) {
        if (index !in lensStops.indices) return
        if (recording || encoding) return
        if (mode == Mode.KHUNGDEP) exitKhungZoom(animated = false)
        lensZoomAnimator?.cancel()
        lensZoomAnimator = null
        resetPreviewTransform()
        val fromRatio = (boundLensRatio * currentZoom).coerceAtLeast(0.1f)
        val toRatio = lensStops[index].ratio
        val factor = toRatio / fromRatio
        selectedLens = index
        buildLensRow()
        if (abs(factor - 1f) < 0.06f) {
            switchLensNow(index)
            return
        }
        if (factor > 1f) {
            // Zoom vao: phong preview muot ~550ms roi mo ong dich
            lensZoomAnimator = ValueAnimator.ofFloat(1f, factor).apply {
                duration = 550
                interpolator = android.view.animation.DecelerateInterpolator(1.4f)
                addUpdateListener {
                    val v = it.animatedValue as Float
                    previewView.pivotX = previewView.width / 2f
                    previewView.pivotY = previewView.height / 2f
                    previewView.scaleX = v
                    previewView.scaleY = v
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    private var cancelled = false
                    override fun onAnimationCancel(a: android.animation.Animator) {
                        cancelled = true
                    }
                    override fun onAnimationEnd(a: android.animation.Animator) {
                        if (cancelled) return
                        switchLensNow(index)
                        resetPreviewTransform()
                        if (mode == Mode.VORTEX && !recording) showVortexPreviewStatic()
                    }
                })
                start()
            }
        } else {
            // Zoom ra (ve 1x/0.6x ultrawide): mo ong rong truoc, preview
            // giu khung cu bang scale 1/factor roi thu muot ve 1
            switchLensNow(index)
            lensZoomAnimator = ValueAnimator.ofFloat(1f / factor, 1f).apply {
                duration = 550
                interpolator = android.view.animation.DecelerateInterpolator(1.4f)
                addUpdateListener {
                    val v = it.animatedValue as Float
                    previewView.pivotX = previewView.width / 2f
                    previewView.pivotY = previewView.height / 2f
                    previewView.scaleX = v
                    previewView.scaleY = v
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(a: android.animation.Animator) {
                        resetPreviewTransform()
                        if (mode == Mode.VORTEX && !recording) showVortexPreviewStatic()
                    }
                })
                start()
            }
        }
    }

    private fun switchLensNow(index: Int) {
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

        // Thu physical stream tele tren camera logical (ID an/physical)
        if (provider != null && stop.physicalId != null) {
            if (boundPhysicalId == stop.physicalId) {
                currentZoom = 1f
                try { camera?.cameraControl?.setZoomRatio(1f) } catch (_: Exception) {}
            } else {
                bindCamera(provider, null, 1f, stop.physicalId)
            }
            return
        }

        // Du phong am tham: camera logical + zoom so dung ti le ong
        if (provider != null && (boundCameraId != null || boundPhysicalId != null)) {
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
                    lastPhotoUri = null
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
            val elapsedSec = (System.currentTimeMillis() - recordStartMs) / 1000f
            val progress = (elapsedSec / vortexDurationSec).coerceIn(0f, 1f)
            val remainSec = max(0f, vortexDurationSec - elapsedSec)
            val dirText = if (vortexDirection > 0) "↻" else "↺"
            statsText.text = String.format(
                Locale.US,
                "● %.1f/%.0fs · còn %.1fs · %d%% · xoáy %s · %dfps",
                min(elapsedSec, vortexDurationSec), vortexDurationSec,
                remainSec, (progress * 100).toInt(), dirText, vortexCaptureFps
            )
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

    private fun readyHint(): String = when (mode) {
        Mode.VORTEX -> "Để máy yên, bấm quay để xoay đúng 1 vòng 360°"
        Mode.KHUNGDEP -> if (khungZoomed) {
            "Đã zoom tới khung đẹp · bấm nút chụp khi sẵn sàng"
        } else {
            "Khung đẹp hiện trên màn hình · chạm vào khung để zoom tới"
        }
        Mode.TIMELAPSE -> "Bấm để quay · chạm màn hình để lấy nét"
    }

    private fun switchMode(newMode: Mode) {
        if (recording || encoding || mode == newMode) return
        // Roi Khung Dep: bo zoom khung, an overlay, dung vong noi suy
        if (mode == Mode.KHUNGDEP) {
            exitKhungZoom(animated = false)
            Choreographer.getInstance().removeFrameCallback(khungFrameCallback)
            smartFrameOverlay.visibility = View.GONE
            khungTargetRect = null
            khungDisplayRect = null
        }
        mode = newMode
        if (mode == Mode.VORTEX) {
            if (!vortexQualityChosen) {
                use4k = true
                buildResolutionRow()
            }
            previewView.scaleType = PreviewView.ScaleType.FIT_CENTER
            showVortexPreviewStatic()
        } else {
            Choreographer.getInstance().removeFrameCallback(vortexPreviewFrameCallback)
            resetPreviewTransform()
            previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        if (mode == Mode.KHUNGDEP) {
            Choreographer.getInstance().postFrameCallback(khungFrameCallback)
        }
        buildModeRow()
        vortexOptions.visibility = if (mode == Mode.VORTEX) View.VISIBLE else View.GONE
        lutRow.visibility = if (mode == Mode.KHUNGDEP) View.VISIBLE else View.GONE
        applyPreviewGrade()
        titleText.text = when (mode) {
            Mode.VORTEX -> "QUAY XOÁY"
            Mode.KHUNGDEP -> "KHUNG ĐẸP"
            Mode.TIMELAPSE -> "TIMELAPSE"
        }
        subtitleText.text = when (mode) {
            Mode.VORTEX -> "Xoay đúng 1 vòng 360°, máy để yên"
            Mode.KHUNGDEP -> "AI gợi ý khung đẹp, chạm khung để zoom"
            Mode.TIMELAPSE -> "Tự giãn khung hình kiểu iPhone"
        }
        updateRecordButton()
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
        // Chot huong xuat theo huong cam may ngay luc bam quay
        vortexOutputLandscape = previewView.width > previewView.height
        previewView.display?.let { capture.targetRotation = it.rotation }
        val hasAudio = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        try {
            val pending = capture.output.prepareRecording(
                this, FileOutputOptions.Builder(rawFile).build()
            )
            if (hasAudio) pending.withAudioEnabled()
            recording = true
            vortexStoppedEarly = false
            vortexAutoStopping = false
            recordStartMs = System.currentTimeMillis()
            // Idle dung thang o 0 do; bam quay moi xoay dung mot vong
            // 360 do ease-in-out roi tu dung, dau cuoi deu dung thang.
            startVortexPreviewAnimation()
            handler.removeCallbacks(vortexAutoStopRunnable)
            handler.postDelayed(
                vortexAutoStopRunnable,
                (vortexDurationSec * 1000).toLong()
            )
            cancelZoomAnimation()
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            acquireWakeLock()
            updateRecordButton()
            setControlsEnabled(false)
            hintText.text = "Đang xoáy 1 vòng · để máy yên · bấm nút đỏ để dừng và xuất video"
            activeRecording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
                if (event is VideoRecordEvent.Finalize) {
                    onVortexFinalize(event, rawFile)
                }
            }
            handler.post(statsRunnable)
        } catch (e: Exception) {
            recording = false
            handler.removeCallbacks(vortexAutoStopRunnable)
            showVortexPreviewStatic()
            showCameraError("quay xoáy", e)
        }
    }

    /**
     * Dung quay xoay: tu dung sau dung mot vong (autoStop), hoac nguoi dung
     * bam nut do giua vong thi dung ngay va xuat video toi diem do (goc
     * xoay giu nguyen theo tien trinh vong du kien, chi file ngan hon).
     */
    private fun stopVortexRecording(autoStop: Boolean) {
        if (!recording) return
        vortexAutoStopping = autoStop
        vortexStoppedEarly = !autoStop
        handler.removeCallbacks(vortexAutoStopRunnable)
        if (autoStop) stopVortexPreviewAnimation() else returnVortexPreviewToUpright()
        hintText.text = "Đang dừng quay..."
        try {
            activeRecording?.stop()
        } catch (_: Exception) {
        }
        activeRecording = null
    }

    private fun onVortexFinalize(event: VideoRecordEvent.Finalize, rawFile: File) {
        recording = false
        handler.removeCallbacks(statsRunnable)
        handler.removeCallbacks(vortexAutoStopRunnable)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        releaseWakeLock()
        updateRecordButton()
        setControlsEnabled(true)
        val stoppedEarly = vortexStoppedEarly
        vortexStoppedEarly = false
        vortexAutoStopping = false
        // Dung som: preview dang xoay mem ve dung thang, dung cat ngang.
        if (!stoppedEarly) stopVortexPreviewAnimation()
        val recordedMs = System.currentTimeMillis() - recordStartMs
        if (stoppedEarly && recordedMs < 500) {
            rawFile.delete()
            statsText.text = "Sẵn sàng"
            hintText.text = readyHint()
            Toast.makeText(this, "Quay quá ngắn, thử lại nhé", Toast.LENGTH_SHORT).show()
            return
        }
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
        if (stoppedEarly) {
            Toast.makeText(this, "Đã dừng, đang xuất video", Toast.LENGTH_SHORT).show()
        }
        processVortex(rawFile, partialLoop = stoppedEarly)
    }

    private fun processVortex(rawFile: File, partialLoop: Boolean) {
        encoding = true
        encodingOverlay.visibility = View.VISIBLE
        encodeProgress.progress = 0
        encodeText.text = "0%"
        statsText.text = "Đang xử lý xoáy..."
        val direction = vortexDirection
        val durationSec = vortexDurationSec
        val outputLandscape = vortexOutputLandscape
        Thread {
            val outTemp = File(cacheDir, "vortex_temp.mp4").apply { delete() }
            val transcoder = VortexTranscoder(
                rawFile, outTemp, direction, durationSec, outputLandscape,
                partialLoop = partialLoop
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
                    lastPhotoUri = null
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


    // ---------- Che do Khung Dep (AI goi y khung) ----------
    // Luong ba buoc tach rieng theo yeu cau nguoi dung:
    // 1) Khung goi y hien thang tren preview.
    // 2) Cham vao khung = zoom muot toi khung do, TUYET DOI khong chup.
    // 3) Nguoi dung tu bam nut chup khi san sang, anh crop theo khung.

    /**
     * Nhan goi y tu analyzer (thread nen -> da chuyen ve main).
     * Hysteresis: khung moi chi thay khung cu khi diem hon ro (>10%)
     * hoac khung cu da cu (>1,2s) va khung moi lech han, tranh khung
     * nhay lung tung tung khung hinh. Cap nhat dich toi da ~2 lan/giay,
     * khung hien thi noi suy muot theo vsync trong khungFrameCallback.
     */
    private fun onKhungSuggestion(suggestion: SmartFrameAnalyzer.Suggestion) {
        if (mode != Mode.KHUNGDEP || khungZoomed || khungCapturing) return
        val now = System.currentTimeMillis()
        val current = khungTargetRect
        if (current != null) {
            if (now - khungLastAcceptMs < 450) return
            val iou = rectIou(current, suggestion.rect)
            val clearlyBetter = suggestion.score > khungTargetScore * 1.10f
            val stale = now - khungLastAcceptMs > 1200 && iou < 0.45f
            if (!clearlyBetter && !stale && iou > 0.40f) {
                // Khung cu van tot: chi truot dich nhe theo canh moi
                khungTargetRect = RectF(
                    current.left + (suggestion.rect.left - current.left) * 0.35f,
                    current.top + (suggestion.rect.top - current.top) * 0.35f,
                    current.right + (suggestion.rect.right - current.right) * 0.35f,
                    current.bottom + (suggestion.rect.bottom - current.bottom) * 0.35f
                )
                khungTargetLabel = "${suggestion.ruleLabel} · ${suggestion.aspectLabel}"
                khungLastAcceptMs = now
                return
            }
        }
        khungTargetRect = RectF(suggestion.rect)
        khungTargetLabel = "${suggestion.ruleLabel} · ${suggestion.aspectLabel}"
        khungTargetScore = suggestion.score
        khungLastAcceptMs = now
        if (khungDisplayRect == null) khungDisplayRect = RectF(suggestion.rect)
    }

    private fun rectIou(a: RectF, b: RectF): Float {
        val left = max(a.left, b.left)
        val top = max(a.top, b.top)
        val right = min(a.right, b.right)
        val bottom = min(a.bottom, b.bottom)
        if (right <= left || bottom <= top) return 0f
        val inter = (right - left) * (bottom - top)
        val union = a.width() * a.height() + b.width() * b.height() - inter
        return if (union > 0f) inter / union else 0f
    }

    /**
     * Doi toa do chuan hoa (theo khung hien thi 16:9) sang toa do view,
     * tinh ca phan FILL_CENTER cat mep khi ti le man hinh khac 16:9.
     */
    private fun normalizedToViewRect(rect: RectF): RectF {
        val viewW = previewView.width.toFloat()
        val viewH = previewView.height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return RectF()
        val aspect = previewDisplayAspect
        val dispW: Float
        val dispH: Float
        if (viewW / viewH > aspect) {
            dispW = viewW
            dispH = viewW / aspect
        } else {
            dispH = viewH
            dispW = viewH * aspect
        }
        val originX = (viewW - dispW) / 2f
        val originY = (viewH - dispH) / 2f
        return RectF(
            originX + rect.left * dispW,
            originY + rect.top * dispH,
            originX + rect.right * dispW,
            originY + rect.bottom * dispH
        )
    }

    /**
     * Cham man hinh o Khung Dep. Cham trong khung goi y = zoom toi khung
     * (chi zoom, khong chup). Cham ngoai khung = lay net nhu thuong.
     * Da zoom roi thi cham = lay net tai diem do (doi nguoc transform).
     */
    private fun handleKhungTap(x: Float, y: Float) {
        if (khungCapturing) return
        if (khungZoomed) {
            // Doi diem cham ve toa do preview chua bien doi de lay net dung
            val scale = previewView.scaleX
            val pivotX = previewView.pivotX
            val pivotY = previewView.pivotY
            val srcX = pivotX + (x - previewView.translationX - pivotX) / scale
            val srcY = pivotY + (y - previewView.translationY - pivotY) / scale
            focusAt(srcX, srcY)
            return
        }
        val display = khungDisplayRect
        if (display != null) {
            val viewRect = normalizedToViewRect(display)
            if (viewRect.contains(x, y)) {
                zoomToKhungFrame(RectF(display))
                return
            }
        }
        focusAt(x, y)
    }

    /**
     * Zoom preview muot toi khung goi y bang transform (scale + dich tam
     * khung ve tam man hinh) trong ~600ms. Anh chup that van la khung
     * day du phan giai roi crop dung vung nay, nen chat luong giu nguyen.
     * Buoc nay CHI zoom, khong chup anh.
     */
    private fun zoomToKhungFrame(rect: RectF) {
        val viewW = previewView.width.toFloat()
        val viewH = previewView.height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return
        val viewRect = normalizedToViewRect(rect)
        if (viewRect.width() < 24f || viewRect.height() < 24f) return
        khungLockedRect = RectF(rect)
        khungZoomed = true
        smartFrameOverlay.visibility = View.GONE
        btnExitFrame.visibility = View.VISIBLE
        hintText.text = readyHint()
        statsText.text = "Khung đẹp · $khungTargetLabel · chạm ✕ để về khung gốc"

        // FIT tron khung goi y trong man hinh, giu dung ti le khung
        // (3:4 van la 3:4, thu vien den hai ben/tren duoi). v1.12 dung
        // max() = fill man hinh nen zoom qua khung, cat mat canh khung.
        val targetScale = min(viewW / viewRect.width(), viewH / viewRect.height())
        val pivotX = viewRect.centerX()
        val pivotY = viewRect.centerY()
        val targetTx = viewW / 2f - pivotX
        val targetTy = viewH / 2f - pivotY
        previewView.pivotX = pivotX
        previewView.pivotY = pivotY
        animatePreviewTransform(
            fromScale = previewView.scaleX, toScale = targetScale,
            fromTx = previewView.translationX, toTx = targetTx,
            fromTy = previewView.translationY, toTy = targetTy
        )
    }

    /** Thoat zoom khung, ve khung goc muot; khung goi y hien lai. */
    private fun exitKhungZoom(animated: Boolean) {
        khungZoomAnimator?.cancel()
        khungZoomAnimator = null
        if (!khungZoomed && previewView.scaleX == 1f) {
            btnExitFrame.visibility = View.GONE
            return
        }
        khungZoomed = false
        khungLockedRect = null
        btnExitFrame.visibility = View.GONE
        if (mode == Mode.KHUNGDEP) {
            hintText.text = readyHint()
            statsText.text = "Sẵn sàng"
        }
        if (!animated) {
            previewView.scaleX = 1f
            previewView.scaleY = 1f
            previewView.translationX = 0f
            previewView.translationY = 0f
            return
        }
        animatePreviewTransform(
            fromScale = previewView.scaleX, toScale = 1f,
            fromTx = previewView.translationX, toTx = 0f,
            fromTy = previewView.translationY, toTy = 0f
        )
    }

    private fun animatePreviewTransform(
        fromScale: Float, toScale: Float,
        fromTx: Float, toTx: Float,
        fromTy: Float, toTy: Float
    ) {
        khungZoomAnimator?.cancel()
        khungZoomAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 600
            interpolator = android.view.animation.DecelerateInterpolator(1.6f)
            addUpdateListener {
                val t = it.animatedValue as Float
                val scale = fromScale + (toScale - fromScale) * t
                previewView.scaleX = scale
                previewView.scaleY = scale
                previewView.translationX = fromTx + (toTx - fromTx) * t
                previewView.translationY = fromTy + (toTy - fromTy) * t
            }
            start()
        }
    }

    /**
     * Nut chup o Khung Dep: chup khung day du phan giai, neu dang zoom
     * vao khung goi y thi crop dung vung do roi luu Pictures/KhungDep.
     * Chua zoom thi luu anh khung goc.
     */
    private fun captureKhungPhoto() {
        if (khungCapturing || encoding) return
        val capture = imageCapture
        if (capture == null) {
            Toast.makeText(this, "Camera chưa sẵn sàng", Toast.LENGTH_SHORT).show()
            return
        }
        khungCapturing = true
        val cropRect = if (khungZoomed) khungLockedRect?.let { RectF(it) } else null
        val rawFile = File(cacheDir, "khung_raw.jpg").apply { delete() }
        previewView.display?.let { capture.targetRotation = it.rotation }
        val options = ImageCapture.OutputFileOptions.Builder(rawFile).build()
        capture.takePicture(
            options,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    processKhungPhoto(rawFile, cropRect)
                }

                override fun onError(exception: ImageCaptureException) {
                    khungCapturing = false
                    Toast.makeText(
                        this@MainActivity, "Chụp thất bại, thử lại nhé",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        )
    }

    private fun processKhungPhoto(rawFile: File, cropRect: RectF?) {
        Thread {
            var savedUri: Uri? = null
            var thumb: Bitmap? = null
            try {
                var bitmap = BitmapFactory.decodeFile(rawFile.absolutePath)
                if (bitmap != null) {
                    // Xoay anh ve dung huong hien thi theo EXIF
                    val rotation = try {
                        when (ExifInterface(rawFile.absolutePath).getAttributeInt(
                            ExifInterface.TAG_ORIENTATION,
                            ExifInterface.ORIENTATION_NORMAL
                        )) {
                            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                            else -> 0f
                        }
                    } catch (_: Exception) {
                        0f
                    }
                    if (rotation != 0f) {
                        val matrix = Matrix().apply { postRotate(rotation) }
                        val rotated = Bitmap.createBitmap(
                            bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true
                        )
                        if (rotated !== bitmap) bitmap.recycle()
                        bitmap = rotated
                    }
                    // Crop dung vung khung goi y o do phan giai goc
                    if (cropRect != null) {
                        val x = (cropRect.left * bitmap.width).toInt()
                            .coerceIn(0, bitmap.width - 1)
                        val y = (cropRect.top * bitmap.height).toInt()
                            .coerceIn(0, bitmap.height - 1)
                        val w = (cropRect.width() * bitmap.width).toInt()
                            .coerceIn(1, bitmap.width - x)
                        val h = (cropRect.height() * bitmap.height).toInt()
                            .coerceIn(1, bitmap.height - y)
                        val cropped = Bitmap.createBitmap(bitmap, x, y, w, h)
                        if (cropped !== bitmap) bitmap.recycle()
                        bitmap = cropped
                    }
                    // Ap LUT mau da chon (Goc/Teal&Orange/Portra/Fuji)
                    if (selectedLut != ColorGrade.NONE) {
                        val graded = selectedLut.apply(bitmap)
                        if (graded !== bitmap) bitmap.recycle()
                        bitmap = graded
                    }
                    thumb = Bitmap.createScaledBitmap(
                        bitmap,
                        max(1, bitmap.width / 8), max(1, bitmap.height / 8), true
                    )
                    savedUri = savePhotoToMediaStore(bitmap)
                    bitmap.recycle()
                }
            } catch (_: Exception) {
            }
            rawFile.delete()
            runOnUiThread {
                khungCapturing = false
                if (savedUri != null) {
                    lastPhotoUri = savedUri
                    if (thumb != null) {
                        thumbView.setImageBitmap(thumb)
                        thumbView.visibility = View.VISIBLE
                    }
                    Toast.makeText(
                        this,
                        if (cropRect != null) {
                            "Đã lưu ảnh khung đẹp vào Pictures/KhungDep"
                        } else {
                            "Đã lưu ảnh vào Pictures/KhungDep"
                        },
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(
                        this, "Lưu ảnh thất bại, thử lại nhé", Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    private fun savePhotoToMediaStore(bitmap: Bitmap): Uri? {
        val name = "KhungDep_" +
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/KhungDep")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 94, out)
            } ?: return null
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (_: Exception) {
            try { resolver.delete(uri, null, null) } catch (_: Exception) {}
            null
        }
    }

    private fun buildModeRow() {
        modeRow.removeAllViews()
        listOf(
            Mode.TIMELAPSE to "TIMELAPSE",
            Mode.VORTEX to "QUAY XOÁY",
            Mode.KHUNGDEP to "KHUNG ĐẸP"
        )
            .forEach { (m, label) ->
                val pill = makePill(label, mode == m, small = true)
                pill.setOnClickListener { switchMode(m) }
                modeRow.addView(pill)
            }
    }

    /** Chip chon LUT mau o Khung Dep: Goc | Teal&Orange | Portra | Fuji. */
    private fun buildLutRow() {
        lutRow.removeAllViews()
        ColorGrade.values().forEach { grade ->
            val pill = makePill(grade.label, selectedLut == grade, small = true)
            pill.setOnClickListener {
                if (khungCapturing) return@setOnClickListener
                selectedLut = grade
                buildLutRow()
                applyPreviewGrade()
            }
            lutRow.addView(pill)
        }
    }

    /** Tint preview gan dung theo LUT (chi o Khung Dep), anh chup ap day du. */
    private fun applyPreviewGrade() {
        val matrix = if (mode == Mode.KHUNGDEP) selectedLut.previewMatrix() else null
        if (matrix == null) {
            previewView.setLayerPaint(null)
        } else {
            previewView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            previewView.setLayerPaint(
                Paint().apply { colorFilter = ColorMatrixColorFilter(matrix) }
            )
        }
    }

    private fun buildVortexRows() {
        vortexSpeedRow.removeAllViews()
        listOf(1 to "↻", -1 to "↺").forEach { (dir, label) ->
            val pill = makePill(label, vortexDirection == dir, small = true)
            pill.setOnClickListener {
                if (recording || encoding) return@setOnClickListener
                vortexDirection = dir
                buildVortexRows()
                if (mode == Mode.VORTEX) showVortexPreviewStatic()
            }
            vortexSpeedRow.addView(pill)
        }
        // Mot vong 360 do: Cham 14s, Vua 10s, Nhanh 6s.
        listOf(14f to "Chậm", 10f to "Vừa", 6f to "Nhanh").forEach { (duration, label) ->
            val pill = makePill(label, vortexDurationSec == duration, small = true)
            pill.setOnClickListener {
                if (recording || encoding) return@setOnClickListener
                vortexDurationSec = duration
                buildVortexRows()
                if (mode == Mode.VORTEX) showVortexPreviewStatic()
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
                setColor(
                    if (mode == Mode.KHUNGDEP) Color.WHITE
                    else Color.parseColor("#FF3B30")
                )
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
                if (mode == Mode.KHUNGDEP) exitKhungZoom(animated = false)
                if (mode == Mode.VORTEX) vortexQualityChosen = true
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
            // Nhan giu pill ong kinh: hien debug camera ID de chup man hinh
            pill.setOnLongClickListener {
                showCameraDebugDialog()
                true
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
