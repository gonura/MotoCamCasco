package com.gonura.motocamcasco.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.gonura.motocamcasco.R
import com.gonura.motocamcasco.data.AudioRoutingMode
import com.gonura.motocamcasco.data.OrientationMode
import com.gonura.motocamcasco.data.PipCorner
import com.gonura.motocamcasco.data.RecorderSettings
import com.gonura.motocamcasco.data.VideoCodec
import com.gonura.motocamcasco.data.VideoResolution
import com.gonura.motocamcasco.databinding.BottomSheetSettingsBinding
import com.gonura.motocamcasco.sync.AutoSyncWorker
import com.gonura.motocamcasco.sync.CloudSyncConfig
import com.gonura.motocamcasco.sync.CloudSyncManager
import com.gonura.motocamcasco.sync.CloudSyncPreferences
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.launch
import java.util.Locale

class SettingsBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetSettingsBinding? = null
    private val binding get() = _binding!!

    private var currentSettings: RecorderSettings = RecorderSettings()
    private var supportedResolutions: List<VideoResolution> = VideoResolution.entries
    private var supports60Fps: Boolean = true
    private var isRecordingLocked: Boolean = false
    private var onSettingsChanged: ((RecorderSettings) -> Unit)? = null

    fun configure(
        settings: RecorderSettings,
        supportedResolutions: List<VideoResolution>,
        supports60Fps: Boolean,
        isRecordingLocked: Boolean,
        listener: (RecorderSettings) -> Unit
    ) {
        this.currentSettings = settings
        this.supportedResolutions = supportedResolutions
        this.supports60Fps = supports60Fps
        this.isRecordingLocked = isRecordingLocked
        this.onSettingsChanged = listener
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        bindInitialState()
        bindListeners()
        bindCloudSyncSection()
    }

    private fun bindCloudSyncSection() {
        val ctx = requireContext()
        val syncPrefs = CloudSyncPreferences(ctx)
        val cfg = syncPrefs.loadConfig()

        binding.etVideoSyncPrimary.setText(cfg.primaryUrl)
        binding.etVideoSyncFallback.setText(cfg.fallbackUrl)
        binding.etVideoSyncKey.setText(cfg.apiKey)
        binding.switchVideoAutoSync.isChecked = cfg.autoSyncOnWifi
        binding.switchVideoWifiOnly.isChecked = cfg.wifiOnly
        binding.switchVideoDeleteAfterSync.isChecked = cfg.deleteAfterSync
        binding.tvVideoSyncSheetStatus.text = syncPrefs.getLastSyncSummary()

        fun saveSync(): CloudSyncConfig {
            val updated = CloudSyncConfig(
                primaryUrl = binding.etVideoSyncPrimary.text?.toString().orEmpty(),
                fallbackUrl = binding.etVideoSyncFallback.text?.toString().orEmpty(),
                apiKey = binding.etVideoSyncKey.text?.toString().orEmpty(),
                autoSyncOnWifi = binding.switchVideoAutoSync.isChecked,
                wifiOnly = binding.switchVideoWifiOnly.isChecked,
                deleteAfterSync = binding.switchVideoDeleteAfterSync.isChecked
            )
            syncPrefs.saveConfig(updated)
            AutoSyncWorker.schedulePeriodic(ctx)
            return syncPrefs.loadConfig()
        }

        binding.switchVideoAutoSync.setOnCheckedChangeListener { _, _ -> saveSync() }
        binding.switchVideoWifiOnly.setOnCheckedChangeListener { _, _ -> saveSync() }
        binding.switchVideoDeleteAfterSync.setOnCheckedChangeListener { _, _ -> saveSync() }

        binding.btnVideoSyncTest.setOnClickListener {
            val saved = saveSync()
            if (!saved.hasServerConfigured) {
                Toast.makeText(ctx, "Ingresa la IP de tu red de casa o Tailscale", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.tvVideoSyncSheetStatus.text = "Probando conexión..."
            viewLifecycleOwner.lifecycleScope.launch {
                val p1 = if (saved.primaryUrl.isNotBlank()) CloudSyncManager.pingServer(saved.primaryUrl, saved.apiKey, 2000) else null
                val msg = when {
                    p1?.ok == true -> "Red de casa OK · ${p1.hostName} (${p1.latencyMs} ms · ${p1.freeSpaceText})"
                    saved.fallbackUrl.isNotBlank() -> {
                        val p2 = CloudSyncManager.pingServer(saved.fallbackUrl, saved.apiKey, 3000)
                        if (p2.ok) {
                            "Tailscale OK · ${p2.hostName} (${p2.latencyMs} ms · ${p2.freeSpaceText})"
                        } else if (!CloudSyncManager.isVpnActive(ctx)) {
                            "No estás en la red de tu casa. Activa Tailscale para conectar con tu PC."
                        } else {
                            "Sin conexión: ${p2.error}"
                        }
                    }
                    else -> "Sin conexión a ${saved.primaryUrl}: ${p1?.error ?: "revisa red"}"
                }
                _binding?.tvVideoSyncSheetStatus?.text = msg
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }

        binding.btnVideoSyncNowSheet.setOnClickListener {
            val saved = saveSync()
            if (!saved.hasServerConfigured) {
                Toast.makeText(ctx, "Ingresa primero la URL del servidor", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.tvVideoSyncSheetStatus.text = "Sincronizando videos..."
            viewLifecycleOwner.lifecycleScope.launch {
                val res = CloudSyncManager.syncVideoLibrary(ctx, forceManual = true)
                _binding?.tvVideoSyncSheetStatus?.text = res.message
                Toast.makeText(ctx, res.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun bindInitialState() {
        val s = currentSettings

        binding.chipGroupAudioMode.check(
            when (s.audioRoutingMode) {
                AudioRoutingMode.AUTO_SCO -> R.id.chipAudioAutoSco
                AudioRoutingMode.FORCE_SCO_HYPEROS -> R.id.chipAudioHyperOs
                AudioRoutingMode.FORCE_SCO_TELEGRAM -> R.id.chipAudioTelegram
                AudioRoutingMode.PHONE_MIC -> R.id.chipAudioPhone
            }
        )

        binding.switchRnnoise.isChecked = s.rnnoiseEnabled
        binding.switchHighPass.isChecked = s.highPassEnabled
        binding.switchHwNs.isChecked = s.hardwareNsEnabled

        binding.sliderGain.value = s.micGainDb.coerceIn(-6f, 18f)
        binding.tvGainLabel.text = formatGain(s.micGainDb)

        binding.chipGroupAudioBitrate.check(
            when (s.audioBitrateKbps) {
                96 -> R.id.chipAudio96
                192 -> R.id.chipAudio192
                else -> R.id.chipAudio128
            }
        )

        binding.chipRes720.isEnabled = !isRecordingLocked && supportedResolutions.contains(VideoResolution.HD_720P)
        binding.chipRes1080.isEnabled = !isRecordingLocked && supportedResolutions.contains(VideoResolution.FHD_1080P)
        binding.chipRes4k.isEnabled = !isRecordingLocked && supportedResolutions.contains(VideoResolution.UHD_4K)
        binding.chipGroupResolution.check(
            when (s.resolution) {
                VideoResolution.HD_720P -> R.id.chipRes720
                VideoResolution.FHD_1080P -> R.id.chipRes1080
                VideoResolution.UHD_4K -> R.id.chipRes4k
            }
        )

        binding.chipFps30.isEnabled = !isRecordingLocked
        binding.chipFps60.isEnabled = !isRecordingLocked && supports60Fps
        binding.chipGroupFps.check(if (s.fps >= 60 && supports60Fps) R.id.chipFps60 else R.id.chipFps30)

        binding.chipGroupVideoBitrate.check(
            when (s.videoBitrateMbps) {
                4 -> R.id.chipBr4
                8 -> R.id.chipBr8
                16 -> R.id.chipBr16
                24 -> R.id.chipBr24
                else -> R.id.chipBr12
            }
        )

        binding.chipGroupCodec.check(
            when (s.videoCodec) {
                VideoCodec.H264 -> R.id.chipCodecH264
                VideoCodec.H265 -> R.id.chipCodecH265
            }
        )

        binding.chipGroupOrientation.check(
            when (s.orientationMode) {
                OrientationMode.PORTRAIT -> R.id.chipOrientPortrait
                OrientationMode.LANDSCAPE -> R.id.chipOrientLandscape
                OrientationMode.AUTO -> R.id.chipOrientAuto
            }
        )

        binding.switchStabilization.isChecked = s.stabilizationEnabled
        binding.switchKeepScreenOn.isChecked = s.keepScreenOn

        binding.chipGroupPipCorner.check(
            when (s.pipCorner) {
                PipCorner.TOP_RIGHT -> R.id.chipPipTR
                PipCorner.TOP_LEFT -> R.id.chipPipTL
                PipCorner.BOTTOM_RIGHT -> R.id.chipPipBR
                PipCorner.BOTTOM_LEFT -> R.id.chipPipBL
            }
        )

        // Bloquea cambios estructurales de video/audio mientras graba; RNNoise, HPF, ganancia y PiP siguen en vivo
        val videoControlsEnabled = !isRecordingLocked
        for (chip in listOf(
            binding.chipAudioAutoSco, binding.chipAudioHyperOs,
            binding.chipAudioTelegram, binding.chipAudioPhone,
            binding.chipAudio96, binding.chipAudio128, binding.chipAudio192,
            binding.chipBr4, binding.chipBr8, binding.chipBr12, binding.chipBr16, binding.chipBr24,
            binding.chipCodecH264, binding.chipCodecH265,
            binding.chipOrientPortrait, binding.chipOrientLandscape, binding.chipOrientAuto
        )) {
            chip.isEnabled = videoControlsEnabled
        }
        binding.switchHwNs.isEnabled = videoControlsEnabled
        binding.switchStabilization.isEnabled = videoControlsEnabled
    }

    private fun bindListeners() {
        binding.chipGroupAudioMode.setOnCheckedStateChangeListener { _, checkedIds ->
            val mode = when (checkedIds.firstOrNull()) {
                R.id.chipAudioHyperOs -> AudioRoutingMode.FORCE_SCO_HYPEROS
                R.id.chipAudioTelegram -> AudioRoutingMode.FORCE_SCO_TELEGRAM
                R.id.chipAudioPhone -> AudioRoutingMode.PHONE_MIC
                else -> AudioRoutingMode.AUTO_SCO
            }
            emit(currentSettings.copy(audioRoutingMode = mode))
        }

        binding.switchRnnoise.setOnCheckedChangeListener { _, checked ->
            emit(currentSettings.copy(rnnoiseEnabled = checked))
        }

        binding.switchHighPass.setOnCheckedChangeListener { _, checked ->
            emit(currentSettings.copy(highPassEnabled = checked))
        }

        binding.switchHwNs.setOnCheckedChangeListener { _, checked ->
            emit(currentSettings.copy(hardwareNsEnabled = checked))
        }

        binding.sliderGain.addOnChangeListener { _, value, fromUser ->
            binding.tvGainLabel.text = formatGain(value)
            if (fromUser) {
                emit(currentSettings.copy(micGainDb = value))
            }
        }

        binding.chipGroupAudioBitrate.setOnCheckedStateChangeListener { _, checkedIds ->
            val kbps = when (checkedIds.firstOrNull()) {
                R.id.chipAudio96 -> 96
                R.id.chipAudio192 -> 192
                else -> 128
            }
            emit(currentSettings.copy(audioBitrateKbps = kbps))
        }

        binding.chipGroupResolution.setOnCheckedStateChangeListener { _, checkedIds ->
            val res = when (checkedIds.firstOrNull()) {
                R.id.chipRes720 -> VideoResolution.HD_720P
                R.id.chipRes4k -> VideoResolution.UHD_4K
                else -> VideoResolution.FHD_1080P
            }
            emit(currentSettings.copy(resolution = res))
        }

        binding.chipGroupFps.setOnCheckedStateChangeListener { _, checkedIds ->
            val fps = if (checkedIds.firstOrNull() == R.id.chipFps60) 60 else 30
            emit(currentSettings.copy(fps = fps))
        }

        binding.chipGroupVideoBitrate.setOnCheckedStateChangeListener { _, checkedIds ->
            val mbps = when (checkedIds.firstOrNull()) {
                R.id.chipBr4 -> 4
                R.id.chipBr8 -> 8
                R.id.chipBr16 -> 16
                R.id.chipBr24 -> 24
                else -> 12
            }
            emit(currentSettings.copy(videoBitrateMbps = mbps))
        }

        binding.chipGroupCodec.setOnCheckedStateChangeListener { _, checkedIds ->
            val codec = if (checkedIds.firstOrNull() == R.id.chipCodecH265) {
                VideoCodec.H265
            } else {
                VideoCodec.H264
            }
            emit(currentSettings.copy(videoCodec = codec))
        }

        binding.chipGroupOrientation.setOnCheckedStateChangeListener { _, checkedIds ->
            val orient = when (checkedIds.firstOrNull()) {
                R.id.chipOrientLandscape -> OrientationMode.LANDSCAPE
                R.id.chipOrientAuto -> OrientationMode.AUTO
                else -> OrientationMode.PORTRAIT
            }
            emit(currentSettings.copy(orientationMode = orient))
        }

        binding.switchStabilization.setOnCheckedChangeListener { _, checked ->
            emit(currentSettings.copy(stabilizationEnabled = checked))
        }

        binding.chipGroupPipCorner.setOnCheckedStateChangeListener { _, checkedIds ->
            val corner = when (checkedIds.firstOrNull()) {
                R.id.chipPipTL -> PipCorner.TOP_LEFT
                R.id.chipPipBR -> PipCorner.BOTTOM_RIGHT
                R.id.chipPipBL -> PipCorner.BOTTOM_LEFT
                else -> PipCorner.TOP_RIGHT
            }
            emit(currentSettings.copy(pipCorner = corner))
        }

        binding.switchKeepScreenOn.setOnCheckedChangeListener { _, checked ->
            emit(currentSettings.copy(keepScreenOn = checked))
        }
    }

    private fun emit(updated: RecorderSettings) {
        currentSettings = updated
        onSettingsChanged?.invoke(updated)
    }

    private fun formatGain(db: Float): String {
        val rounded = db.toInt()
        return if (rounded >= 0) {
            String.format(Locale.US, "+%d dB", rounded)
        } else {
            String.format(Locale.US, "%d dB", rounded)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
