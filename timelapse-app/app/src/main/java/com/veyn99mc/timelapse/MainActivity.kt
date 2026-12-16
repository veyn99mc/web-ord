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
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max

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

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var minZoom = 1f
    private var maxZoom = 1f
    private var currentZoom = 1f
    private var zoomAnimator: ValueAnimator? = null
    private var pinchDetector: ScaleGestureDetector? = null
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchDownMs = 0L
    private var pinchHappened = false

    private data class LensStop(val ratio: Float, val label: String)
    private var lensStops: List<LensStop> = listOf(LensStop(1f, "1x"))
    private var selectedLens = 0
    private var lensDetected = false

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

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                permissionOverlay.visibility = View.GONE
                startCamera()
            } else {
                permissionOverlay.visibility = View.VISIBLE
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

        previewView.scaleType = PreviewView.ScaleType.FILL_CENTER

        setupRecordButton()
        buildResolutionRow()
        styleSideButton(btnLock, false)
        styleSideButton(btnGrid, false)
        buildLensRow()

        btnRecord.setOnClickListener {
            if (encoding) return@setOnClickListener
            if (recording) stopRecording() else startRecording()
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
                        selectedLens = lensStops.indices.minByOrNull {
                            abs(ln(currentZoom / lensStops[it].ratio))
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
                    bindCamera(provider)
                } catch (e: Exception) {
                    showCameraError("khởi tạo CameraX", e)
                }
            }, ContextCompat.getMainExecutor(this))
        } catch (e: Exception) {
            showCameraError("khởi tạo CameraX", e)
        }
    }

    private fun bindCamera(provider: ProcessCameraProvider) {
        try {
            bindCameraInternal(provider)
        } catch (e: Exception) {
            showCameraError("gắn camera", e)
        }
    }

    private fun bindCameraInternal(provider: ProcessCameraProvider) {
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

        try {
            provider.unbindAll()
            camera = provider.bindToLifecycle(
                this, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture
            )
        } catch (e: Exception) {
            Toast.makeText(this, "Không mở được camera: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }

        camera?.cameraInfo?.zoomState?.observe(this) { state ->
          try {
            if (state != null) {
                minZoom = state.minZoomRatio
                maxZoom = state.maxZoomRatio
                currentZoom = state.zoomRatio
                if (!lensDetected) {
                    lensDetected = true
                    lensStops = detectLensStops()
                    selectedLens = lensStops.indexOfFirst { abs(it.ratio - 1f) < 0.15f }
                        .takeIf { it >= 0 } ?: 0
                    buildLensRow()
                    applyLens(selectedLens, animate = false)
                }
            }
          } catch (e: Exception) {
              showCameraError("đọc ống kính", e)
          }
        }
    }

    /**
     * Doc tieu cu cac ong kinh vat ly cua camera sau (logical multi-camera)
     * de tinh cac moc zoom: goc sieu rong / chinh / tele.
     * Ap dung bang setZoomRatio tren camera logical, HAL tu chuyen ong kinh that.
     */
    private fun detectLensStops(): List<LensStop> {
        val equivs = mutableListOf<Float>()
        try {
            val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            for (id in manager.cameraIdList) {
                val chars = manager.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING)
                    != CameraCharacteristics.LENS_FACING_BACK
                ) continue
                val physicalIds = chars.physicalCameraIds
                val idsToCheck = if (physicalIds.isNotEmpty()) physicalIds else setOf(id)
                for (pid in idsToCheck) {
                    val pChars = manager.getCameraCharacteristics(pid)
                    val focal = pChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                        ?.firstOrNull() ?: continue
                    val sensor = pChars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                        ?: continue
                    if (sensor.width <= 0f) continue
                    equivs.add(focal * 36f / sensor.width)
                }
                if (equivs.isNotEmpty()) break
            }
        } catch (_: Exception) {
            // roi xuong phuong an du phong ben duoi
        }

        if (equivs.size >= 2) {
            val mainEquiv = equivs.minByOrNull { abs(it - 24f) } ?: 24f
            val ratios = equivs.map { it / mainEquiv }
                .filter { it in 0.4f..6f }
                .sorted()
            val deduped = mutableListOf<Float>()
            for (r in ratios) {
                if (deduped.none { abs(it - r) < 0.15f }) deduped.add(r)
            }
            if (deduped.size >= 2) {
                return deduped.map { LensStop(it, lensLabel(it)) }
            }
        }

        // Du phong: suy tu khoang zoom ma CameraX bao.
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

    private fun applyLens(index: Int, animate: Boolean = true) {
        if (index !in lensStops.indices) return
        selectedLens = index
        buildLensRow()
        val target = lensStops[index].ratio.coerceIn(minZoom, maxZoom)
        if (animate && !recording && !encoding) {
            animateZoomTo(target)
        } else {
            cancelZoomAnimation()
            currentZoom = target
            try {
                camera?.cameraControl?.setZoomRatio(target)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Zoom tu tu theo thang log (cam giac deu nhu keo zoom tay) trong ~500ms.
     * HAL van tu chuyen ong kinh vat ly khi qua nguong, nhung ty le thay doi
     * dan dan nen khong con nhay bup nhu truoc.
     */
    private fun animateZoomTo(target: Float) {
        cancelZoomAnimation()
        val start = currentZoom.coerceIn(minZoom, maxZoom)
        if (abs(ln(target / start)) < 0.01f) {
            currentZoom = target
            try {
                camera?.cameraControl?.setZoomRatio(target)
            } catch (_: Exception) {
            }
            return
        }
        val animator = ValueAnimator.ofFloat(ln(start), ln(target)).apply {
            duration = 500
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                val ratio = exp(anim.animatedValue as Float)
                    .coerceIn(minZoom, maxZoom)
                currentZoom = ratio
                try {
                    camera?.cameraControl?.setZoomRatio(ratio)
                } catch (_: Exception) {
                }
            }
        }
        zoomAnimator = animator
        animator.start()
    }

    private fun cancelZoomAnimation() {
        zoomAnimator?.cancel()
        zoomAnimator = null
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
            hintText.text = "Bấm để quay · chạm màn hình để lấy nét"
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
                hintText.text = "Bấm để quay · chạm màn hình để lấy nét"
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

    private fun saveToMediaStore(tempFile: File): Uri? {
        val name = "Timelapse_" +
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Timelapse")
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
                startCamera()
                // giu nguyen ong kinh dang chon sau khi bind lai
                handler.postDelayed({ applyLens(selectedLens, animate = false) }, 600)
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
