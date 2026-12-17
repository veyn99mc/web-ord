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
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Quay Xoay (Vortex Shot): doc MP4 quay thuong, ve lai tung khung hinh qua
 * OpenGL voi goc xoay tang dan theo thoi gian (may dung yen, khung hinh tu
 * xoay), phong to vua du de khong lo goc den, encode lai H.264 roi remux
 * kem track tieng AAC goc (copy nguyen, khong encode lai tieng).
 *
 * Goc xoay chay kieu ping-pong: 0 -> totalAngle -> 0 -> totalAngle... nen
 * khong bi nhay hinh o diem lap lai nhu khi reset thang tu 180 ve 0.
 * Scale cover thay doi mem theo goc (scale co dinh o muc te nhat se phai
 * zoom ~1.78x voi khung 16:9, mat net rat nhieu).
 */
class VortexTranscoder(
    private val inputFile: File,
    private val outputFile: File,
    private val totalAngleDeg: Float,
    /** +1 = xoay theo chieu kim dong ho, -1 = nguoc chieu */
    private val direction: Int,
    private val speedDegPerSec: Float,
    private val maxLongEdge: Int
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
            return VideoInfo(width, height, ((rotation % 360) + 360) % 360, durationUs, fps)
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        } finally {
            extractor.release()
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    /** Goc xoay (do, duong = theo chieu kim dong ho) tai thoi diem [seconds]. */
    private fun angleAt(seconds: Float): Float {
        if (totalAngleDeg <= 0f) return 0f
        val travelled = speedDegPerSec * seconds
        val cycle = 2f * totalAngleDeg
        val phase = travelled % cycle
        val magnitude = if (phase <= totalAngleDeg) phase else cycle - phase
        return direction * magnitude
    }

    /**
     * Scale nho nhat de khung da xoay [angleDeg] van phu kin khung xuat
     * ti le [aspect] (rong/cao), khong lo goc den. Dieu kien tu 4 goc khung xuat
     * phai nam trong khung nguon da xoay.
     */
    private fun coverScale(angleDeg: Float, aspect: Float): Float {
        val rad = Math.toRadians(abs(angleDeg).toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        // Goc khung xuat p=(±aspect,±1), q = R(angle)*p/scale phai nam trong
        // khung nguon |q.x|<=aspect, |q.y|<=1:
        //   scale >= c + s/aspect   (tu |q.x|)
        //   scale >= aspect*s + c   (tu |q.y|)
        // Ban 1.4 viet nham so hang thu hai thanh |c - aspect*s| nen o khung
        // ngang 16:9 scale bi thieu nang (45 do: 1.10 thay vi 1.96), UV vuot
        // khoi [0,1] va CLAMP_TO_EDGE keo lech pixel o mep thanh vet meo khung.
        return max(c + s / aspect, aspect * s + c).coerceAtLeast(1f)
    }

    private fun transcodeVideo(
        tempVideo: File,
        info: VideoInfo,
        onProgress: (percent: Int) -> Unit
    ): Boolean {
        var outW = info.displayWidth
        var outH = info.displayHeight
        val longEdge = max(outW, outH)
        if (longEdge > maxLongEdge) {
            val scale = maxLongEdge.toFloat() / longEdge
            outW = (outW * scale).toInt()
            outH = (outH * scale).toInt()
        }
        outW = max(2, outW / 2 * 2)
        outH = max(2, outH / 2 * 2)
        val bitrate = (outW.toLong() * outH * info.fps * 0.18).toInt()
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
                setInteger(MediaFormat.KEY_FRAME_RATE, info.fps)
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

            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(inputFormat, decoderSurface, null, 0)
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
            val aspect = outW.toFloat() / outH.toFloat()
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
                            val angle = angleAt(ptsUs / 1_000_000f)
                            renderer.draw(
                                surfaceTexture,
                                aspect,
                                angle,
                                coverScale(angle, aspect)
                            )
                            egl.setPresentationTime(ptsUs * 1000)
                            egl.swapBuffers()
                            if (info.durationUs > 0) {
                                onProgress(
                                    (ptsUs * 100 / info.durationUs).toInt().coerceIn(0, 100)
                                )
                            }
                        }
                        drainEncoder(false)
                        if (isEos) outputDone = true
                    }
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
        private var aspectHandle = 0
        private var cosSinHandle = 0
        private var scaleHandle = 0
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
                uniform float uAspect;
                uniform vec2 uCosSin;
                uniform float uScale;
                uniform mat4 uSTMatrix;
                uniform mat3 uRotMatrix;
                varying vec2 vTexCoord;
                void main() {
                    gl_Position = aPosition;
                    // Toa do khung xuat trong khong gian ti le (y chuan hoa -1..1)
                    vec2 p = vec2(aPosition.x * uAspect, aPosition.y);
                    // Xoay nguoc goc xoáy de lay mau tu khung nguon dung thang.
                    // Goc duong = theo chieu kim dong ho tren man hinh (y huong len
                    // trong GL nen dau nguoc voi he toa do anh thong thuong).
                    float c = uCosSin.x;
                    float s = uCosSin.y;
                    vec2 q = vec2(c * p.x - s * p.y, s * p.x + c * p.y) / uScale;
                    vec2 uv = vec2(q.x / uAspect * 0.5 + 0.5, q.y * 0.5 + 0.5);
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
            aspectHandle = GLES20.glGetUniformLocation(program, "uAspect")
            cosSinHandle = GLES20.glGetUniformLocation(program, "uCosSin")
            scaleHandle = GLES20.glGetUniformLocation(program, "uScale")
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

        fun draw(surfaceTexture: SurfaceTexture, aspect: Float, angleDeg: Float, scale: Float) {
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            surfaceTexture.getTransformMatrix(stMatrix)
            GLES20.glUniformMatrix4fv(stMatrixHandle, 1, false, stMatrix, 0)
            val rad = Math.toRadians(angleDeg.toDouble())
            GLES20.glUniform1f(aspectHandle, aspect)
            GLES20.glUniform2f(cosSinHandle, cos(rad).toFloat(), sin(rad).toFloat())
            GLES20.glUniform1f(scaleHandle, scale)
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
