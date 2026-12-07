package com.example.indigoflash

import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureResult
import android.util.Size
import kotlin.math.abs

internal class OpticalReceiver private constructor(
    val id: String,
    val characteristics: CameraCharacteristics,
    val size: Size,
    val sizes: List<Size>,
) {
    val facing get() = characteristics.get(CameraCharacteristics.LENS_FACING)
    val hasSensorGeometry get() = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) != null
    val hasComparableClock get() = characteristics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
        CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
    val supportsManualExposure get() = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) != null &&
        characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) != null &&
        characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true

    private fun autoPriority(): Int {
        val available = characteristics.availableCaptureResultKeys.orEmpty()
        // Some cameras return optional metadata without advertising these keys.
        val reportsRows = CaptureResult.SENSOR_EXPOSURE_TIME in available &&
            CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW in available
        return (if (reportsRows) 4 else 0) +
            (if (characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) 2 else 0) +
            (if (hasComparableClock) 1 else 0)
    }

    companion object {
        fun available(manager: CameraManager): List<OpticalReceiver> =
            manager.cameraIdList.mapNotNull { id ->
                try {
                    val camera = manager.getCameraCharacteristics(id)
                    val streams = camera.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        ?: return@mapNotNull null
                    val sizes = streams.getOutputSizes(ImageFormat.YUV_420_888).orEmpty().asSequence()
                        .filter { it.width <= 1920 && it.height <= 1440 }
                        .sortedWith(compareBy<Size> {
                            streams.getOutputMinFrameDuration(ImageFormat.YUV_420_888, it) > 34_000_000
                        }.thenBy { abs(3 * it.width - 4 * it.height) }
                            .thenBy { abs(it.height - 1080) }
                            .thenBy { abs(it.width - 1440) }).toList()
                    val size = sizes.firstOrNull() ?: return@mapNotNull null
                    OpticalReceiver(id, camera, size, sizes)
                } catch (_: IllegalArgumentException) {
                    null // The camera was disconnected after enumerating its ID.
                } catch (_: CameraAccessException) {
                    null
                }
            }

        fun select(manager: CameraManager, requestedId: String?): OpticalReceiver {
            val cameras = available(manager)
            if (requestedId != null) {
                val selected = cameras.firstOrNull { it.id == requestedId }
                    ?: throw FlashStateFailure(R.string.flash_selected_camera_unavailable)
                if (!selected.hasSensorGeometry) throw FlashStateFailure(R.string.flash_camera_sensor_metadata)
                return selected
            }
            val rear = cameras.filter { it.facing == CameraCharacteristics.LENS_FACING_BACK }
            if (rear.isEmpty()) throw FlashStateFailure(R.string.flash_camera_unavailable)
            return rear.filter { it.hasSensorGeometry }.maxByOrNull { it.autoPriority() }
                ?: throw FlashStateFailure(R.string.flash_camera_sensor_metadata)
        }
    }
}
