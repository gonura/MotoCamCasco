package com.gonura.motocamcasco.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Range
import android.view.Surface
import com.gonura.motocamcasco.audio.AudioPipeline
import com.gonura.motocamcasco.data.OrientationMode
import com.gonura.motocamcasco.data.RecorderSettings
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class SavedVideoResult(
    val uri: Uri?,
    val displayPath: String,
    val fileName: String
)

class VideoRecorderEngine(
    private val context: Context,
    private val catalog: CameraCatalog,
    private val renderer: EglVideoRenderer,
    private val audioPipeline: AudioPipeline
) {

    interface ErrorListener {
        fun onEngineError(message: String)
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private val sessionExecutor = Executors.newSingleThreadExecutor()

    private var primaryCamera: CameraDevice? = null
    private var secondaryCamera: CameraDevice? = null
    private var primarySession: CameraCaptureSession? = null
    private var secondarySession: CameraCaptureSession? = null
    private var primaryRequestBuilder: CaptureRequest.Builder? = null
    private var primarySurface: Surface? = null
    private var secondarySurface: Surface? = null

    private var activePrimaryLens: CameraLensOption? = null
    private var activeSecondaryLens: CameraLensOption? = null
    private var currentZoomRatio = 1.0f
    private var torchEnabled = false
    private var stabilizationEnabled = true
    private var targetFps = 30

    private val muxerLock = Any()
    private val isRecordingVideo = AtomicBoolean(false)
    private var videoCodec: MediaCodec? = null
    private var videoInputSurface: Surface? = null
    private var videoDrainThread: Thread? = null
    private var mediaMuxer: MediaMuxer? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null
    private var outputDisplayPath: String = ""
    private var outputFileName: String = ""

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private var expectAudioTrack = true
    private var firstVideoPtsUs = -1L
    private var firstAudioPtsUs = -1L
    private var lastVideoPtsUs = -1L
    private var lastAudioPtsUs = -1L
    private var recordingStartClockMs = 0L

    private data class QueuedPacket(
        val isVideo: Boolean,
        val data: ByteBuffer,
        val info: MediaCodec.BufferInfo
    )
    private val preStartQueue = mutableListOf<QueuedPacket>()

    var errorListener: ErrorListener? = null

    fun startThread() {
        if (cameraThread != null) return
        val thread = HandlerThread("MotoCamCameraThread")
        thread.start()
        cameraThread = thread
        cameraHandler = Handler(thread.looper)
    }

    @SuppressLint("MissingPermission")
    fun openCameraSession(
        primaryLens: CameraLensOption,
        secondaryLens: CameraLensOption?,
        settings: RecorderSettings
    ) {
        startThread()
        closeCameras()

        activePrimaryLens = primaryLens
        activeSecondaryLens = secondaryLens
        currentZoomRatio = primaryLens.defaultZoomRatio
        stabilizationEnabled = settings.stabilizationEnabled
        targetFps = if (settings.fps >= 60 && primaryLens.supports60Fps && secondaryLens == null) 60 else 30
        torchEnabled = false

        val primaryCaptureSize = catalog.chooseCaptureSize(
            primaryLens.cameraId,
            settings.resolution.width,
            settings.resolution.height
        )
        val primaryCfg = EglVideoRenderer.CameraStreamConfig(
            bufferWidth = primaryCaptureSize.width,
            bufferHeight = primaryCaptureSize.height,
            sensorOrientation = primaryLens.sensorOrientation,
            isFront = primaryLens.isFront
        )

        val secondaryCfg = secondaryLens?.let { sec ->
            val secSize = catalog.chooseCaptureSize(sec.cameraId, 1280, 720)
            EglVideoRenderer.CameraStreamConfig(
                bufferWidth = secSize.width,
                bufferHeight = secSize.height,
                sensorOrientation = sec.sensorOrientation,
                isFront = sec.isFront
            )
        }

        renderer.updatePipLayout(settings.pipCorner, settings.pipScale)
        val (pSurf, sSurf) = renderer.prepareCameraSurfaces(
            primary = primaryCfg,
            secondary = secondaryCfg,
            enableDual = secondaryCfg != null
        )
        primarySurface = pSurf
        secondarySurface = sSurf

        val handler = cameraHandler ?: return
        if (pSurf != null) {
            openSingleCamera(
                cameraId = primaryLens.cameraId,
                physicalCameraId = primaryLens.physicalCameraId,
                isPrimary = true,
                surface = pSurf,
                handler = handler
            )
        }
        if (secondaryLens != null && sSurf != null) {
            openSingleCamera(
                cameraId = secondaryLens.cameraId,
                physicalCameraId = secondaryLens.physicalCameraId,
                isPrimary = false,
                surface = sSurf,
                handler = handler
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun openSingleCamera(
        cameraId: String,
        physicalCameraId: String?,
        isPrimary: Boolean,
        surface: Surface,
        handler: Handler
    ) {
        try {
            cameraManager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (isPrimary) {
                            primaryCamera = camera
                        } else {
                            secondaryCamera = camera
                        }
                        createCaptureSession(camera, physicalCameraId, surface, isPrimary, handler)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        if (isPrimary) primaryCamera = null else secondaryCamera = null
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        if (isPrimary) {
                            primaryCamera = null
                            errorListener?.onEngineError("Error al abrir cámara ($error)")
                        } else {
                            secondaryCamera = null
                            errorListener?.onEngineError("Cámara secundaria no disponible en modo dual")
                        }
                    }
                },
                handler
            )
        } catch (e: Exception) {
            errorListener?.onEngineError("No se pudo iniciar la cámara: ${e.message}")
        }
    }

    private fun createCaptureSession(
        camera: CameraDevice,
        physicalCameraId: String?,
        surface: Surface,
        isPrimary: Boolean,
        handler: Handler
    ) {
        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                try {
                    val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(surface)
                        set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                        set(
                            CaptureRequest.CONTROL_AF_MODE,
                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                        )
                        set(
                            CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                            chooseBestFpsRange(camera.id, if (isPrimary) targetFps else 30)
                        )
                        if (stabilizationEnabled) {
                            applyStabilization(camera.id, this)
                        }
                        if (isPrimary) {
                            applyZoom(camera.id, this, currentZoomRatio)
                            if (torchEnabled) {
                                set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                            }
                        }
                    }

                    if (isPrimary) {
                        primarySession = session
                        primaryRequestBuilder = builder
                    } else {
                        secondarySession = session
                    }
                    session.setRepeatingRequest(builder.build(), null, handler)
                } catch (e: Exception) {
                    errorListener?.onEngineError("Error configurando captura: ${e.message}")
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                errorListener?.onEngineError("No se pudo configurar la sesión de cámara")
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val outputConfig = OutputConfiguration(surface).apply {
                    if (!physicalCameraId.isNullOrBlank()) {
                        try {
                            setPhysicalCameraId(physicalCameraId)
                        } catch (_: Exception) {
                        }
                    }
                }
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(outputConfig),
                    sessionExecutor,
                    stateCallback
                )
                camera.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(listOf(surface), stateCallback, handler)
            }
        } catch (e: Exception) {
            errorListener?.onEngineError("Error creando sesión: ${e.message}")
        }
    }

    fun setZoomRatio(ratio: Float) {
        val lens = activePrimaryLens ?: return
        val clamped = ratio.coerceIn(lens.minZoomRatio, lens.maxZoomRatio)
        currentZoomRatio = clamped
        val builder = primaryRequestBuilder ?: return
        val session = primarySession ?: return
        val handler = cameraHandler ?: return
        try {
            applyZoom(lens.cameraId, builder, clamped)
            session.setRepeatingRequest(builder.build(), null, handler)
        } catch (_: Exception) {
        }
    }

    fun setTorchEnabled(enabled: Boolean): Boolean {
        val lens = activePrimaryLens ?: return false
        if (!lens.hasFlash || lens.isFront) return false
        torchEnabled = enabled
        val builder = primaryRequestBuilder ?: return false
        val session = primarySession ?: return false
        val handler = cameraHandler ?: return false
        return try {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (enabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
            session.setRepeatingRequest(builder.build(), null, handler)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun startRecording(settings: RecorderSettings, deviceDisplayRotationDeg: Int): Boolean {
        if (isRecordingVideo.get()) return true

        val isLandscape = when (settings.orientationMode) {
            OrientationMode.LANDSCAPE -> true
            OrientationMode.PORTRAIT -> false
            OrientationMode.AUTO -> deviceDisplayRotationDeg == 90 || deviceDisplayRotationDeg == 270
        }

        val longSide = settings.resolution.width
        val shortSide = settings.resolution.height
        val encWidth = if (isLandscape) longSide else shortSide
        val encHeight = if (isLandscape) shortSide else longSide
        val encoderRotationDeg = when (settings.orientationMode) {
            OrientationMode.PORTRAIT -> 0
            OrientationMode.LANDSCAPE -> if (deviceDisplayRotationDeg == 270) 270 else 90
            OrientationMode.AUTO -> deviceDisplayRotationDeg
        }

        val effectiveFps = if (settings.fps >= 60 && activePrimaryLens?.supports60Fps == true && activeSecondaryLens == null) {
            60
        } else {
            30
        }

        return try {
            val muxer = createOutputMuxer() ?: return false
            val codec = createVideoCodec(
                mimeType = settings.videoCodec.mimeType,
                width = encWidth,
                height = encHeight,
                fps = effectiveFps,
                bitrateBps = settings.videoBitrateMbps * 1_000_000
            )
            val inputSurface = codec.createInputSurface()
            codec.start()

            synchronized(muxerLock) {
                mediaMuxer = muxer
                videoCodec = codec
                videoInputSurface = inputSurface
                videoTrackIndex = -1
                audioTrackIndex = -1
                muxerStarted = false
                firstVideoPtsUs = -1L
                firstAudioPtsUs = -1L
                lastVideoPtsUs = -1L
                lastAudioPtsUs = -1L
                recordingStartClockMs = android.os.SystemClock.elapsedRealtime()
                preStartQueue.clear()
            }

            val startTimeNs = System.nanoTime()
            val audioSink = object : AudioPipeline.EncodedAudioSink {
                override fun onAudioFormatChanged(format: MediaFormat) {
                    onTrackFormatReady(isVideo = false, format = format)
                }

                override fun onAudioSample(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
                    onTrackSampleReady(isVideo = false, buffer = buffer, info = info)
                }
            }

            expectAudioTrack = audioPipeline.startEncoding(
                audioBitrateKbps = settings.audioBitrateKbps,
                sink = audioSink
            )

            isRecordingVideo.set(true)
            renderer.attachEncoderSurface(
                surface = inputSurface,
                width = encWidth,
                height = encHeight,
                encoderRotationDeg = encoderRotationDeg,
                startTimeNs = startTimeNs
            )

            videoDrainThread = Thread({ drainVideoEncoder(codec) }, "MotoCamVideoDrain").apply {
                start()
            }
            true
        } catch (e: Exception) {
            errorListener?.onEngineError("No se pudo iniciar grabación: ${e.message}")
            abortRecordingResources()
            false
        }
    }

    fun stopRecording(): SavedVideoResult? {
        if (!isRecordingVideo.getAndSet(false)) return null

        renderer.detachEncoderSurface()
        audioPipeline.stopEncoding()

        try {
            videoCodec?.signalEndOfInputStream()
        } catch (_: Exception) {
        }

        try {
            videoDrainThread?.join(2500L)
        } catch (_: InterruptedException) {
        }
        videoDrainThread = null

        var savedResult: SavedVideoResult? = null
        synchronized(muxerLock) {
            try {
                videoCodec?.stop()
            } catch (_: Exception) {
            }
            try {
                videoCodec?.release()
            } catch (_: Exception) {
            }
            videoCodec = null

            try {
                videoInputSurface?.release()
            } catch (_: Exception) {
            }
            videoInputSurface = null

            val hadContent = muxerStarted
            if (hadContent) {
                try {
                    mediaMuxer?.stop()
                } catch (_: Exception) {
                }
            }
            try {
                mediaMuxer?.release()
            } catch (_: Exception) {
            }
            mediaMuxer = null
            muxerStarted = false
            preStartQueue.clear()

            try {
                outputPfd?.close()
            } catch (_: Exception) {
            }
            outputPfd = null

            val uri = outputUri
            if (hadContent) {
                val durationMs = (android.os.SystemClock.elapsedRealtime() - recordingStartClockMs)
                    .coerceAtLeast(1000L)
                finalizeMediaStoreEntry(uri, durationMs)
                savedResult = SavedVideoResult(
                    uri = uri,
                    displayPath = outputDisplayPath,
                    fileName = outputFileName
                )
            } else if (uri != null) {
                try {
                    context.contentResolver.delete(uri, null, null)
                } catch (_: Exception) {
                }
            }
            outputUri = null
        }

        return savedResult
    }

    fun closeCameras() {
        try {
            primarySession?.close()
        } catch (_: Exception) {
        }
        primarySession = null
        primaryRequestBuilder = null

        try {
            secondarySession?.close()
        } catch (_: Exception) {
        }
        secondarySession = null

        try {
            primaryCamera?.close()
        } catch (_: Exception) {
        }
        primaryCamera = null

        try {
            secondaryCamera?.close()
        } catch (_: Exception) {
        }
        secondaryCamera = null
    }

    fun release() {
        if (isRecordingVideo.get()) {
            stopRecording()
        }
        closeCameras()
        cameraThread?.quitSafely()
        try {
            cameraThread?.join(1000L)
        } catch (_: InterruptedException) {
        }
        cameraThread = null
        cameraHandler = null
        sessionExecutor.shutdownNow()
    }

    private fun createVideoCodec(
        mimeType: String,
        width: Int,
        height: Int,
        fps: Int,
        bitrateBps: Int
    ): MediaCodec {
        val format = MediaFormat.createVideoFormat(mimeType, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = try {
            MediaCodec.createEncoderByType(mimeType)
        } catch (_: Exception) {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        return codec
    }

    private fun drainVideoEncoder(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var eosWaitCount = 0
        while (true) {
            val outIndex = try {
                codec.dequeueOutputBuffer(info, 25_000L)
            } catch (_: Exception) {
                break
            }
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!isRecordingVideo.get() && ++eosWaitCount >= 40) {
                        break
                    }
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    onTrackFormatReady(isVideo = true, format = codec.outputFormat)
                }
                outIndex >= 0 -> {
                    val outBuf = codec.getOutputBuffer(outIndex)
                    if (outBuf != null && info.size > 0 &&
                        (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        onTrackSampleReady(isVideo = true, buffer = outBuf, info = info)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
        }
    }

    private fun onTrackFormatReady(isVideo: Boolean, format: MediaFormat) {
        synchronized(muxerLock) {
            val muxer = mediaMuxer ?: return
            if (muxerStarted) return

            if (isVideo && videoTrackIndex == -1) {
                videoTrackIndex = muxer.addTrack(format)
            } else if (!isVideo && audioTrackIndex == -1) {
                audioTrackIndex = muxer.addTrack(format)
            }

            val tracksReady = videoTrackIndex >= 0 && (!expectAudioTrack || audioTrackIndex >= 0)
            if (tracksReady) {
                muxer.setOrientationHint(0)
                muxer.start()
                muxerStarted = true
                flushPreStartQueueLocked(muxer)
            }
        }
    }

    private fun onTrackSampleReady(isVideo: Boolean, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        synchronized(muxerLock) {
            val muxer = mediaMuxer ?: return
            if (!muxerStarted) {
                if (preStartQueue.size < 45) {
                    val copy = ByteBuffer.allocate(info.size)
                    copy.put(buffer)
                    copy.flip()
                    val copyInfo = MediaCodec.BufferInfo().apply {
                        set(0, info.size, info.presentationTimeUs, info.flags)
                    }
                    preStartQueue.add(QueuedPacket(isVideo, copy, copyInfo))
                } else if (videoTrackIndex >= 0 && audioTrackIndex == -1) {
                    // Si el codificador de audio tarda demasiado, inicia muxer solo con video
                    expectAudioTrack = false
                    muxer.setOrientationHint(0)
                    muxer.start()
                    muxerStarted = true
                    flushPreStartQueueLocked(muxer)
                    writeSampleLocked(muxer, isVideo, buffer, info)
                }
                return
            }
            writeSampleLocked(muxer, isVideo, buffer, info)
        }
    }

    private fun flushPreStartQueueLocked(muxer: MediaMuxer) {
        for (pkt in preStartQueue) {
            writeSampleLocked(muxer, pkt.isVideo, pkt.data, pkt.info)
        }
        preStartQueue.clear()
    }

    private fun writeSampleLocked(
        muxer: MediaMuxer,
        isVideo: Boolean,
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo
    ) {
        val trackIdx = if (isVideo) videoTrackIndex else audioTrackIndex
        if (trackIdx < 0) return

        // Normaliza ambos tracks a una línea de tiempo base 0 y protege contra saltos anómalos de PTS
        val rawPts = info.presentationTimeUs.coerceAtLeast(0L)
        var ptsUs: Long
        if (isVideo) {
            if (firstVideoPtsUs < 0L) firstVideoPtsUs = rawPts
            ptsUs = (rawPts - firstVideoPtsUs).coerceAtLeast(0L)
            if (lastVideoPtsUs >= 0L && ptsUs - lastVideoPtsUs > 5_000_000L) {
                val frameStepUs = (1_000_000L / targetFps.coerceAtLeast(15))
                firstVideoPtsUs = rawPts - (lastVideoPtsUs + frameStepUs)
                ptsUs = lastVideoPtsUs + frameStepUs
            }
            if (ptsUs <= lastVideoPtsUs) ptsUs = lastVideoPtsUs + 1L
            lastVideoPtsUs = ptsUs
        } else {
            if (firstAudioPtsUs < 0L) firstAudioPtsUs = rawPts
            ptsUs = (rawPts - firstAudioPtsUs).coerceAtLeast(0L)
            if (lastAudioPtsUs >= 0L && ptsUs - lastAudioPtsUs > 5_000_000L) {
                firstAudioPtsUs = rawPts - (lastAudioPtsUs + 20_000L)
                ptsUs = lastAudioPtsUs + 20_000L
            }
            if (ptsUs <= lastAudioPtsUs) ptsUs = lastAudioPtsUs + 1L
            lastAudioPtsUs = ptsUs
        }

        val writeInfo = MediaCodec.BufferInfo().apply {
            set(info.offset, info.size, ptsUs, info.flags)
        }

        try {
            muxer.writeSampleData(trackIdx, buffer, writeInfo)
        } catch (_: Exception) {
        }
    }

    private fun createOutputMuxer(): MediaMuxer? {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val fileName = "MotoCam_$stamp.mp4"
        outputFileName = fileName

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relPath = "${Environment.DIRECTORY_MOVIES}/MotoCamCasco"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, relPath)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return null
            val pfd = context.contentResolver.openFileDescriptor(uri, "rw") ?: return null
            outputUri = uri
            outputPfd = pfd
            outputDisplayPath = "$relPath/$fileName"
            MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "MotoCamCasco"
            )
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, fileName)
            outputUri = Uri.fromFile(file)
            outputDisplayPath = file.absolutePath
            MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }
    }

    private fun finalizeMediaStoreEntry(uri: Uri?, durationMs: Long) {
        if (uri == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
                put(MediaStore.Video.Media.DURATION, durationMs)
            }
            context.contentResolver.update(uri, values, null, null)
        } catch (_: Exception) {
        }
    }

    private fun abortRecordingResources() {
        isRecordingVideo.set(false)
        renderer.detachEncoderSurface()
        audioPipeline.stopEncoding()
        synchronized(muxerLock) {
            try { videoCodec?.release() } catch (_: Exception) {}
            try { videoInputSurface?.release() } catch (_: Exception) {}
            try { mediaMuxer?.release() } catch (_: Exception) {}
            try { outputPfd?.close() } catch (_: Exception) {}
            outputUri?.let {
                try { context.contentResolver.delete(it, null, null) } catch (_: Exception) {}
            }
            videoCodec = null
            videoInputSurface = null
            mediaMuxer = null
            outputPfd = null
            outputUri = null
        }
    }

    private fun chooseBestFpsRange(cameraId: String, desiredFps: Int): Range<Int> {
        val fallback = Range(desiredFps, desiredFps)
        val chars = try {
            cameraManager.getCameraCharacteristics(cameraId)
        } catch (_: Exception) {
            return fallback
        }
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return fallback

        return ranges.firstOrNull { it.lower == desiredFps && it.upper == desiredFps }
            ?: ranges.filter { it.upper == desiredFps }.maxByOrNull { it.lower }
            ?: ranges.filter { it.upper <= desiredFps }.maxByOrNull { it.upper }
            ?: ranges.firstOrNull()
            ?: fallback
    }

    private fun applyStabilization(cameraId: String, builder: CaptureRequest.Builder) {
        val chars = try {
            cameraManager.getCameraCharacteristics(cameraId)
        } catch (_: Exception) {
            return
        }
        val videoStab = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
        if (videoStab?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true) {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
            )
            return
        }
        val ois = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        if (ois?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
            )
        }
    }

    private fun applyZoom(cameraId: String, builder: CaptureRequest.Builder, zoomRatio: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
            return
        }
        val chars = try {
            cameraManager.getCameraCharacteristics(cameraId)
        } catch (_: Exception) {
            return
        }
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val z = zoomRatio.coerceAtLeast(1f)
        val cropW = (activeArray.width() / z).toInt()
        val cropH = (activeArray.height() / z).toInt()
        val left = (activeArray.width() - cropW) / 2
        val top = (activeArray.height() - cropH) / 2
        builder.set(
            CaptureRequest.SCALER_CROP_REGION,
            Rect(left, top, left + cropW, top + cropH)
        )
    }
}
