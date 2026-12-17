package com.veyn99mc.timelapse

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Chuyen dong Quay Xoay dung chung cho preview va transcode.
 *
 * Quy uoc dau: goc duong = NOI DUNG canh xoay theo chieu kim dong ho.
 * - Preview: Android View.rotation duong la theo chieu kim dong ho, xoay
 *   anh nguon theo +angle thi cua so crop doc (dang xoay nguoc trong nguon)
 *   ve dung thang va noi dung ben trong xoay +angle.
 * - Transcode: shader lay mau cua so crop xoay nguoc trong khung nguon
 *   (q = R(angle) * p trong toa do y huong len), cho noi dung xoay +angle.
 * Hai duong dung cung ham nay nen chieu/pha goc khop nhau.
 *
 * Kiem chung dau bang diem tren-giua khung, goc duong nho (pill ↻):
 * - Preview: View.rotation = +goc (Android xoay theo chieu kim dong ho).
 *   Diem tren-giua (0,-r) -> (r.sin, -r.cos): lech sang PHAI = xoay theo
 *   chieu kim dong ho. Dung ↻.
 * - Transcode: shader lay mau q = R(+goc) * p trong toa do GL y huong len.
 *   Lay mau xoay +goc thi hinh hien thi xoay nguoc lai trong he y-len,
 *   nhung man hinh y huong xuong lat nguoc them lan nua thanh theo chieu
 *   kim dong ho. Cu the: vat o tren-giua khung nguon q=(0,+hh) xuat hien
 *   o p = R(-goc) * q = (sin*hh, cos*hh) toa do GL, tuc tren-giua lech
 *   sang PHAI tren man hinh. Dung ↻, khop preview.
 * Pill ↺ la direction = -1, moi dau dao nguoc, ca hai duong cung nguoc
 * chieu kim dong ho.
 *
 * Mot lan quay = dung mot vong 360 do, dau cuoi deu dung thang.
 * Easing tron 65% tuyen tinh + 35% smootherstep: toc do gan deu nhu
 * vong lap cua vivo (min 0.65x, max ~1.31x toc do trung binh) thay vi
 * smootherstep thuan (0 -> 1.875x) khien dau/cuoi gan nhu dung yen roi
 * giua vong vot nhanh, cam giac khong muot/khung.
 */
object VortexMotion {
    fun angleAt(elapsedSec: Float, durationSec: Float, direction: Int): Float {
        if (durationSec <= 0f) return 0f
        return angleForProgress(elapsedSec / durationSec, direction)
    }

    fun angleForProgress(progress: Float, direction: Int): Float {
        val p = progress.coerceIn(0f, 1f)
        val smoother = p * p * p * (p * (p * 6f - 15f) + 10f)
        val eased = 0.65f * p + 0.35f * smoother
        return direction * 360f * eased
    }
}

/**
 * Quay Xoay (Vortex Shot) v1.8 kieu vivo X500 Pro Max: nguon quay FULL
 * khung 4:3, xuat video DOC 9:16 bang cach crop mot cua so 9:16 xoay
 * dung mot vong 360 do ben trong khung nguon. Cua so crop la khung 9:16
 * lon nhat ma duong cheo van nam trong canh ngan khung nguon
 * (cropW = min(W,H)/sqrt(1+(16/9)^2)) nen xoay o goc nao cung du hinh,
 * khong lo goc den, khong phong to gay meo. Output cap 1080x1920.
 *
 * Goc tung khung tinh tu timestamp khung / duration file, cung
 * VortexMotion.smootherstep voi preview, khong luong tu hoa goc.
 * Remux kem track tieng AAC goc (copy nguyen, khong encode lai tieng).
 */
