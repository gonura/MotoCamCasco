package com.gonura.motocamcasco.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.gonura.motocamcasco.R
import com.gonura.motocamcasco.audio.AudioMeterSnapshot
import com.gonura.motocamcasco.audio.AudioPipeline
import com.gonura.motocamcasco.audio.BluetoothScoRouter
import com.gonura.motocamcasco.audio.ScoState
import com.gonura.motocamcasco.audio.ScoStatus
import com.gonura.motocamcasco.camera.CameraCatalog
import com.gonura.motocamcasco.camera.CameraLensOption
import com.gonura.motocamcasco.camera.ConcurrentCameraPair
import com.gonura.motocamcasco.camera.EglVideoRenderer
import com.gonura.motocamcasco.camera.SavedVideoResult
import com.gonura.motocamcasco.camera.VideoRecorderEngine
import com.gonura.motocamcasco.data.AppPreferences
import com.gonura.motocamcasco.data.AudioRoutingMode
import com.gonura.motocamcasco.data.RecorderSettings
import com.gonura.motocamcasco.ui.MainActivity
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

data class RecorderUiState(
    val settings: RecorderSettings = RecorderSettings(),
    val lenses: List<CameraLensOption> = emptyList(),
    val activeLens: CameraLensOption? = null,
    val concurrentPair: ConcurrentCameraPair? = null,
    val isDualActive: Boolean = false,
    val isRecording: Boolean = false,
    val isStartingRecording: Boolean = false,
    val elapsedSeconds: Long = 0L,
    val scoStatus: ScoStatus = ScoStatus(),
    val audioMeter: AudioMeterSnapshot = AudioMeterSnapshot(),
    val torchOn: Boolean = false,
    val currentZoom: Float = 1.0f,
    val lastSavedVideo: SavedVideoResult? = null
)

class RecordingService : LifecycleService() {

