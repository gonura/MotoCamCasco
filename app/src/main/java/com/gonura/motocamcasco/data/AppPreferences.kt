package com.gonura.motocamcasco.data

import android.content.Context
import android.content.SharedPreferences

enum class VideoResolution(val width: Int, val height: Int, val label: String) {
    HD_720P(1280, 720, "720p HD"),
    FHD_1080P(1920, 1080, "1080p Full HD"),
    UHD_4K(3840, 2160, "4K UHD");

    companion object {
        fun fromName(name: String?): VideoResolution =
            entries.firstOrNull { it.name == name } ?: FHD_1080P
    }
}

enum class VideoCodec(val mimeType: String, val label: String) {
    H264("video/avc", "H.264 (AVC)"),
    H265("video/hevc", "H.265 (HEVC)");

    companion object {
        fun fromName(name: String?): VideoCodec =
            entries.firstOrNull { it.name == name } ?: H264
    }
}

enum class OrientationMode(val label: String) {
    PORTRAIT("Vertical"),
    LANDSCAPE("Horizontal"),
    AUTO("Automática");

    companion object {
        fun fromName(name: String?): OrientationMode =
            entries.firstOrNull { it.name == name } ?: PORTRAIT
    }
}

enum class AudioRoutingMode(val label: String, val shortLabel: String) {
    AUTO_SCO("Auto Casco BT (SCO)", "Auto BT"),
    FORCE_SCO_HYPEROS("Forzar Casco BT (HyperOS)", "SCO HyperOS"),
    FORCE_SCO_TELEGRAM("Forzar Casco BT (Telegram)", "SCO Telegram"),
    PHONE_MIC("Micrófono del teléfono", "Mic Teléfono");

    companion object {
        fun fromName(name: String?): AudioRoutingMode =
            entries.firstOrNull { it.name == name } ?: AUTO_SCO
    }
}

enum class PipCorner(val label: String) {
    TOP_RIGHT("Arriba derecha"),
    TOP_LEFT("Arriba izquierda"),
    BOTTOM_RIGHT("Abajo derecha"),
    BOTTOM_LEFT("Abajo izquierda");

    companion object {
        fun fromName(name: String?): PipCorner =
            entries.firstOrNull { it.name == name } ?: TOP_RIGHT
    }
}

data class RecorderSettings(
    val resolution: VideoResolution = VideoResolution.FHD_1080P,
    val fps: Int = 30,
    val videoBitrateMbps: Int = 12,
    val videoCodec: VideoCodec = VideoCodec.H264,
    val stabilizationEnabled: Boolean = true,
    val orientationMode: OrientationMode = OrientationMode.PORTRAIT,
    val audioRoutingMode: AudioRoutingMode = AudioRoutingMode.AUTO_SCO,
    val rnnoiseEnabled: Boolean = true,
    val highPassEnabled: Boolean = true,
    val hardwareNsEnabled: Boolean = false,
    val micGainDb: Float = 3f,
    val audioBitrateKbps: Int = 128,
    val pipCorner: PipCorner = PipCorner.TOP_RIGHT,
    val pipScale: Float = 0.28f,
    val keepScreenOn: Boolean = true,
    val selectedCameraId: String? = null,
    val dualCameraEnabled: Boolean = false
)

class AppPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): RecorderSettings = RecorderSettings(
        resolution = VideoResolution.fromName(prefs.getString(KEY_RESOLUTION, null)),
        fps = prefs.getInt(KEY_FPS, 30),
        videoBitrateMbps = prefs.getInt(KEY_VIDEO_BITRATE, 12),
        videoCodec = VideoCodec.fromName(prefs.getString(KEY_VIDEO_CODEC, null)),
        stabilizationEnabled = prefs.getBoolean(KEY_STABILIZATION, true),
        orientationMode = OrientationMode.fromName(prefs.getString(KEY_ORIENTATION, null)),
        audioRoutingMode = AudioRoutingMode.fromName(prefs.getString(KEY_AUDIO_ROUTING, null)),
        rnnoiseEnabled = prefs.getBoolean(KEY_RNNOISE, true),
        highPassEnabled = prefs.getBoolean(KEY_HIGH_PASS, true),
        hardwareNsEnabled = prefs.getBoolean(KEY_HARDWARE_NS, false),
        micGainDb = prefs.getFloat(KEY_MIC_GAIN, 3f),
        audioBitrateKbps = prefs.getInt(KEY_AUDIO_BITRATE, 128),
        pipCorner = PipCorner.fromName(prefs.getString(KEY_PIP_CORNER, null)),
        pipScale = prefs.getFloat(KEY_PIP_SCALE, 0.28f),
        keepScreenOn = prefs.getBoolean(KEY_KEEP_SCREEN_ON, true),
        selectedCameraId = prefs.getString(KEY_CAMERA_ID, null),
        dualCameraEnabled = prefs.getBoolean(KEY_DUAL_CAMERA, false)
    )

    fun save(settings: RecorderSettings) {
        prefs.edit()
            .putString(KEY_RESOLUTION, settings.resolution.name)
            .putInt(KEY_FPS, settings.fps)
            .putInt(KEY_VIDEO_BITRATE, settings.videoBitrateMbps)
            .putString(KEY_VIDEO_CODEC, settings.videoCodec.name)
            .putBoolean(KEY_STABILIZATION, settings.stabilizationEnabled)
            .putString(KEY_ORIENTATION, settings.orientationMode.name)
            .putString(KEY_AUDIO_ROUTING, settings.audioRoutingMode.name)
            .putBoolean(KEY_RNNOISE, settings.rnnoiseEnabled)
            .putBoolean(KEY_HIGH_PASS, settings.highPassEnabled)
            .putBoolean(KEY_HARDWARE_NS, settings.hardwareNsEnabled)
            .putFloat(KEY_MIC_GAIN, settings.micGainDb)
            .putInt(KEY_AUDIO_BITRATE, settings.audioBitrateKbps)
            .putString(KEY_PIP_CORNER, settings.pipCorner.name)
            .putFloat(KEY_PIP_SCALE, settings.pipScale)
            .putBoolean(KEY_KEEP_SCREEN_ON, settings.keepScreenOn)
            .putString(KEY_CAMERA_ID, settings.selectedCameraId)
            .putBoolean(KEY_DUAL_CAMERA, settings.dualCameraEnabled)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "motocamcasco_prefs"
        private const val KEY_RESOLUTION = "resolution"
        private const val KEY_FPS = "fps"
        private const val KEY_VIDEO_BITRATE = "video_bitrate_mbps"
        private const val KEY_VIDEO_CODEC = "video_codec"
        private const val KEY_STABILIZATION = "stabilization"
        private const val KEY_ORIENTATION = "orientation"
        private const val KEY_AUDIO_ROUTING = "audio_routing"
        private const val KEY_RNNOISE = "rnnoise_enabled"
        private const val KEY_HIGH_PASS = "high_pass_enabled"
        private const val KEY_HARDWARE_NS = "hardware_ns_enabled"
        private const val KEY_MIC_GAIN = "mic_gain_db"
        private const val KEY_AUDIO_BITRATE = "audio_bitrate_kbps"
        private const val KEY_PIP_CORNER = "pip_corner"
        private const val KEY_PIP_SCALE = "pip_scale"
        private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
        private const val KEY_CAMERA_ID = "selected_camera_id"
        private const val KEY_DUAL_CAMERA = "dual_camera_enabled"
    }
}
