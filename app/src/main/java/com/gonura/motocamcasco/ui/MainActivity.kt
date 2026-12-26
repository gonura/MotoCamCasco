package com.gonura.motocamcasco.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.TypedValue
import android.view.Gravity
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.gonura.motocamcasco.R
import com.gonura.motocamcasco.audio.ScoState
import com.gonura.motocamcasco.camera.CameraLensOption
import com.gonura.motocamcasco.databinding.ActivityMainBinding
import com.gonura.motocamcasco.service.RecorderUiState
import com.gonura.motocamcasco.service.RecordingService
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var binding: ActivityMainBinding
    private var recordingService: RecordingService? = null
    private var serviceBound = false
    private var surfaceReady = false
    private var lastRenderedLensSignature: String = ""

    private lateinit var scaleDetector: ScaleGestureDetector

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasRequiredPermissions()) {
            binding.permissionOverlay.visibility = View.GONE
            recordingService?.initializeHardwareIfReady()
            attachSurfaceIfPossible()
        } else {
            binding.permissionOverlay.visibility = View.VISIBLE
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? RecordingService.LocalBinder ?: return
            val svc = binder.getService()
            recordingService = svc
            serviceBound = true
            observeService(svc)
            if (hasRequiredPermissions()) {
                svc.initializeHardwareIfReady()
                attachSurfaceIfPossible()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            recordingService = null
            serviceBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.previewSurfaceView.holder.addCallback(this)

        scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val svc = recordingService ?: return false
                    val current = svc.uiState.value.currentZoom
                    svc.setZoomRatio(current * detector.scaleFactor)
                    return true
                }
            }
        )

        binding.previewSurfaceView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            true
        }

        bindClickListeners()
        checkPermissionsOrRequest()
        com.gonura.motocamcasco.sync.AutoSyncWorker.schedulePeriodic(this)
        triggerAutoSyncIfOnWifi()
    }

    private fun triggerAutoSyncIfOnWifi() {
        val syncPrefs = com.gonura.motocamcasco.sync.CloudSyncPreferences(this)
        val cfg = syncPrefs.loadConfig()
        if (!cfg.hasServerConfigured || !cfg.autoSyncOnWifi) return
        if (cfg.wifiOnly && !com.gonura.motocamcasco.sync.CloudSyncManager.isOnWifiOrUnmetered(this)) return
        lifecycleScope.launch {
            val res = com.gonura.motocamcasco.sync.CloudSyncManager.syncVideoLibrary(this@MainActivity, forceManual = false)
            if (res.uploadedCount > 0 || res.needsTailscale) {
                Toast.makeText(this@MainActivity, res.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, RecordingService::class.java)
        startService(intent)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        recordingService?.detachPreviewSurface()
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        attachSurfaceIfPossible()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceReady = true
        if (width > 0 && height > 0) {
            recordingService?.updatePreviewSize(width, height, getDisplayRotationDegrees())
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        recordingService?.detachPreviewSurface()
    }

    private fun attachSurfaceIfPossible() {
        if (!surfaceReady || !hasRequiredPermissions()) return
        val holder = binding.previewSurfaceView.holder
        val surface = holder.surface ?: return
        if (!surface.isValid) return
        val w = binding.previewSurfaceView.width.coerceAtLeast(1)
        val h = binding.previewSurfaceView.height.coerceAtLeast(1)
        recordingService?.attachPreviewSurface(surface, w, h, getDisplayRotationDegrees())
    }

    private fun bindClickListeners() {
        binding.btnGrantPermissions.setOnClickListener {
            requestMissingPermissions()
        }

        binding.btnShutterContainer.setOnClickListener {
            if (!hasRequiredPermissions()) {
                requestMissingPermissions()
                return@setOnClickListener
            }
            val svc = recordingService ?: return@setOnClickListener
            val st = svc.uiState.value
            if (st.isRecording) {
                svc.stopRecording()
            } else if (!st.isStartingRecording) {
                svc.startRecording()
            }
        }

        binding.btnQuickSco.setOnClickListener {
            recordingService?.toggleManualBluetoothSco()
        }

        binding.audioStatusPill.setOnClickListener {
            recordingService?.toggleManualBluetoothSco()
        }

        binding.btnQuickRnnoise.setOnClickListener {
            recordingService?.toggleRnnoise()
        }

        binding.btnQuickDual.setOnClickListener {
            recordingService?.toggleDualCamera()
        }

        binding.btnTorch.setOnClickListener {
            recordingService?.toggleTorch()
        }

        binding.btnFlipCamera.setOnClickListener {
            recordingService?.flipFrontBack()
        }

        binding.btnGallery.setOnClickListener {
            startActivity(Intent(this, GalleryActivity::class.java))
        }

        binding.btnSettings.setOnClickListener {
            openSettingsSheet()
        }
    }

    private fun observeService(svc: RecordingService) {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    svc.uiState.collect { state ->
                        renderState(state)
                    }
                }
                launch {
                    svc.events.collect { msg ->
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun renderState(state: RecorderUiState) {
        if (state.settings.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        // Indicador de micrófono y nivel dB
        val sco = state.scoStatus
        val meter = state.audioMeter
        val micColor = when {
            sco.state == ScoState.CONNECTED || meter.isBluetoothRouted ->
                ContextCompat.getColor(this, R.color.accent_cyan)
            sco.state == ScoState.CONNECTING ->
                ContextCompat.getColor(this, R.color.accent_amber)
            else ->
                ContextCompat.getColor(this, R.color.accent_emerald)
        }
        binding.viewMicDot.backgroundTintList = ColorStateList.valueOf(micColor)

        val micText = when {
            sco.state == ScoState.CONNECTING -> "Conectando casco BT..."
            sco.state == ScoState.CONNECTED -> sco.deviceName ?: "Casco BT (SCO)"
            meter.isBluetoothRouted -> meter.activeInputName
            else -> meter.activeInputName
        }
        binding.tvMicSource.text = micText
        binding.tvDbValue.text = String.format(Locale.US, "%d dB", meter.dbLevel.toInt())
        binding.audioVuMeter.updateLevel(meter.dbLevel)

        // Badge superior derecho (especificaciones o reloj REC)
        if (state.isRecording) {
            binding.recBadge.setBackgroundResource(R.drawable.bg_rec_pill)
            binding.viewRecDot.visibility = View.VISIBLE
            binding.tvSpecOrTimer.text = "REC ${RecordingService.formatDuration(state.elapsedSeconds)}"
        } else {
            binding.recBadge.setBackgroundResource(R.drawable.bg_hud_pill)
            binding.viewRecDot.visibility = View.GONE
            val resShort = when (state.settings.resolution.height) {
                720 -> "720p"
                2160 -> "4K"
                else -> "1080p"
            }
            binding.tvSpecOrTimer.text = "$resShort · ${state.settings.fps} · v${com.gonura.motocamcasco.BuildConfig.VERSION_NAME}"
        }

        // Botón rápido Casco BT
        when (sco.state) {
            ScoState.CONNECTED -> {
                binding.btnQuickSco.text = "Casco BT ON"
                binding.btnQuickSco.setBackgroundResource(R.drawable.bg_lens_pill_active)
                binding.btnQuickSco.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
            }
            ScoState.CONNECTING -> {
                binding.btnQuickSco.text = "Conectando..."
                binding.btnQuickSco.setBackgroundResource(R.drawable.bg_lens_pill)
                binding.btnQuickSco.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
            }
            else -> {
                binding.btnQuickSco.text = if (sco.headsetDetected) "Activar Casco" else "Casco BT"
                binding.btnQuickSco.setBackgroundResource(R.drawable.bg_lens_pill)
                binding.btnQuickSco.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            }
        }

        // Botón rápido RNNoise
        if (state.settings.rnnoiseEnabled) {
            binding.btnQuickRnnoise.text = "RNNoise ON"
            binding.btnQuickRnnoise.setBackgroundResource(R.drawable.bg_lens_pill_active)
            binding.btnQuickRnnoise.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
        } else {
            binding.btnQuickRnnoise.text = "RNNoise OFF"
            binding.btnQuickRnnoise.setBackgroundResource(R.drawable.bg_lens_pill)
            binding.btnQuickRnnoise.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }

        // Botón rápido Dual PiP
        val dualSupported = state.concurrentPair != null
        binding.btnQuickDual.alpha = if (dualSupported) 1f else 0.45f
        if (state.isDualActive) {
            binding.btnQuickDual.text = "Dual PiP ON"
            binding.btnQuickDual.setBackgroundResource(R.drawable.bg_lens_pill_active)
            binding.btnQuickDual.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
        } else {
            binding.btnQuickDual.text = "Dual PiP"
            binding.btnQuickDual.setBackgroundResource(R.drawable.bg_lens_pill)
            binding.btnQuickDual.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        }

        // Linterna
        binding.btnTorch.setBackgroundResource(
            if (state.torchOn) R.drawable.bg_lens_pill_active else R.drawable.bg_lens_pill
        )
        binding.btnTorch.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (state.torchOn) R.color.accent_amber else R.color.text_primary)
        )

        // Botón disparador principal
        if (state.isStartingRecording) {
            binding.viewShutterCore.visibility = View.INVISIBLE
            binding.progressStarting.visibility = View.VISIBLE
        } else {
            binding.viewShutterCore.visibility = View.VISIBLE
            binding.progressStarting.visibility = View.GONE
            val lp = binding.viewShutterCore.layoutParams
            if (state.isRecording) {
                val sizePx = dpToPx(32)
                lp.width = sizePx
                lp.height = sizePx
                binding.viewShutterCore.setBackgroundResource(R.drawable.bg_shutter_rec)
            } else {
                val sizePx = dpToPx(62)
                lp.width = sizePx
                lp.height = sizePx
                binding.viewShutterCore.setBackgroundResource(R.drawable.bg_shutter_idle)
            }
            binding.viewShutterCore.layoutParams = lp
        }

        // Selector dinámico de lentes
        renderLensPills(state.lenses, state.activeLens, state.isDualActive)
    }

    private fun renderLensPills(
        lenses: List<CameraLensOption>,
        activeLens: CameraLensOption?,
        isDual: Boolean
    ) {
        val signature = lenses.joinToString(",") { it.id } + "|" + (activeLens?.id ?: "") + "|" + isDual
        if (signature == lastRenderedLensSignature) return
        lastRenderedLensSignature = signature

        binding.lensContainer.removeAllViews()
        for (lens in lenses) {
            val isSelected = !isDual && activeLens?.id == lens.id
            val tv = TextView(this).apply {
                text = lens.shortLabel
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dpToPx(16), dpToPx(8), dpToPx(16), dpToPx(8))
                setBackgroundResource(if (isSelected) R.drawable.bg_lens_pill_active else R.drawable.bg_lens_pill)
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (isSelected) R.color.accent_cyan else R.color.text_primary
                    )
                )
                setOnClickListener {
                    recordingService?.selectLens(lens)
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dpToPx(4)
                marginEnd = dpToPx(4)
            }
            binding.lensContainer.addView(tv, lp)
        }
    }

    private fun openSettingsSheet() {
        val svc = recordingService ?: return
        val state = svc.uiState.value
        val activeLens = state.activeLens
        val sheet = SettingsBottomSheet().apply {
            configure(
                settings = state.settings,
                supportedResolutions = activeLens?.supportedResolutions
                    ?: com.gonura.motocamcasco.data.VideoResolution.entries,
                supports60Fps = activeLens?.supports60Fps ?: false,
                isRecordingLocked = state.isRecording,
                listener = { updated ->
                    svc.updateSettings(updated)
                }
            )
        }
        sheet.show(supportFragmentManager, "MotoCamSettings")
    }

    private fun checkPermissionsOrRequest() {
        if (hasRequiredPermissions()) {
            binding.permissionOverlay.visibility = View.GONE
        } else {
            binding.permissionOverlay.visibility = View.VISIBLE
            requestMissingPermissions()
        }
    }

    private fun hasRequiredPermissions(): Boolean {
        val required = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            required.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            required.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return required.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestMissingPermissions() {
        val perms = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
            perms.add(Manifest.permission.READ_MEDIA_VIDEO)
        } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun getDisplayRotationDegrees(): Int {
        val rot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
        return when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun dpToPx(dp: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            resources.displayMetrics
        ).toInt()
}
