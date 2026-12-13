package app.lookout.app

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import androidx.camera.core.SurfaceRequest
import androidx.camera.video.VideoOutput
import app.lookout.core.LookoutError
import app.lookout.core.RecordSpec
import app.lookout.core.RecordingEnd
import kotlinx.coroutines.CompletableDeferred
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Hardware H.264 MP4 encoder for low-fps and sped-up time-lapse recordings.
 *
 * Implements CameraX [VideoOutput] so CameraX supplies a full-resolution video [SurfaceRequest] while keeping
 * camera AE/AF running at normal sensor rate. Frames arriving on the [SurfaceTexture] are sampled at [spec].fps
 * and blitted directly on the GPU to [MediaCodec]'s input surface with presentation timestamps scaled to
 * [spec].playbackFps.
 */
class TimelapseRecorder(
    private val file: File,
    private val spec: RecordSpec,
    /** Camera sensor orientation in degrees (0, 90, 180, 270), used to undo Camera2's SurfaceTexture rotation. */
    private val sensorRotationDegrees: Int,
    private val onEnd: (RecordingEnd) -> Unit,
) : VideoOutput {
    private val thread = HandlerThread("lookout-timelapse").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    /** Completes with the video buffer size once CameraX provides its [SurfaceRequest] and the encoder is ready. */
    val surfaceReady = CompletableDeferred<Size>()

    /** Completes with the wall clock time of the first encoded frame after [begin]. */
    val started = CompletableDeferred<Long>()

    private val ended = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private val surfaceReleased = AtomicBoolean(false)
    @Volatile private var surfaceProvided = false

    // Accessed only on [thread].
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var oesTexId = 0
    private var aPositionLoc = 0
    private var aTexCoordLoc = 0
    private var uTexMatrixLoc = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null
    private var codec: MediaCodec? = null
    private var codecInputSurface: Surface? = null
    private var muxer: MediaMuxer? = null
    private var muxerStarted = false
    private var trackIndex = -1
    private var width = 0
    private var height = 0
    private var orientationHint = 0
    private var recording = false
    private var encoderClosed = false
    private var startNs = 0L
    private var lastSlot = -1L
    private var lastPtsUs = -1L
    private var encodedFrames = 0

    private val intervalUs = (1_000_000.0 / spec.fps).roundToLong().coerceAtLeast(1L)
    private val speed = spec.speed
    private val texMatrix = FloatArray(16)
    private val unrotateMatrix = FloatArray(16).apply {
        Matrix.setIdentityM(this, 0)
        if (sensorRotationDegrees % 360 != 0) {
            Matrix.translateM(this, 0, 0.5f, 0.5f, 0f)
            Matrix.rotateM(this, 0, -sensorRotationDegrees.toFloat(), 0f, 0f, 1f)
            Matrix.translateM(this, 0, -0.5f, -0.5f, 0f)
        }
    }
    private val finalTexMatrix = FloatArray(16)
    private val bufferInfo = MediaCodec.BufferInfo()

    override fun onSurfaceRequested(request: SurfaceRequest) {
        if (!handler.post { setupPipeline(request) }) request.willNotProvideSurface()
    }

    /** Begins encoding incoming camera frames at [spec].fps with [rotationDegrees] stored in the MP4 header. */
    fun begin(rotationDegrees: Int) {
        handler.post {
            if (encoderClosed || stopRequested.get()) return@post
            orientationHint = rotationDegrees
            recording = true
            startNs = 0L
            lastSlot = -1L
            lastPtsUs = -1L
        }
    }

    /** Stops encoding, flushes the MP4 file, and reports completion via [onEnd]. Safe to call more than once. */
    fun stop() {
        if (!stopRequested.compareAndSet(false, true)) return
        handler.post { finishEncoder(error = null) }
    }

    private fun setupPipeline(request: SurfaceRequest) {
        if (stopRequested.get() || encoderClosed) {
            request.willNotProvideSurface()
            releaseCameraSurface()
            return
        }
        try {
            val size = request.resolution
            width = size.width and 1.inv()
            height = size.height and 1.inv()
            if (width <= 0 || height <= 0) error("Invalid video size ${size.width}x${size.height}")

            initEgl()
            makeCurrent(pbufferSurface)
            initGl()

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                val effectiveRate = spec.playbackFps.coerceIn(1.0, 60.0)
                val bitrate = (width.toLong() * height * effectiveRate * 0.15).roundToInt().coerceIn(MIN_BITRATE, MAX_BITRATE)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, effectiveRate.roundToInt().coerceIn(1, 60))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = c.createInputSurface()
            c.start()
            codec = c
            codecInputSurface = inputSurface
            encoderSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, inputSurface, intArrayOf(EGL14.EGL_NONE), 0)
            if (encoderSurface == EGL14.EGL_NO_SURFACE) error("eglCreateWindowSurface failed")

            muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val st = SurfaceTexture(oesTexId).apply {
                setDefaultBufferSize(size.width, size.height)
                setOnFrameAvailableListener({ onFrameAvailable() }, handler)
            }
            val camSurface = Surface(st)
            surfaceTexture = st
            cameraSurface = camSurface
            surfaceProvided = true
            request.provideSurface(camSurface, executor) { releaseCameraSurface() }
            surfaceReady.complete(Size(width, height))
        } catch (t: Throwable) {
            val err = LookoutError("recording_failed", 500, "Could not start time-lapse encoder: ${t.message ?: t.javaClass.simpleName}")
            surfaceReady.completeExceptionally(err)
            started.completeExceptionally(err)
            runCatching { request.willNotProvideSurface() }
            finishEncoder(err.message)
        }
    }

    private fun onFrameAvailable() {
        val st = surfaceTexture ?: return
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return
        try {
            // Always consume the camera frame so Camera2 never stalls waiting for buffers.
            if (!recording || encoderClosed) {
                makeCurrent(pbufferSurface)
                st.updateTexImage()
                return
            }
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val firstFrame = startNs == 0L
            if (firstFrame) startNs = nowNs
            val elapsedUs = (nowNs - startNs) / 1000L
            val slot = elapsedUs / intervalUs
            if (slot <= lastSlot) {
                makeCurrent(pbufferSurface)
                st.updateTexImage()
                return
            }

            makeCurrent(encoderSurface)
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
            Matrix.multiplyMM(finalTexMatrix, 0, texMatrix, 0, unrotateMatrix, 0)
            drawFrame(finalTexMatrix)

            val captureUs = slot * intervalUs
            val ptsUs = max(lastPtsUs + 1L, (captureUs / speed).roundToLong())
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderSurface, ptsUs * 1000L)
            EGL14.eglSwapBuffers(eglDisplay, encoderSurface)

            lastSlot = slot
            lastPtsUs = ptsUs
            encodedFrames++
            if (firstFrame) started.complete(System.currentTimeMillis())

            drainEncoder(endOfStream = false)
        } catch (t: Throwable) {
            val msg = "Time-lapse encoder error: ${t.message ?: t.javaClass.simpleName}"
            if (!started.isCompleted) started.completeExceptionally(LookoutError("recording_failed", 500, msg))
            finishEncoder(msg)
        }
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val c = codec ?: return
        val m = muxer ?: return
        val deadlineNs = if (endOfStream) SystemClock.elapsedRealtimeNanos() + EOS_TIMEOUT_NS else 0L
        while (true) {
            val index = c.dequeueOutputBuffer(bufferInfo, if (endOfStream) DRAIN_TIMEOUT_US else 0L)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream || SystemClock.elapsedRealtimeNanos() >= deadlineNs) return
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (muxerStarted) error("Encoder output format changed twice")
                    m.setOrientationHint(orientationHint)
                    trackIndex = m.addTrack(c.outputFormat)
                    m.start()
                    muxerStarted = true
                }
                index >= 0 -> {
                    val data = c.getOutputBuffer(index)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) bufferInfo.size = 0
                    if (bufferInfo.size > 0 && data != null && muxerStarted) {
                        data.position(bufferInfo.offset)
                        data.limit(bufferInfo.offset + bufferInfo.size)
                        m.writeSampleData(trackIndex, data, bufferInfo)
                    }
                    val eos = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    c.releaseOutputBuffer(index, false)
                    if (eos) return
                }
            }
        }
    }

    private fun finishEncoder(error: String?) {
        if (encoderClosed) return
        encoderClosed = true
        recording = false
        var finalError = error
        try {
            if (finalError == null && encodedFrames > 0) {
                codec?.signalEndOfInputStream()
                drainEncoder(endOfStream = true)
            } else if (finalError == null && encodedFrames == 0) {
                finalError = "No frames were recorded"
            }
        } catch (t: Throwable) {
            if (finalError == null) finalError = "Encoder finalize failed: ${t.message ?: t.javaClass.simpleName}"
        }

        if (eglDisplay != EGL14.EGL_NO_DISPLAY && pbufferSurface != EGL14.EGL_NO_SURFACE) {
            runCatching { makeCurrent(pbufferSurface) }
        }
        if (encoderSurface != EGL14.EGL_NO_SURFACE) {
            runCatching { EGL14.eglDestroySurface(eglDisplay, encoderSurface) }
            encoderSurface = EGL14.EGL_NO_SURFACE
        }
        codec?.let { c ->
            runCatching { c.stop() }
            runCatching { c.release() }
        }
        codec = null
        codecInputSurface?.let { runCatching { it.release() } }
        codecInputSurface = null
        muxer?.let { m ->
            if (muxerStarted) {
                runCatching { m.stop() }.onFailure { t ->
                    if (finalError == null) finalError = "Muxer stop failed: ${t.message ?: t.javaClass.simpleName}"
                }
            }
            runCatching { m.release() }
        }
        muxer = null
        muxerStarted = false

        if (!started.isCompleted) {
            started.completeExceptionally(LookoutError("recording_failed", 500, finalError ?: "The recording did not start"))
        }
        if (ended.compareAndSet(false, true)) onEnd(RecordingEnd(finalError))
        if (!surfaceProvided) releaseCameraSurface()
    }

    private fun releaseCameraSurface() {
        if (!surfaceReleased.compareAndSet(false, true)) return
        handler.post {
            surfaceTexture?.setOnFrameAvailableListener(null)
            runCatching { cameraSurface?.release() }
            cameraSurface = null
            runCatching { surfaceTexture?.release() }
            surfaceTexture = null
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                    runCatching { makeCurrent(pbufferSurface) }
                }
                if (oesTexId != 0) {
                    runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) }
                    oesTexId = 0
                }
                if (program != 0) {
                    runCatching { GLES20.glDeleteProgram(program) }
                    program = 0
                }
                runCatching { EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) }
                if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                    runCatching { EGL14.eglDestroySurface(eglDisplay, pbufferSurface) }
                    pbufferSurface = EGL14.EGL_NO_SURFACE
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
                runCatching { EGL14.eglTerminate(eglDisplay) }
                eglDisplay = EGL14.EGL_NO_DISPLAY
            }
            thread.quitSafely()
        }
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) error("eglGetDisplay failed")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) error("eglInitialize failed")
        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            error("No matching EGL config")
        }
        eglConfig = configs[0]!!
        eglContext = EGL14.eglCreateContext(
            eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )
        if (eglContext == EGL14.EGL_NO_CONTEXT) error("eglCreateContext failed")
        pbufferSurface = EGL14.eglCreatePbufferSurface(
            eglDisplay, eglConfig,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
        )
        if (pbufferSurface == EGL14.EGL_NO_SURFACE) error("eglCreatePbufferSurface failed")
    }

    private fun makeCurrent(surface: EGLSurface) {
        if (!EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)) error("eglMakeCurrent failed")
    }

    private fun initGl() {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        program = GLES20.glCreateProgram().also { p ->
            GLES20.glAttachShader(p, vs)
            GLES20.glAttachShader(p, fs)
            GLES20.glLinkProgram(p)
            val status = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            if (status[0] != GLES20.GL_TRUE) {
                val log = GLES20.glGetProgramInfoLog(p)
                GLES20.glDeleteProgram(p)
                error("GL program link failed: $log")
            }
        }
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        oesTexId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun drawFrame(matrix: FloatArray) {
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, matrix, 0)

        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, QUAD_POS)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, QUAD_TEX)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES20.glUseProgram(0)
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            error("GL shader compile failed: $log")
        }
        return shader
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val MIN_BITRATE = 500_000
        private const val MAX_BITRATE = 12_000_000
        private const val DRAIN_TIMEOUT_US = 10_000L
        private const val EOS_TIMEOUT_NS = 5_000_000_000L

        private const val VERTEX_SHADER = """
            uniform mat4 uTexMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """

        private val QUAD_POS: FloatBuffer = floatBuffer(floatArrayOf(
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f,
        ))

        private val QUAD_TEX: FloatBuffer = floatBuffer(floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f,
        ))

        private fun floatBuffer(data: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(data)
                position(0)
            }
    }
}
