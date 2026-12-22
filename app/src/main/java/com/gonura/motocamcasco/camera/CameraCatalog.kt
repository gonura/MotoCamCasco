package com.gonura.motocamcasco.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.util.Range
import android.util.Size
import com.gonura.motocamcasco.data.VideoResolution
import kotlin.math.atan

data class CameraLensOption(
    val id: String,
    val cameraId: String,
    val physicalCameraId: String? = null,
    val label: String,
    val shortLabel: String,
    val isFront: Boolean,
    val sensorOrientation: Int,
    val fovDegrees: Float,
    val defaultZoomRatio: Float,
    val minZoomRatio: Float,
    val maxZoomRatio: Float,
    val hasFlash: Boolean,
    val supportsStabilization: Boolean,
    val supportedResolutions: List<VideoResolution>,
    val supports60Fps: Boolean,
    val maxSize: Size
)

data class ConcurrentCameraPair(
    val rearLens: CameraLensOption,
    val frontLens: CameraLensOption
)

class CameraCatalog(context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    fun discoverLenses(): List<CameraLensOption> {
        val result = mutableListOf<CameraLensOption>()
        val listedIds = try {
            cameraManager.cameraIdList.toList()
        } catch (_: Exception) {
            emptyList()
        }

        // Además de los IDs públicos, sondea IDs auxiliares habituales (ej. ultra-wide en Xiaomi/Redmi)
        val probeIds = linkedSetOf<String>().apply {
            addAll(listedIds)
            addAll(listOf("2", "3", "4", "20", "21", "22"))
        }

        val rawBackLenses = mutableListOf<CameraLensOption>()
        val rawFrontLenses = mutableListOf<CameraLensOption>()

        for (camId in probeIds) {
            val chars = try {
                cameraManager.getCameraCharacteristics(camId)
            } catch (_: Exception) {
                continue
            }

            inspectCameraOption(camId, physicalId = null, chars = chars)?.let { opt ->
                if (opt.isFront) rawFrontLenses.add(opt) else rawBackLenses.add(opt)
            }

            // Revisa subcámaras físicas dentro de cámaras lógicas multi-lente (API 28+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val physIds = try { chars.physicalCameraIds } catch (_: Exception) { emptySet() }
                for (physId in physIds) {
                    if (physId == camId) continue
                    val pChars = try {
                        cameraManager.getCameraCharacteristics(physId)
                    } catch (_: Exception) {
                        continue
                    }
                    inspectCameraOption(camId, physicalId = physId, chars = pChars)?.let { opt ->
                        if (!opt.isFront) rawBackLenses.add(opt)
                    }
                }
            }
        }

        // Agrupa lentes traseros por categoría (Ultra-Wide, Principal, Tele) eligiendo el mejor sensor de cada uno
        val bestUltraWide = rawBackLenses
            .filter { it.shortLabel == "0.6x" }
            .maxByOrNull { it.maxSize.width.toLong() * it.maxSize.height.toLong() }

        val bestMain = rawBackLenses
            .filter { it.shortLabel == "1x" }
            .maxByOrNull { it.maxSize.width.toLong() * it.maxSize.height.toLong() }
            ?: rawBackLenses.firstOrNull()

        val bestTele = rawBackLenses
            .filter { it.shortLabel == "2x" }
            .maxByOrNull { it.maxSize.width.toLong() * it.maxSize.height.toLong() }

        if (bestUltraWide != null) {
            result.add(bestUltraWide)
        } else if (bestMain != null && bestMain.minZoomRatio <= 0.90f) {
            // Lente ultra-wide expuesto mediante cámara lógica multi-lente (zoom < 1.0x)
            val zoomText = String.format("%.1fx", bestMain.minZoomRatio).replace(",", ".")
            result.add(
                bestMain.copy(
                    id = "${bestMain.cameraId}_ultrawide",
                    label = "Ultra Gran Angular ($zoomText)",
                    shortLabel = zoomText,
                    defaultZoomRatio = bestMain.minZoomRatio
                )
            )
        }

        if (bestMain != null) {
            result.add(bestMain)
        }

        if (bestTele != null) {
            result.add(bestTele)
        }

        val bestFront = rawFrontLenses
            .maxByOrNull { it.maxSize.width.toLong() * it.maxSize.height.toLong() }
        if (bestFront != null) {
            result.add(bestFront)
        }

        return result
    }

    fun findConcurrentDualPair(lenses: List<CameraLensOption>): ConcurrentCameraPair? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val concurrentSets = try {
            cameraManager.concurrentCameraIds
        } catch (_: Exception) {
            return null
        }

        val rearCandidates = lenses.filter { !it.isFront }
            .sortedByDescending { it.fovDegrees } // Prefiere ultra-wide si soporta modo concurrente
        val frontCandidates = lenses.filter { it.isFront }

        for (rear in rearCandidates) {
            for (front in frontCandidates) {
                val supported = concurrentSets.any { set ->
                    set.contains(rear.cameraId) && set.contains(front.cameraId)
                }
                if (supported) {
                    return ConcurrentCameraPair(rearLens = rear, frontLens = front)
                }
            }
        }
        return null
    }

    fun chooseCaptureSize(cameraId: String, targetWidth: Int, targetHeight: Int): Size {
        val fallback = Size(targetWidth, targetHeight)
        val chars = try {
            cameraManager.getCameraCharacteristics(cameraId)
        } catch (_: Exception) {
            return fallback
        }
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return fallback
        val sizes = map.getOutputSizes(SurfaceTexture::class.java) ?: return fallback

        val longSide = maxOf(targetWidth, targetHeight)
        val shortSide = minOf(targetWidth, targetHeight)
        val targetAspect = longSide.toFloat() / shortSide.toFloat()

        // Busca el tamaño más cercano >= objetivo con relación de aspecto similar
        val exactOrLarger = sizes.filter { it.width >= longSide && it.height >= shortSide }
        if (exactOrLarger.isNotEmpty()) {
            return exactOrLarger.minWith(
                compareBy<Size> { kotlin.math.abs((it.width.toFloat() / it.height.toFloat()) - targetAspect) }
                    .thenBy { it.width.toLong() * it.height.toLong() }
            )
        }

        return sizes.maxByOrNull { it.width.toLong() * it.height.toLong() } ?: fallback
    }

    private fun getZoomRatioRange(chars: CameraCharacteristics): Range<Float> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null) return range
        }
        val maxDigital = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f
        return Range(1.0f, maxDigital.coerceAtLeast(1.0f))
    }

    private fun inspectCameraOption(
        openCameraId: String,
        physicalId: String?,
        chars: CameraCharacteristics
    ): CameraLensOption? {
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return null
        if (!caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) {
            return null
        }

        val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: return null
        if (facing != CameraCharacteristics.LENS_FACING_BACK &&
            facing != CameraCharacteristics.LENS_FACING_FRONT
        ) {
            return null
        }

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val outputSizes = map.getOutputSizes(SurfaceTexture::class.java) ?: return null
        val maxSize = outputSizes.maxByOrNull { it.width.toLong() * it.height.toLong() } ?: return null

        // Descarta sensores auxiliares de baja resolución (macro 2MP, profundidad)
        if (maxSize.width < 1280 || maxSize.height < 720) {
            return null
        }

        val supportedRes = VideoResolution.entries.filter { res ->
            outputSizes.any { it.width >= res.width && it.height >= res.height }
        }.ifEmpty { listOf(VideoResolution.HD_720P) }

        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: emptyArray()
        val supports60 = fpsRanges.any { it.upper >= 60 }

        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

        val videoStabModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        val supportsStab = (videoStabModes?.any { it != CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF } == true) ||
            (oisModes?.any { it != CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF } == true)

        val zoomRange = getZoomRatioRange(chars)
        val fov = computeHorizontalFov(chars)

        val isFront = facing == CameraCharacteristics.LENS_FACING_FRONT
        val (label, shortLabel) = when {
            isFront -> "Cámara Frontal" to "Frontal"
            fov >= 84f -> "Ultra Gran Angular" to "0.6x"
            fov < 48f -> "Teleobjetivo" to "2x"
            else -> "Trasera Principal" to "1x"
        }

        val uniqueId = if (physicalId != null) "${openCameraId}_phys_$physicalId" else openCameraId
        return CameraLensOption(
            id = uniqueId,
            cameraId = openCameraId,
            physicalCameraId = physicalId,
            label = label,
            shortLabel = shortLabel,
            isFront = isFront,
            sensorOrientation = sensorOrientation,
            fovDegrees = fov,
            defaultZoomRatio = 1.0f.coerceIn(zoomRange.lower, zoomRange.upper),
            minZoomRatio = zoomRange.lower,
            maxZoomRatio = zoomRange.upper,
            hasFlash = hasFlash,
            supportsStabilization = supportsStab,
            supportedResolutions = supportedRes,
            supports60Fps = supports60,
            maxSize = maxSize
        )
    }

    private fun computeHorizontalFov(chars: CameraCharacteristics): Float {
        val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        if (focalLengths == null || focalLengths.isEmpty() || sensorSize == null || focalLengths[0] <= 0f) {
            return 65f
        }
        val sensorW = maxOf(sensorSize.width, sensorSize.height)
        val fovRad = 2.0 * atan((sensorW / (2.0 * focalLengths[0])))
        return Math.toDegrees(fovRad).toFloat()
    }
}