class VortexTranscoder(
    private val inputFile: File,
    private val outputFile: File,
    /** +1 = xoay theo chieu kim dong ho, -1 = nguoc chieu */
    private val direction: Int,
    private val durationSec: Float,
    /** true = xuat ngang 16:9 (cam may ngang), false = doc 9:16 */
    private val outputLandscape: Boolean,
    /**
     * true = nguoi dung dung giua vong: goc tinh theo tien trinh vong du
     * kien [durationSec] roi cat file tai diem dung, khong keo gian thanh
     * tron mot vong. false = quay tron vong, chuan hoa theo duration file.
     */
    private val partialLoop: Boolean = false
) {

    /** Tra ve true neu xuat thanh cong. [hasAudio] bao co copy duoc tieng khong. */
    fun transcode(onProgress: (percent: Int) -> Unit): Result {
        val tempVideo = File(outputFile.parentFile, "vortex_video_temp.mp4").apply { delete() }
        return try {
            val info = probe() ?: return Result(false, false)
            if (!transcodeVideo(tempVideo, info, onProgress)) return Result(false, false)
            val hasAudio = remuxWithAudio(tempVideo, outputFile)
            Result(outputFile.length() > 0, hasAudio)
        } catch (e: Exception) {
            e.printStackTrace()
            Result(false, false)
        } finally {
            tempVideo.delete()
        }
    }

    data class Result(val ok: Boolean, val hasAudio: Boolean)

    private class VideoInfo(
        val width: Int,
        val height: Int,
        val rotationDeg: Int,
        val durationUs: Long,
        val fps: Int
    ) {
        val displayWidth: Int get() = if (rotationDeg == 90 || rotationDeg == 270) height else width
        val displayHeight: Int get() = if (rotationDeg == 90 || rotationDeg == 270) width else height
    }

    private fun probe(): VideoInfo? {
        val extractor = MediaExtractor()
        val retriever = MediaMetadataRetriever()
        try {
            extractor.setDataSource(inputFile.absolutePath)
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    format = f
                    break
                }
            }
            val fmt = format ?: return null
            val width = fmt.getInteger(MediaFormat.KEY_WIDTH)
            val height = fmt.getInteger(MediaFormat.KEY_HEIGHT)
            var rotation = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                fmt.getInteger(MediaFormat.KEY_ROTATION)
            } else 0
            var durationUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                fmt.getLong(MediaFormat.KEY_DURATION)
            } else 0L
            var fps = if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                fmt.getInteger(MediaFormat.KEY_FRAME_RATE)
            } else 30
            try {
                retriever.setDataSource(inputFile.absolutePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull()?.let { rotation = it }
                if (durationUs <= 0) {
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull()?.let { durationUs = it * 1000 }
                }
            } catch (_: Exception) {
            }
            if (fps <= 0) fps = 30
            val normRot = (((rotation % 360) + 360) % 360 + 45) / 90 * 90 % 360
            return VideoInfo(width, height, normRot, durationUs, fps)
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        } finally {
            extractor.release()
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    /**
     * Goc xoay tai timestamp [ptsUs], chuan hoa theo duration thuc cua file
     * de khung dau o 0 do va khung cuoi ve dung 360 do (dung thang), ke ca
     * khi Recorder khoi dong tre hon luc bam nut mot chut.
     */
    private fun angleAt(ptsUs: Long, durationUs: Long): Float {
        val progress = if (partialLoop && durationSec > 0f) {
            (ptsUs / 1_000_000f) / durationSec
        } else if (durationUs > 0) {
            ptsUs.toFloat() / durationUs.toFloat()
        } else if (durationSec > 0f) {
            (ptsUs / 1_000_000f) / durationSec
        } else {
            0f
        }
        return VortexMotion.angleForProgress(progress, direction)
    }

    private fun transcodeVideo(
        tempVideo: File,
        info: VideoInfo,
        onProgress: (percent: Int) -> Unit
    ): Boolean {
        // Cua so crop lon nhat xoay duoc moi goc trong khung nguon hien thi
        // (display): duong cheo cua so = canh ngan khung nguon. Ti le theo
        // huong cam may luc bam quay: doc 9:16, ngang 16:9. Tam xoay la
        // dung tam khung (cropHalf/displayHalf deu quanh tam).
        val dispW = info.displayWidth.toFloat()
        val dispH = info.displayHeight.toFloat()
        val cropAspect = if (outputLandscape) 16f / 9f else 9f / 16f
        val cropW = minOf(dispW, dispH) /
            sqrt(1f + (1f / cropAspect) * (1f / cropAspect))
        var outW = minOf(if (outputLandscape) 1920f else 1080f, cropW).toInt()
        outW = max(2, outW / 2 * 2)
        var outH = (outW / cropAspect).toInt()
        outH = max(2, outH / 2 * 2)
        // Kich thuoc cua so crop tren khung nguon (pixel), ti le khop dung
        // ti le output sau lam tron chan de khong meo du 0.1%
        val cropWinW = cropW
        val cropWinH = cropW * outH.toFloat() / outW.toFloat()
        // Xuat luoi 60fps: goc xoay noi suy theo timestamp tung khung
        // xuat, ke ca khi nguon 30fps, de vong xoay muot khong khuc.
        val outFps = if (info.fps >= 25) 60 else info.fps.coerceAtLeast(1)
        val frameDurUs = 1_000_000L / outFps
        val bitrate = (outW.toLong() * outH * outFps * 0.12).toInt()
            .coerceIn(4_000_000, 40_000_000)

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var egl: EglCore? = null
        var surfaceTexture: SurfaceTexture? = null
        var decoderSurface: Surface? = null
        try {
            extractor.setDataSource(inputFile.absolutePath)
            var videoTrack = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    videoTrack = i
                    inputFormat = f
                    break
                }
            }
            if (videoTrack < 0 || inputFormat == null) return false
            extractor.selectTrack(videoTrack)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return false

            // Encoder + EGL truoc de co texture dich cho decoder
            val encodeFormat = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, outFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(encodeFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val encoderSurface = encoder.createInputSurface()
            encoder.start()

            egl = EglCore(encoderSurface, outW, outH)
            val renderer = VortexRenderer()
            renderer.setup(info.rotationDeg)

            surfaceTexture = SurfaceTexture(renderer.textureId)
            surfaceTexture.setDefaultBufferSize(info.width, info.height)
            val frameSync = FrameSync()
            surfaceTexture.setOnFrameAvailableListener { frameSync.signal() }
            decoderSurface = Surface(surfaceTexture)

            // ROOT CAUSE loi lech 90 do o v1.8: format tu MediaExtractor
            // chua KEY_ROTATION, va decoder tren vivo TU xoay khung khi
            // render len Surface theo metadata do. Shader lai xoay them
            // mot lan nua theo uRotMatrix -> xoay hai lan, canh bat dau
            // nam ngang (+90 do theo kim dong ho), chi dung thang khi
            // goc vong toi 270 do (~6-7 giay). Cach sua: dua vao decoder
            // format KHONG co KEY_ROTATION de lay buffer tho nguyen ban,
            // chi shader xoay mot lan duy nhat theo bang duoi day.
            // Bang kiem chung (diem tren-giua khung dung thang, uv v=1
            // la mep tren; su/sv la UV buffer tho, sv=1 mep tren buffer):
            //  rot=0:   (su,sv)=(u,v)       tren-giua -> tren-giua buffer
            //  rot=90:  (su,sv)=(1-v,u)     tren-giua -> trai-giua buffer
            //           (buffer xoay 90 CW thi mep trai thanh mep tren)
            //  rot=180: (su,sv)=(1-u,1-v)   tren-giua -> duoi-giua buffer
            //  rot=270: (su,sv)=(v,1-u)     tren-giua -> phai-giua buffer
            //           (buffer xoay 270 CW thi mep phai thanh mep tren)
            // o goc vong 0 canh dung thang dung nhu preview idle, ca
            // khi cam doc (rot 90/270) lan cam ngang (rot 0/180).
            val decoderFormat = MediaFormat.createVideoFormat(
                mime, info.width, info.height
            )
            for (key in listOf("csd-0", "csd-1", "csd-2")) {
                if (inputFormat.containsKey(key)) {
                    inputFormat.getByteBuffer(key)?.let {
                        decoderFormat.setByteBuffer(key, it)
                    }
                }
            }
            if (inputFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                decoderFormat.setInteger(
                    MediaFormat.KEY_FRAME_RATE,
                    inputFormat.getInteger(MediaFormat.KEY_FRAME_RATE)
                )
            }
            decoderFormat.setInteger(
                MediaFormat.KEY_MAX_INPUT_SIZE, info.width * info.height * 3 / 2
            )
            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(decoderFormat, decoderSurface, null, 0)
            decoder.start()

            muxer = MediaMuxer(tempVideo.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxerTrack = -1
            var muxerStarted = false
            val bufferInfo = MediaCodec.BufferInfo()

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) encoder.signalEndOfInputStream()
                while (true) {
                    val status = encoder.dequeueOutputBuffer(bufferInfo, 10_000)
                    when {
                        status == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) return
                        }
                        status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            check(!muxerStarted) { "format changed twice" }
                            muxerTrack = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                        status >= 0 -> {
                            val encoded = encoder.getOutputBuffer(status)
                            if (encoded != null && bufferInfo.size > 0 && muxerStarted) {
                                encoded.position(bufferInfo.offset)
                                encoded.limit(bufferInfo.offset + bufferInfo.size)
                                muxer.writeSampleData(muxerTrack, encoded, bufferInfo)
                            }
                            encoder.releaseOutputBuffer(status, false)
                            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                        }
                    }
                }
            }

            var inputDone = false
            var outputDone = false
            var nextGridUs = -1L
            var lastDecodedPtsUs = -1L
            while (!outputDone) {
                if (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val inBuffer = decoder.getInputBuffer(inIndex)
                        val sampleSize = if (inBuffer != null) {
                            extractor.readSampleData(inBuffer, 0)
                        } else -1
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(
                                inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(
                                inIndex, 0, sampleSize, extractor.sampleTime, 0
                            )
                            extractor.advance()
                        }
                    }
                }

                val outIndex = decoder.dequeueOutputBuffer(bufferInfo, 10_000)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        // cho khung tiep theo
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        // khong can xu ly
                    }
                    outIndex >= 0 -> {
                        val isEos = bufferInfo.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        val doRender = bufferInfo.size > 0
                        decoder.releaseOutputBuffer(outIndex, doRender)
                        if (doRender) {
                            frameSync.await()
                            surfaceTexture.updateTexImage()
                            val ptsUs = bufferInfo.presentationTimeUs
                            // Bo khung trung timestamp / khong don dieu de
                            // goc khong nhay va muxer khong loi thu tu.
                            if (ptsUs > lastDecodedPtsUs) {
                                lastDecodedPtsUs = ptsUs
                                if (nextGridUs < 0) nextGridUs = ptsUs
                                // Phat khung tren luoi deu outFps: neu nguon
                                // rot khung (VFR), van phat khung noi suy
                                // goc bang texture hien tai de vong xoay
                                // tiep tuc muot thay vi khuc lai.
                                var emitted = 0
                                while (nextGridUs <= ptsUs && emitted < 90) {
                                    renderer.draw(
                                        surfaceTexture,
                                        angleAt(nextGridUs, info.durationUs),
                                        cropWinW / 2f,
                                        cropWinH / 2f,
                                        dispW / 2f,
                                        dispH / 2f
                                    )
                                    egl.setPresentationTime(nextGridUs * 1000)
                                    egl.swapBuffers()
                                    nextGridUs += frameDurUs
                                    emitted++
                                }
                                if (nextGridUs <= ptsUs) {
                                    nextGridUs = ptsUs + frameDurUs
                                }
                                if (info.durationUs > 0) {
                                    onProgress(
                                        (ptsUs * 100 / info.durationUs)
                                            .toInt().coerceIn(0, 100)
                                    )
                                }
                            }
                        }
                        drainEncoder(false)
                        if (isEos) outputDone = true
                    }
                }
            }
            // Phat not cac khung luoi cuoi toi het duration de vong ket
            // thuc dung 360 do (dung thang) bang texture khung cuoi.
            if (nextGridUs >= 0 && info.durationUs > 0 &&
                nextGridUs <= info.durationUs
            ) {
                var emitted = 0
                while (nextGridUs <= info.durationUs && emitted < 90) {
                    renderer.draw(
                        surfaceTexture,
                        angleAt(nextGridUs, info.durationUs),
                        cropWinW / 2f,
                        cropWinH / 2f,
                        dispW / 2f,
                        dispH / 2f
                    )
                    egl.setPresentationTime(nextGridUs * 1000)
                    egl.swapBuffers()
                    nextGridUs += frameDurUs
                    emitted++
                }
            }
            drainEncoder(true)
            onProgress(100)
            return muxerStarted && tempVideo.length() > 0
        } catch (e: Exception) {
            e.printStackTrace()
            return false
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            decoderSurface?.release()
            surfaceTexture?.release()
            egl?.release()
            extractor.release()
        }
    }

    /**
     * Remux video da xoay + track tieng cua file goc, chen mau theo timestamp.
     * Tra ve true neu co track tieng va copy thanh cong.
     */
    private fun remuxWithAudio(videoFile: File, outFile: File): Boolean {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            var videoTrack = -1
            for (i in 0 until videoExtractor.trackCount) {
                val f = videoExtractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    videoTrack = i
                    break
                }
            }
            if (videoTrack < 0) return false
            videoExtractor.selectTrack(videoTrack)

            var audioTrack = -1
            try {
                audioExtractor.setDataSource(inputFile.absolutePath)
                for (i in 0 until audioExtractor.trackCount) {
                    val f = audioExtractor.getTrackFormat(i)
                    if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                        audioTrack = i
                        break
                    }
                }
            } catch (_: Exception) {
                audioTrack = -1
            }
            if (audioTrack >= 0) audioExtractor.selectTrack(audioTrack)

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVideoTrack = muxer.addTrack(videoExtractor.getTrackFormat(videoTrack))
            val outAudioTrack = if (audioTrack >= 0) {
                muxer.addTrack(audioExtractor.getTrackFormat(audioTrack))
            } else -1
            muxer.start()

            val buffer = ByteBuffer.allocate(1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var videoDone = false
            var audioDone = audioTrack < 0
            while (!videoDone || !audioDone) {
                val videoTime = if (videoDone) Long.MAX_VALUE else videoExtractor.sampleTime
                val audioTime = if (audioDone) Long.MAX_VALUE else audioExtractor.sampleTime
                if (videoTime < 0 && !videoDone) videoDone = true
                if (audioTime < 0 && !audioDone) audioDone = true
                if (videoDone && audioDone) break
                val useVideo = !videoDone && (audioDone || videoTime <= audioTime)
                val extractor = if (useVideo) videoExtractor else audioExtractor
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) {
                    if (useVideo) videoDone = true else audioDone = true
                    continue
                }
                info.offset = 0
                info.size = size
                info.presentationTimeUs = extractor.sampleTime
                info.flags = if (extractor.sampleFlags and
                    MediaExtractor.SAMPLE_FLAG_SYNC != 0
                ) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                muxer.writeSampleData(
                    if (useVideo) outVideoTrack else outAudioTrack, buffer, info
                )
                extractor.advance()
            }
            muxer.stop()
            return audioTrack >= 0
        } catch (e: Exception) {
            e.printStackTrace()
            // Remux loi: van tra file video khong tieng neu da co
            return try {
                if (outFile.length() == 0L) videoFile.copyTo(outFile, overwrite = true)
                false
            } catch (_: Exception) {
                false
            }
        } finally {
            try { muxer?.release() } catch (_: Exception) {}
            videoExtractor.release()
            audioExtractor.release()
        }
    }

    private class FrameSync {
        private var available = false
        @Synchronized
        fun signal() {
            available = true
            (this as Object).notifyAll()
        }
        @Synchronized
        fun await() {
            var waited = 0L
            while (!available && waited < 2000) {
                (this as Object).wait(100)
                waited += 100
            }
            available = false
        }
    }

    private class EglCore(surface: Surface, width: Int, height: Int) {
        private val display: EGLDisplay
        private val context: EGLContext
        private val eglSurface: EGLSurface

        init {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            EGL14.eglInitialize(display, version, 0, version, 1)
            val attribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, numConfigs, 0)
            val config = configs[0]
            val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
            val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(display, config, surface, surfaceAttribs, 0)
            EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)
            GLES20.glViewport(0, 0, width, height)
        }

        fun setPresentationTime(nanos: Long) {
            android.opengl.EGLExt.eglPresentationTimeANDROID(display, eglSurface, nanos)
        }

        fun swapBuffers() {
            EGL14.eglSwapBuffers(display, eglSurface)
        }

        fun release() {
            EGL14.eglMakeCurrent(
                display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
            )
            EGL14.eglDestroySurface(display, eglSurface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
    }

    private class VortexRenderer {
        var textureId = 0
            private set
        private var program = 0
        private var positionHandle = 0
        private var cosSinHandle = 0
        private var cropHalfHandle = 0
        private var displayHalfHandle = 0
        private var stMatrixHandle = 0
        private var rotMatrixHandle = 0
        private val stMatrix = FloatArray(16)

        private val vertexBuffer: FloatBuffer = floatBuffer(
            floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        )

        fun setup(rotationDeg: Int) {
            val vertexShader = compileShader(
                GLES20.GL_VERTEX_SHADER,
                """
                attribute vec4 aPosition;
                uniform vec2 uCosSin;
                uniform vec2 uCropHalf;
                uniform vec2 uDisplayHalf;
                uniform mat4 uSTMatrix;
                uniform mat3 uRotMatrix;
                varying vec2 vTexCoord;
                void main() {
                    gl_Position = aPosition;
                    // Diem trong cua so crop (pixel khung hien thi, tam = 0,0)
                    vec2 p = aPosition.xy * uCropHalf;
                    // Xoay cua so crop trong khung nguon dung thang. Goc duong
                    // = noi dung video xoay theo chieu kim dong ho (cua so crop
                    // tren khung nguon xoay nguoc lai, khop overlay preview).
                    float c = uCosSin.x;
                    float s = uCosSin.y;
                    vec2 q = vec2(c * p.x - s * p.y, s * p.x + c * p.y);
                    vec2 uv = q / uDisplayHalf * 0.5 + 0.5;
                    // Doi UV khung dung thang sang UV buffer goc theo rotation metadata
                    vec2 srcUv = (uRotMatrix * vec3(uv, 1.0)).xy;
                    vTexCoord = (uSTMatrix * vec4(srcUv, 0.0, 1.0)).xy;
                }
                """.trimIndent()
            )
            val fragmentShader = compileShader(
                GLES20.GL_FRAGMENT_SHADER,
                """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 vTexCoord;
                uniform samplerExternalOES uTexture;
                void main() {
                    gl_FragColor = texture2D(uTexture, vTexCoord);
                }
                """.trimIndent()
            )
            program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, vertexShader)
            GLES20.glAttachShader(program, fragmentShader)
            GLES20.glLinkProgram(program)
            positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
            cosSinHandle = GLES20.glGetUniformLocation(program, "uCosSin")
            cropHalfHandle = GLES20.glGetUniformLocation(program, "uCropHalf")
            displayHalfHandle = GLES20.glGetUniformLocation(program, "uDisplayHalf")
            stMatrixHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")
            rotMatrixHandle = GLES20.glGetUniformLocation(program, "uRotMatrix")

            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            textureId = textures[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
            )

            // Ma tran UV dung thang -> UV buffer goc (cot-chinh, mat3).
            // rotation = goc phai xoay buffer theo chieu kim dong ho de dung thang.
            val rot = when (rotationDeg) {
                // (su, sv) = (1 - v, u)
                90 -> floatArrayOf(0f, 1f, 0f, -1f, 0f, 0f, 1f, 0f, 1f)
                // (su, sv) = (1 - u, 1 - v)
                180 -> floatArrayOf(-1f, 0f, 0f, 0f, -1f, 0f, 1f, 1f, 1f)
                // (su, sv) = (v, 1 - u)
                270 -> floatArrayOf(0f, -1f, 0f, 1f, 0f, 0f, 0f, 1f, 1f)
                else -> floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
            }
            GLES20.glUseProgram(program)
            GLES20.glUniformMatrix3fv(rotMatrixHandle, 1, false, rot, 0)
        }

        fun draw(
            surfaceTexture: SurfaceTexture,
            angleDeg: Float,
            cropHalfW: Float,
            cropHalfH: Float,
            displayHalfW: Float,
            displayHalfH: Float
        ) {
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            surfaceTexture.getTransformMatrix(stMatrix)
            GLES20.glUniformMatrix4fv(stMatrixHandle, 1, false, stMatrix, 0)
            val rad = Math.toRadians(angleDeg.toDouble())
            GLES20.glUniform2f(cosSinHandle, cos(rad).toFloat(), sin(rad).toFloat())
            GLES20.glUniform2f(cropHalfHandle, cropHalfW, cropHalfH)
            GLES20.glUniform2f(displayHalfHandle, displayHalfW, displayHalfH)
            GLES20.glEnableVertexAttribArray(positionHandle)
            GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(positionHandle)
        }

        private fun compileShader(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            return shader
        }

        private fun floatBuffer(values: FloatArray): FloatBuffer {
            val buffer = ByteBuffer.allocateDirect(values.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            buffer.put(values)
            buffer.position(0)
            return buffer
        }
    }
}
