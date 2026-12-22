package com.gonura.motocamcasco.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.gonura.motocamcasco.data.PipCorner
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.sin

class EglVideoRenderer {

    data class CameraStreamConfig(
        val bufferWidth: Int,
        val bufferHeight: Int,
        val sensorOrientation: Int,
        val isFront: Boolean
    )

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var previewWidth = 0
    private var previewHeight = 0
    private var encoderWidth = 0
    private var encoderHeight = 0

    private var program = 0
    private var aPositionLoc = -1
    private var aTexCoordLoc = -1
    private var uStMatrixLoc = -1
    private var uCropScaleLoc = -1
    private var uRotSinCosLoc = -1
    private var uMirrorLoc = -1
    private var uIsPipLoc = -1
    private var uPipAspectLoc = -1

    private var primaryTexId = 0
    private var secondaryTexId = 0
    private var primarySurfaceTexture: SurfaceTexture? = null
    private var secondarySurfaceTexture: SurfaceTexture? = null
    private var primaryInputSurface: Surface? = null
    private var secondaryInputSurface: Surface? = null

    private val primaryStMatrix = FloatArray(16)
    private val secondaryStMatrix = FloatArray(16)

    @Volatile
    private var primaryConfig = CameraStreamConfig(1920, 1080, 90, false)

    @Volatile
    private var secondaryConfig: CameraStreamConfig? = null

    @Volatile
    private var dualEnabled = false

    @Volatile
    private var pipCorner = PipCorner.TOP_RIGHT

    @Volatile
    private var pipScale = 0.28f

    @Volatile
    private var previewDisplayRotation = 0

    @Volatile
    private var encoderOrientationRotation = 0

    @Volatile
    private var recordingStartTimeNs = 0L

    @Volatile
    private var isEncodingFrame = false

    private var secondaryFrameAvailable = false
    private var released = false

