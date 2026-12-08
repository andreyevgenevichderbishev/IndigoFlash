package com.example.indigoflash

import android.content.Context
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CaptureRequest as Request
import android.hardware.camera2.params.TonemapCurve
import android.util.Size

internal enum class ReceiverExposure(val label: Int, val nanos: Long?) {
    SHORT(R.string.camera_exposure_short, 500_000),
    LONG(R.string.camera_exposure_long, 33_333_333),
    AUTO(R.string.camera_exposure_auto, null),
}

internal data class CameraEvRange(val steps: IntRange, val evPerStep: Double) {
    fun requestedSteps(settings: ReceiverSettings, manualExposure: Boolean): Int? =
        if (!manualExposure && settings.fixExposureCompensation) settings.exposureCompensationSteps.coerceIn(steps)
        else null

    companion object {
        fun from(camera: C): CameraEvRange? {
            val range = camera.get(C.CONTROL_AE_COMPENSATION_RANGE) ?: return null
            val step = camera.get(C.CONTROL_AE_COMPENSATION_STEP)?.toDouble() ?: return null
            if (range.lower >= range.upper || !step.isFinite() || step <= 0) return null
            return CameraEvRange(range.lower..range.upper, step)
        }
    }
}

internal enum class CameraProcessing(val label: Int) {
    BOOST(R.string.camera_boost),
    DAYLIGHT(R.string.camera_daylight),
    LINEAR(R.string.camera_linear),
    NO_NOISE_REDUCTION(R.string.camera_noise_off);

    fun supported(camera: C, manualExposure: Boolean): Boolean {
        val keys = camera.availableCaptureRequestKeys.orEmpty()
        return when (this) {
            BOOST -> manualExposure && Request.CONTROL_POST_RAW_SENSITIVITY_BOOST in keys &&
                camera.get(C.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)?.contains(100) == true
            DAYLIGHT -> Request.CONTROL_AWB_MODE in keys && camera.get(C.CONTROL_AWB_AVAILABLE_MODES)
                ?.contains(Request.CONTROL_AWB_MODE_DAYLIGHT) == true
            LINEAR -> Request.TONEMAP_MODE in keys && Request.TONEMAP_CURVE in keys &&
                camera.get(C.TONEMAP_AVAILABLE_TONE_MAP_MODES)?.contains(Request.TONEMAP_MODE_CONTRAST_CURVE) == true &&
                (camera.get(C.TONEMAP_MAX_CURVE_POINTS) ?: 0) >= 2
            NO_NOISE_REDUCTION -> Request.NOISE_REDUCTION_MODE in keys &&
                camera.get(C.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
                    ?.contains(Request.NOISE_REDUCTION_MODE_OFF) == true
        }
    }

    fun apply(builder: Request.Builder) {
        when (this) {
            BOOST -> builder.set(Request.CONTROL_POST_RAW_SENSITIVITY_BOOST, 100)
            DAYLIGHT -> builder.set(Request.CONTROL_AWB_MODE, Request.CONTROL_AWB_MODE_DAYLIGHT)
            LINEAR -> {
                val linear = floatArrayOf(0f, 0f, 1f, 1f)
                builder.set(Request.TONEMAP_MODE, Request.TONEMAP_MODE_CONTRAST_CURVE)
                builder.set(Request.TONEMAP_CURVE, TonemapCurve(linear, linear, linear))
            }
            NO_NOISE_REDUCTION -> builder.set(Request.NOISE_REDUCTION_MODE, Request.NOISE_REDUCTION_MODE_OFF)
        }
    }
}

internal data class ReceiverSettings(
    val size: Size? = null,
    val exposure: ReceiverExposure = ReceiverExposure.SHORT,
    val processing: Set<CameraProcessing> = setOf(CameraProcessing.LINEAR),
    val fixExposureCompensation: Boolean = false,
    val exposureCompensationSteps: Int = 0,
)

internal class ReceiverPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("receiver-settings", Context.MODE_PRIVATE)

    fun load(cameraId: String?): ReceiverSettings {
        val size = prefs.getString("size_$cameraId", null)
        val exposure = prefs.getString("exposure", null)
        val selected = prefs.getStringSet("processing", null)
        return ReceiverSettings(
            size?.let { runCatching { Size.parseSize(it) }.getOrNull() },
            ReceiverExposure.entries.firstOrNull { it.name == exposure } ?: ReceiverExposure.SHORT,
            if (selected == null) setOf(CameraProcessing.LINEAR)
            else CameraProcessing.entries.filterTo(mutableSetOf()) { it.name in selected },
            prefs.getBoolean("fix_ev_$cameraId", false),
            prefs.getInt("ev_steps_$cameraId", 0),
        )
    }

    fun save(cameraId: String?, settings: ReceiverSettings) {
        prefs.edit().putString("size_$cameraId", settings.size?.toString())
            .putString("exposure", settings.exposure.name)
            .putStringSet("processing", settings.processing.mapTo(mutableSetOf()) { it.name })
            .putBoolean("fix_ev_$cameraId", settings.fixExposureCompensation)
            .putInt("ev_steps_$cameraId", settings.exposureCompensationSteps)
            .apply()
    }
}