    inner class LocalBinder : Binder() {
        fun getService(): RecordingService = this@RecordingService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var preferences: AppPreferences
    private lateinit var scoRouter: BluetoothScoRouter
    private lateinit var audioPipeline: AudioPipeline
    private lateinit var cameraCatalog: CameraCatalog
    private lateinit var eglRenderer: EglVideoRenderer
    private lateinit var recorderEngine: VideoRecorderEngine

    private var wakeLock: PowerManager.WakeLock? = null
    private var initialized = false
    private var recordingStartClockMs = 0L
    private var manualScoHold = false
    private var currentDisplayRotationDeg = 0

    private val _uiState = MutableStateFlow(RecorderUiState())
    val uiState: StateFlow<RecorderUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val events: SharedFlow<String> = _events.asSharedFlow()

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (_uiState.value.isRecording) {
                val secs = ((SystemClock.elapsedRealtime() - recordingStartClockMs) / 1000L).coerceAtLeast(0L)
                _uiState.update { it.copy(elapsedSeconds = secs) }
                updateNotification(secs)
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        preferences = AppPreferences(this)
        scoRouter = BluetoothScoRouter(this)
        audioPipeline = AudioPipeline()
        cameraCatalog = CameraCatalog(this)
        eglRenderer = EglVideoRenderer()
        recorderEngine = VideoRecorderEngine(this, cameraCatalog, eglRenderer, audioPipeline)

        createNotificationChannel()

        val saved = preferences.load()
        audioPipeline.rnnoiseEnabled = saved.rnnoiseEnabled
        audioPipeline.highPassEnabled = saved.highPassEnabled
        audioPipeline.micGainDb = saved.micGainDb

        _uiState.update { it.copy(settings = saved) }

        scoRouter.register()
        lifecycleScope.launch {
            scoRouter.status.collect { sco ->
                _uiState.update { it.copy(scoStatus = sco) }
            }
        }

        audioPipeline.setMeterListener(object : AudioPipeline.MeterListener {
            override fun onMeterUpdate(snapshot: AudioMeterSnapshot) {
                _uiState.update { it.copy(audioMeter = snapshot) }
            }
        })

        recorderEngine.errorListener = object : VideoRecorderEngine.ErrorListener {
            override fun onEngineError(message: String) {
                _events.tryEmit(message)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP_RECORDING) {
            stopRecording()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    fun initializeHardwareIfReady() {
        if (initialized) {
            scoRouter.refreshAvailableHeadset()
            return
        }
        if (!eglRenderer.start()) {
            _events.tryEmit("Error inicializando motor OpenGL")
            return
        }

        val lenses = cameraCatalog.discoverLenses()
        val concurrentPair = cameraCatalog.findConcurrentDualPair(lenses)
        val settings = _uiState.value.settings

        val initialLens = lenses.firstOrNull { it.id == settings.selectedCameraId }
            ?: lenses.firstOrNull { !it.isFront && it.shortLabel == "1x" }
            ?: lenses.firstOrNull()

        val useDual = settings.dualCameraEnabled && concurrentPair != null

        _uiState.update {
            it.copy(
                lenses = lenses,
                activeLens = if (useDual) concurrentPair!!.rearLens else initialLens,
                concurrentPair = concurrentPair,
                isDualActive = useDual,
                currentZoom = (if (useDual) concurrentPair!!.rearLens else initialLens)?.defaultZoomRatio ?: 1f
            )
        }

        initialized = true
        reopenActiveCameras()
        startAudioMonitor()
    }

    fun attachPreviewSurface(surface: Surface, width: Int, height: Int, displayRotationDeg: Int) {
        currentDisplayRotationDeg = displayRotationDeg
        eglRenderer.setPreviewDisplayRotation(displayRotationDeg)
        eglRenderer.attachPreviewSurface(surface, width, height)
    }

    fun updatePreviewSize(width: Int, height: Int, displayRotationDeg: Int) {
        currentDisplayRotationDeg = displayRotationDeg
        eglRenderer.setPreviewDisplayRotation(displayRotationDeg)
        eglRenderer.updatePreviewSize(width, height)
    }

    fun detachPreviewSurface() {
        eglRenderer.detachPreviewSurface()
    }

    fun selectLens(lens: CameraLensOption) {
        if (_uiState.value.isRecording) {
            // Si el lente pertenece a la misma cámara lógica, aplica cambio de zoom al vuelo
            val active = _uiState.value.activeLens
            if (active != null && active.cameraId == lens.cameraId && !_uiState.value.isDualActive) {
                setZoomRatio(lens.defaultZoomRatio)
                _uiState.update { it.copy(activeLens = lens) }
            } else {
                _events.tryEmit("Detén la grabación para cambiar de sensor físico")
            }
            return
        }

        val newSettings = _uiState.value.settings.copy(
            selectedCameraId = lens.id,
            dualCameraEnabled = false
        )
        preferences.save(newSettings)
        _uiState.update {
            it.copy(
                settings = newSettings,
                activeLens = lens,
                isDualActive = false,
                torchOn = false,
                currentZoom = lens.defaultZoomRatio
            )
        }
        reopenActiveCameras()
    }

    fun flipFrontBack() {
        val state = _uiState.value
        if (state.isRecording) {
            _events.tryEmit("Detén la grabación para voltear la cámara")
            return
        }
        val currentIsFront = state.activeLens?.isFront == true
        val target = if (currentIsFront) {
            state.lenses.firstOrNull { !it.isFront && it.shortLabel == "1x" }
                ?: state.lenses.firstOrNull { !it.isFront }
        } else {
            state.lenses.firstOrNull { it.isFront }
        }
        if (target != null) {
            selectLens(target)
        }
    }

    fun toggleDualCamera() {
        val state = _uiState.value
        if (state.isRecording) {
            _events.tryEmit("Detén la grabación para activar o desactivar modo Dual")
            return
        }
        val pair = state.concurrentPair
        if (pair == null) {
            _events.tryEmit("Este teléfono no soporta grabación simultánea con 2 cámaras")
            return
        }

        val enableDual = !state.isDualActive
        val newSettings = state.settings.copy(dualCameraEnabled = enableDual)
        preferences.save(newSettings)
        val mainLens = if (enableDual) pair.rearLens else (
            state.lenses.firstOrNull { it.id == newSettings.selectedCameraId } ?: pair.rearLens
            )
        _uiState.update {
            it.copy(
                settings = newSettings,
                isDualActive = enableDual,
                activeLens = mainLens,
                torchOn = false,
                currentZoom = mainLens.defaultZoomRatio
            )
        }
        reopenActiveCameras()
    }

    fun setZoomRatio(ratio: Float) {
        val lens = _uiState.value.activeLens ?: return
        val clamped = ratio.coerceIn(lens.minZoomRatio, lens.maxZoomRatio)
        recorderEngine.setZoomRatio(clamped)
        _uiState.update { it.copy(currentZoom = clamped) }
    }

    fun toggleTorch() {
        val next = !_uiState.value.torchOn
        if (recorderEngine.setTorchEnabled(next)) {
            _uiState.update { it.copy(torchOn = next) }
        } else {
            _events.tryEmit("Linterna disponible solo en cámara trasera")
        }
    }

    fun toggleRnnoise() {
        val next = !_uiState.value.settings.rnnoiseEnabled
        updateSettings(_uiState.value.settings.copy(rnnoiseEnabled = next))
        _events.tryEmit(if (next) "RNNoise activado (supresión de motor/viento)" else "RNNoise desactivado")
    }

    fun toggleManualBluetoothSco() {
        val state = _uiState.value
        if (state.scoStatus.state == ScoState.CONNECTED) {
            manualScoHold = false
            if (!state.isRecording) {
                scoRouter.disconnectSco()
                startAudioMonitor()
                _events.tryEmit("Canal SCO liberado (vuelve a modo música A2DP)")
            } else {
                _events.tryEmit("El micrófono del casco está en uso durante la grabación")
            }
            return
        }

        val mode = if (state.settings.audioRoutingMode == AudioRoutingMode.PHONE_MIC) {
            AudioRoutingMode.AUTO_SCO
        } else {
            state.settings.audioRoutingMode
        }

        scoRouter.connectSco(mode) { connected ->
            if (connected) {
                manualScoHold = true
                startAudioMonitor()
                _events.tryEmit("Micrófono del casco conectado (SCO activo)")
            } else {
                manualScoHold = false
                _events.tryEmit("No se detectó intercomunicador Bluetooth encendido")
            }
        }
    }

    fun updateSettings(newSettings: RecorderSettings) {
        val prev = _uiState.value.settings
        preferences.save(newSettings)

        audioPipeline.rnnoiseEnabled = newSettings.rnnoiseEnabled
        audioPipeline.highPassEnabled = newSettings.highPassEnabled
        audioPipeline.micGainDb = newSettings.micGainDb
        eglRenderer.updatePipLayout(newSettings.pipCorner, newSettings.pipScale)

        _uiState.update { it.copy(settings = newSettings) }

        if (!uiState.value.isRecording && initialized) {
            val cameraConfigChanged =
                prev.resolution != newSettings.resolution ||
                    prev.fps != newSettings.fps ||
                    prev.stabilizationEnabled != newSettings.stabilizationEnabled
            if (cameraConfigChanged) {
                reopenActiveCameras()
            }

            val audioConfigChanged =
                prev.audioRoutingMode != newSettings.audioRoutingMode ||
                    prev.hardwareNsEnabled != newSettings.hardwareNsEnabled
            if (audioConfigChanged) {
                if (newSettings.audioRoutingMode == AudioRoutingMode.PHONE_MIC) {
                    manualScoHold = false
                    scoRouter.disconnectSco()
                }
                startAudioMonitor()
            }
        }
    }

    fun startRecording() {
        val state = _uiState.value
        if (state.isRecording || state.isStartingRecording) return
        if (!initialized) {
            initializeHardwareIfReady()
        }

        _uiState.update { it.copy(isStartingRecording = true) }

        val settings = _uiState.value.settings
        val wantsBluetooth = settings.audioRoutingMode != AudioRoutingMode.PHONE_MIC

        if (wantsBluetooth && scoRouter.status.value.state != ScoState.CONNECTED) {
            scoRouter.connectSco(settings.audioRoutingMode) { connected ->
                if (!connected && settings.audioRoutingMode != AudioRoutingMode.AUTO_SCO) {
                    _events.tryEmit("No se pudo abrir canal SCO del casco; usando micrófono del teléfono")
                }
                beginRecordingPipeline()
            }
        } else {
            beginRecordingPipeline()
        }
    }

    private fun beginRecordingPipeline() {
        val settings = _uiState.value.settings
        startAudioMonitor()

        val startIntent = Intent(this, RecordingService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(startIntent)
        } else {
            startService(startIntent)
        }

        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(0L),
            serviceType
        )
        acquireWakeLock()

        val started = recorderEngine.startRecording(settings, currentDisplayRotationDeg)
        if (!started) {
            releaseWakeLock()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            _uiState.update { it.copy(isStartingRecording = false, isRecording = false) }
            return
        }

        recordingStartClockMs = SystemClock.elapsedRealtime()
        _uiState.update {
            it.copy(
                isStartingRecording = false,
                isRecording = true,
                elapsedSeconds = 0L
            )
        }
        mainHandler.removeCallbacks(timerRunnable)
        mainHandler.postDelayed(timerRunnable, 1000L)
    }

    fun stopRecording() {
        if (!_uiState.value.isRecording && !_uiState.value.isStartingRecording) return

        mainHandler.removeCallbacks(timerRunnable)
        val result = recorderEngine.stopRecording()
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)

        _uiState.update {
            it.copy(
                isRecording = false,
                isStartingRecording = false,
                elapsedSeconds = 0L,
                lastSavedVideo = result ?: it.lastSavedVideo
            )
        }

        if (!manualScoHold) {
            scoRouter.disconnectSco()
            startAudioMonitor()
        }

        if (result != null) {
            com.gonura.motocamcasco.sync.AutoSyncWorker.enqueueAfterRecording(this)
            _events.tryEmit("Video guardado: ${result.fileName}")
        }
    }

    private fun reopenActiveCameras() {
        val state = _uiState.value
        val primary = state.activeLens ?: return
        val secondary = if (state.isDualActive) state.concurrentPair?.frontLens else null
        recorderEngine.openCameraSession(primary, secondary, state.settings)
    }

    private fun startAudioMonitor() {
        val settings = _uiState.value.settings
        val btDevice = if (settings.audioRoutingMode != AudioRoutingMode.PHONE_MIC) {
            scoRouter.findPreferredInputDevice()
        } else {
            null
        }
        audioPipeline.startCapture(
            routingMode = settings.audioRoutingMode,
            preferredDevice = btDevice,
            useHardwareNs = settings.hardwareNsEnabled
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Grabación de video y audio en segundo plano",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Mantiene activa la cámara y el micrófono Bluetooth del casco"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(elapsedSeconds: Long): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, RecordingService::class.java).apply { action = ACTION_STOP_RECORDING },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val state = _uiState.value
        val micLabel = if (state.scoStatus.state == ScoState.CONNECTED) {
            state.scoStatus.deviceName ?: "Casco BT"
        } else {
            "Mic Teléfono"
        }
        val dspLabel = if (state.settings.rnnoiseEnabled) "RNNoise ON" else "Audio directo"
        val camLabel = if (state.isDualActive) "Dual PiP" else (state.activeLens?.shortLabel ?: "Cámara")

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_rec)
            .setContentTitle("Grabando ${formatDuration(elapsedSeconds)} · $camLabel")
            .setContentText("$micLabel · $dspLabel")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_stop, "Detener", stopIntent)
            .build()
    }

    private fun updateNotification(elapsedSeconds: Long) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(elapsedSeconds))
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MotoCamCasco::RecordingLock")
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        if (_uiState.value.isRecording) {
            stopRecording()
        }
        recorderEngine.release()
        audioPipeline.stopCapture()
        scoRouter.unregister()
        eglRenderer.release()
        releaseWakeLock()
    }

    companion object {
        const val ACTION_STOP_RECORDING = "com.gonura.motocamcasco.ACTION_STOP_RECORDING"
        private const val CHANNEL_ID = "motocam_recording_channel"
        private const val NOTIFICATION_ID = 4021

        fun formatDuration(seconds: Long): String {
            val h = seconds / 3600
            val m = (seconds % 3600) / 60
            val s = seconds % 60
            return if (h > 0) {
                String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
            } else {
                String.format(Locale.US, "%02d:%02d", m, s)
            }
        }
    }
}