    private val fullQuadBuffer: FloatBuffer = createFloatBuffer(
        floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f
        )
    )

    private val pipQuadBuffer: FloatBuffer = createFloatBuffer(FloatArray(16))

    fun start(): Boolean {
        val thread = HandlerThread("MotoCamGlThread")
        thread.start()
        glThread = thread
        val handler = Handler(thread.looper)
        glHandler = handler

        var ok = false
        runSync {
            ok = initEglAndShaders()
        }
        return ok
    }

    fun prepareCameraSurfaces(
        primary: CameraStreamConfig,
        secondary: CameraStreamConfig?,
        enableDual: Boolean
    ): Pair<Surface?, Surface?> {
        primaryConfig = primary
        secondaryConfig = secondary
        dualEnabled = enableDual && secondary != null

        var pSurf: Surface? = null
        var sSurf: Surface? = null
        runSync {
            releaseInputSurfacesLocked()

            primaryTexId = createOesTexture()
            val pst = SurfaceTexture(primaryTexId).apply {
                setDefaultBufferSize(primary.bufferWidth, primary.bufferHeight)
                setOnFrameAvailableListener({ onPrimaryFrameAvailable() }, glHandler)
            }
            primarySurfaceTexture = pst
            primaryInputSurface = Surface(pst)
            pSurf = primaryInputSurface

            if (dualEnabled && secondary != null) {
                secondaryTexId = createOesTexture()
                val sst = SurfaceTexture(secondaryTexId).apply {
                    setDefaultBufferSize(secondary.bufferWidth, secondary.bufferHeight)
                    setOnFrameAvailableListener({ onSecondaryFrameAvailable() }, glHandler)
                }
                secondarySurfaceTexture = sst
                secondaryInputSurface = Surface(sst)
                sSurf = secondaryInputSurface
            }
            secondaryFrameAvailable = false
        }
        return pSurf to sSurf
    }

    fun updatePipLayout(corner: PipCorner, scale: Float) {
        pipCorner = corner
        pipScale = scale.coerceIn(0.18f, 0.40f)
    }

    fun setPreviewDisplayRotation(rotationDegrees: Int) {
        previewDisplayRotation = rotationDegrees
    }

    fun attachPreviewSurface(surface: Surface, width: Int, height: Int) {
        runSync {
            destroyPreviewSurfaceLocked()
            if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglConfig != null && surface.isValid) {
                val attrs = intArrayOf(EGL14.EGL_NONE)
                previewSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attrs, 0)
                previewWidth = width.coerceAtLeast(1)
                previewHeight = height.coerceAtLeast(1)
            }
        }
    }

    fun updatePreviewSize(width: Int, height: Int) {
        glHandler?.post {
            previewWidth = width.coerceAtLeast(1)
            previewHeight = height.coerceAtLeast(1)
        }
    }

    fun detachPreviewSurface() {
        runSync {
            destroyPreviewSurfaceLocked()
        }
    }

    fun attachEncoderSurface(
        surface: Surface,
        width: Int,
        height: Int,
        encoderRotationDeg: Int,
        startTimeNs: Long
    ) {
        runSync {
            destroyEncoderSurfaceLocked()
            if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglConfig != null && surface.isValid) {
                val attrs = intArrayOf(EGL14.EGL_NONE)
                encoderSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attrs, 0)
                encoderWidth = width.coerceAtLeast(1)
                encoderHeight = height.coerceAtLeast(1)
                encoderOrientationRotation = encoderRotationDeg
                recordingStartTimeNs = startTimeNs
                isEncodingFrame = true
            }
        }
    }

    fun detachEncoderSurface() {
        runSync {
            isEncodingFrame = false
            destroyEncoderSurfaceLocked()
        }
    }

    fun release() {
        if (released) return
        released = true
        runSync {
            isEncodingFrame = false
            releaseInputSurfacesLocked()
            destroyPreviewSurfaceLocked()
            destroyEncoderSurfaceLocked()
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
                if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
                    pbufferSurface = EGL14.EGL_NO_SURFACE
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
                EGL14.eglTerminate(eglDisplay)
                eglDisplay = EGL14.EGL_NO_DISPLAY
            }
        }
        glThread?.quitSafely()
        try {
            glThread?.join(1000L)
        } catch (_: InterruptedException) {
        }
        glThread = null
        glHandler = null
    }

    private fun onSecondaryFrameAvailable() {
        val sst = secondarySurfaceTexture ?: return
        try {
            makeCurrent(pbufferSurface)
            sst.updateTexImage()
            sst.getTransformMatrix(secondaryStMatrix)
            secondaryFrameAvailable = true
        } catch (_: Exception) {
        }
    }

    private fun onPrimaryFrameAvailable() {
        val pst = primarySurfaceTexture ?: return
        try {
            makeCurrent(pbufferSurface)
            pst.updateTexImage()
            pst.getTransformMatrix(primaryStMatrix)
        } catch (_: Exception) {
            return
        }

        if (previewSurface != EGL14.EGL_NO_SURFACE && previewWidth > 0 && previewHeight > 0) {
            if (makeCurrent(previewSurface)) {
                renderFrame(previewWidth, previewHeight, previewDisplayRotation)
                EGL14.eglSwapBuffers(eglDisplay, previewSurface)
            }
        }

        if (isEncodingFrame && encoderSurface != EGL14.EGL_NO_SURFACE && encoderWidth > 0 && encoderHeight > 0) {
            if (makeCurrent(encoderSurface)) {
                renderFrame(encoderWidth, encoderHeight, encoderOrientationRotation)
                val ptsNs = (System.nanoTime() - recordingStartTimeNs).coerceAtLeast(0L)
                EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderSurface, ptsNs)
                EGL14.eglSwapBuffers(eglDisplay, encoderSurface)
            }
        }
    }

    private fun renderFrame(dstWidth: Int, dstHeight: Int, targetRotationDeg: Int) {
        GLES20.glViewport(0, 0, dstWidth, dstHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)

        drawStream(
            texId = primaryTexId,
            stMatrix = primaryStMatrix,
            config = primaryConfig,
            dstWidth = dstWidth,
            dstHeight = dstHeight,
            targetRotationDeg = targetRotationDeg,
            quadBuffer = fullQuadBuffer,
            isPip = false,
            pipBoxAspect = 1f
        )

        val secCfg = secondaryConfig
        if (dualEnabled && secondaryFrameAvailable && secondaryTexId != 0 && secCfg != null) {
            val pipAspect = 3f / 4f
            val pipWFrac = pipScale
            val pipPixelW = (dstWidth * pipWFrac).toInt().coerceAtLeast(64)
            val pipPixelH = (pipPixelW / pipAspect).toInt().coerceAtLeast(64)
            val pipHFrac = (pipPixelH.toFloat() / dstHeight.toFloat()).coerceAtMost(0.45f)

            val marginX = 0.04f
            val marginY = 0.04f

            val left: Float
            val right: Float
            val bottom: Float
            val top: Float
            when (pipCorner) {
                PipCorner.TOP_RIGHT -> {
                    right = 1f - marginX * 2f
                    left = right - pipWFrac * 2f
                    top = 1f - marginY * 2f
                    bottom = top - pipHFrac * 2f
                }
                PipCorner.TOP_LEFT -> {
                    left = -1f + marginX * 2f
                    right = left + pipWFrac * 2f
                    top = 1f - marginY * 2f
                    bottom = top - pipHFrac * 2f
                }
                PipCorner.BOTTOM_RIGHT -> {
                    right = 1f - marginX * 2f
                    left = right - pipWFrac * 2f
                    bottom = -1f + marginY * 2f
                    top = bottom + pipHFrac * 2f
                }
                PipCorner.BOTTOM_LEFT -> {
                    left = -1f + marginX * 2f
                    right = left + pipWFrac * 2f
                    bottom = -1f + marginY * 2f
                    top = bottom + pipHFrac * 2f
                }
            }

            pipQuadBuffer.clear()
            pipQuadBuffer.put(
                floatArrayOf(
                    left, bottom, 0f, 0f,
                    right, bottom, 1f, 0f,
                    left, top, 0f, 1f,
                    right, top, 1f, 1f
                )
            )
            pipQuadBuffer.position(0)

            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)

            drawStream(
                texId = secondaryTexId,
                stMatrix = secondaryStMatrix,
                config = secCfg,
                dstWidth = pipPixelW,
                dstHeight = pipPixelH,
                targetRotationDeg = targetRotationDeg,
                quadBuffer = pipQuadBuffer,
                isPip = true,
                pipBoxAspect = pipPixelW.toFloat() / pipPixelH.toFloat()
            )

            GLES20.glDisable(GLES20.GL_BLEND)
        }
    }

    private fun drawStream(
        texId: Int,
        stMatrix: FloatArray,
        config: CameraStreamConfig,
        dstWidth: Int,
        dstHeight: Int,
        targetRotationDeg: Int,
        quadBuffer: FloatBuffer,
        isPip: Boolean,
        pipBoxAspect: Float
    ) {
        // Camera2 suele incluir SENSOR_ORIENTATION en stMatrix (intercambia ejes X/Y cuando es 90/270)
        val matrixSwapsAxes = kotlin.math.abs(stMatrix[0]) < 0.5f && kotlin.math.abs(stMatrix[1]) > 0.5f
        val det = stMatrix[0] * stMatrix[5] - stMatrix[1] * stMatrix[4]

        val shaderDeg: Int
        val rotSrcW: Float
        val rotSrcH: Float

        if (matrixSwapsAxes) {
            // stMatrix ya entregó la imagen en orientación natural vertical del teléfono
            val natW = minOf(config.bufferWidth, config.bufferHeight).toFloat()
            val natH = maxOf(config.bufferWidth, config.bufferHeight).toFloat()
            shaderDeg = (-targetRotationDeg + 360) % 360
            val targetSwapped = targetRotationDeg == 90 || targetRotationDeg == 270
            rotSrcW = if (targetSwapped) natH else natW
            rotSrcH = if (targetSwapped) natW else natH
        } else {
            val cwRotation = if (config.isFront) {
                (config.sensorOrientation + targetRotationDeg) % 360
            } else {
                (config.sensorOrientation - targetRotationDeg + 360) % 360
            }
            shaderDeg = (-cwRotation + 360) % 360
            val swapped = cwRotation == 90 || cwRotation == 270
            rotSrcW = if (swapped) config.bufferHeight.toFloat() else config.bufferWidth.toFloat()
            rotSrcH = if (swapped) config.bufferWidth.toFloat() else config.bufferHeight.toFloat()
        }

        val srcAspect = rotSrcW / rotSrcH.coerceAtLeast(1f)
        val dstAspect = dstWidth.toFloat() / dstHeight.toFloat().coerceAtLeast(1f)

        val cropX: Float
        val cropY: Float
        if (srcAspect > dstAspect) {
            cropX = dstAspect / srcAspect
            cropY = 1f
        } else {
            cropX = 1f
            cropY = srcAspect / dstAspect
        }

        val rad = Math.toRadians(shaderDeg.toDouble())
        val sinR = sin(rad).toFloat()
        val cosR = cos(rad).toFloat()

        // Si es frontal y el HAL no aplicó espejo horizontal en stMatrix (det < 0), espeja aquí
        val mirrorX = if (config.isFront && det < 0f) -1f else 1f

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)

        GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)
        GLES20.glUniform2f(uCropScaleLoc, cropX, cropY)
        GLES20.glUniform2f(uRotSinCosLoc, sinR, cosR)
        GLES20.glUniform1f(uMirrorLoc, mirrorX)
        GLES20.glUniform1i(uIsPipLoc, if (isPip) 1 else 0)
        GLES20.glUniform1f(uPipAspectLoc, pipBoxAspect)

        quadBuffer.position(0)
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)

        quadBuffer.position(2)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    private fun initEglAndShaders(): Boolean {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false

        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return false

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )

        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
            numConfigs[0] <= 0 || configs[0] == null
        ) {
            return false
        }
        eglConfig = configs[0]

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) return false

        val pbufAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufAttribs, 0)
        if (pbufferSurface == EGL14.EGL_NO_SURFACE) return false

        if (!makeCurrent(pbufferSurface)) return false

        program = createShaderProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (program == 0) return false

        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uStMatrixLoc = GLES20.glGetUniformLocation(program, "uStMatrix")
        uCropScaleLoc = GLES20.glGetUniformLocation(program, "uCropScale")
        uRotSinCosLoc = GLES20.glGetUniformLocation(program, "uRotSinCos")
        uMirrorLoc = GLES20.glGetUniformLocation(program, "uMirror")
        uIsPipLoc = GLES20.glGetUniformLocation(program, "uIsPip")
        uPipAspectLoc = GLES20.glGetUniformLocation(program, "uPipAspect")
        return true
    }

    private fun makeCurrent(surface: EGLSurface): Boolean {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT || surface == EGL14.EGL_NO_SURFACE) {
            return false
        }
        return EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)
    }

    private fun destroyPreviewSurfaceLocked() {
        if (previewSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            makeCurrent(pbufferSurface)
            EGL14.eglDestroySurface(eglDisplay, previewSurface)
        }
        previewSurface = EGL14.EGL_NO_SURFACE
        previewWidth = 0
        previewHeight = 0
    }

    private fun destroyEncoderSurfaceLocked() {
        if (encoderSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            makeCurrent(pbufferSurface)
            EGL14.eglDestroySurface(eglDisplay, encoderSurface)
        }
        encoderSurface = EGL14.EGL_NO_SURFACE
        encoderWidth = 0
        encoderHeight = 0
    }

    private fun releaseInputSurfacesLocked() {
        makeCurrent(pbufferSurface)
        primaryInputSurface?.release()
        primaryInputSurface = null
        primarySurfaceTexture?.setOnFrameAvailableListener(null)
        primarySurfaceTexture?.release()
        primarySurfaceTexture = null

        secondaryInputSurface?.release()
        secondaryInputSurface = null
        secondarySurfaceTexture?.setOnFrameAvailableListener(null)
        secondarySurfaceTexture?.release()
        secondarySurfaceTexture = null

        val texIds = intArrayOf(primaryTexId, secondaryTexId).filter { it != 0 }.toIntArray()
        if (texIds.isNotEmpty()) {
            GLES20.glDeleteTextures(texIds.size, texIds, 0)
        }
        primaryTexId = 0
        secondaryTexId = 0
    }

    private fun createOesTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        return ids[0]
    }

    private fun createShaderProgram(vSrc: String, fSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fSrc)
        if (vs == 0 || fs == 0) return 0
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (status[0] == 0) {
            GLES20.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun runSync(block: () -> Unit) {
        val handler = glHandler ?: return
        if (Thread.currentThread() == glThread) {
            block()
            return
        }
        val latch = CountDownLatch(1)
        handler.post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(2500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
    }

    private fun createFloatBuffer(data: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(data)
                position(0)
            }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vQuadCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vQuadCoord = aTexCoord;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTexture;
            uniform mat4 uStMatrix;
            uniform vec2 uCropScale;
            uniform vec2 uRotSinCos;
            uniform float uMirror;
            uniform int uIsPip;
            uniform float uPipAspect;
            varying vec2 vQuadCoord;

            void main() {
                vec2 c = vQuadCoord - vec2(0.5, 0.5);
                c.x *= uMirror;
                c *= uCropScale;
                float s = uRotSinCos.x;
                float co = uRotSinCos.y;
                vec2 rot = vec2(c.x * co - c.y * s, c.x * s + c.y * co);
                vec2 sampleUv = rot + vec2(0.5, 0.5);
                vec2 finalUv = (uStMatrix * vec4(sampleUv, 0.0, 1.0)).xy;
                vec4 color = texture2D(sTexture, finalUv);

                if (uIsPip == 1) {
                    vec2 p = (vQuadCoord - vec2(0.5, 0.5)) * vec2(uPipAspect, 1.0);
                    vec2 halfBox = vec2(0.5 * uPipAspect, 0.5);
                    float radius = 0.08;
                    vec2 q = abs(p) - (halfBox - vec2(radius));
                    float dist = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
                    if (dist > 0.0) {
                        discard;
                    }
                    if (dist > -0.014) {
                        color = mix(color, vec4(1.0, 1.0, 1.0, 0.92), 0.85);
                    }
                }
                gl_FragColor = color;
            }
        """
    }
}
