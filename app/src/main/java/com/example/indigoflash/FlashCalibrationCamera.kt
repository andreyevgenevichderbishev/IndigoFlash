package com.example.indigoflash

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlin.math.abs
import kotlin.math.roundToLong

internal class FlashCalibrationCamera(
    private val context: Context,
    private val sentAt: Long,
    private val bitNanos: Long,
    private val expected: GekkoBootReply?,
    cameraLeadNanos: Long,
    private val callback: (Capture, Exception?) -> Unit
) {
    val windowMillis = expected?.let { FlashTiming.receiveWindowMillis(it, bitNanos, cameraLeadNanos) } ?: 1500
    data class Capture(
        val exposureDelay: Long? = null,
        val toneMap: FlashCalibration.ToneMap? = null,
        val frames: OpticalFrameBuffer? = null
    )
    private data class Profile(val width: Int, val height: Int, val crop: Rect, val stride: Int, val luma: ShortArray)
    private data class Sensor(val exposure: Long?, val skew: Long?, val crop: Rect?, val rotation: Int?)

    private val worker = HandlerThread("GekkoFlashReply").apply { start() }
    private val handler = Handler(worker.looper)
    private val manager = context.getSystemService(CameraManager::class.java)
    private lateinit var characteristics: CameraCharacteristics
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var opening = false
    private var closing = false
    private var finished = false
    private var cancelled = false
    private var failure: Exception? = null
    private var exposureDelay: Long? = null
    private var firstFrame: Long? = null
    private lateinit var standardRequest: CaptureRequest
    private var toneMap: FlashCalibration.ToneMap? = null
    private val profiles = linkedMapOf<Long, Profile>()
    private val results = linkedMapOf<Long, Sensor>()
    private val frames = OpticalFrameBuffer()
    private var usableFrame = false
    private var framesWithoutMetadata = 0
    private val receiveTimeout = Runnable { close(NoBootReply(context.getString(R.string.flash_camera_timeout))) }
    private val endOfReply = Runnable { close() }

    @SuppressLint("MissingPermission")
    fun start() {
        handler.post {
            try {
                val (id, selected) = selectCamera(manager)
                characteristics = selected
                if (expected == null && !hasComparableClock(selected)) {
                    throw FlashStateFailure(R.string.flash_camera_clock)
                }
                val size = resolution()
                reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 4)
                reader?.setOnImageAvailableListener(::onImage, handler)
                opening = true
                handler.postDelayed(receiveTimeout, 6_000L)
                manager.openCamera(id, deviceCallback, handler)
            } catch (error: Exception) {
                opening = false
                close(cameraError(error))
            }
        }
    }

    fun cancel() {
        handler.post {
            cancelled = true
            close()
        }
    }

    private fun cameraError(error: Exception): Exception = if (error is LocalizedFailure) error else
        NoBootReply(error.localizedMessage ?: context.getString(R.string.flash_camera_unavailable))

    private fun resolution(): Size {
        val streams = checkNotNull(characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP))
        return streams.getOutputSizes(ImageFormat.YUV_420_888)
            .filter { it.width <= 1920 && it.height <= 1440 }
            .sortedWith(compareBy<Size> { streams.getOutputMinFrameDuration(ImageFormat.YUV_420_888, it) > 34_000_000 }
                .thenBy { kotlin.math.abs(3 * it.width - 4 * it.height) }
                .thenBy { kotlin.math.abs(it.height - 1080) }
                .thenBy { kotlin.math.abs(it.width - 1440) })
            .firstOrNull() ?: error(context.getString(R.string.flash_camera_unavailable))
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            opening = false
            device = camera
            if (closing) {
                camera.close()
                return
            }
            try {
                configure(camera, checkNotNull(reader).surface)
            } catch (error: Exception) {
                close(cameraError(error))
            }
        }

        override fun onDisconnected(camera: CameraDevice) = cameraFailed(camera)
        override fun onError(camera: CameraDevice, error: Int) = cameraFailed(camera)
        override fun onClosed(camera: CameraDevice) = complete()
    }

    private fun cameraFailed(camera: CameraDevice) {
        opening = false
        device = camera
        if (closing) camera.close() else close(FlashStateFailure(R.string.flash_camera_unavailable))
    }

    @Suppress("DEPRECATION")
    private fun configure(camera: CameraDevice, surface: Surface) {
        val fps = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
            .filter { it.contains(30) }.minByOrNull { it.upper - it.lower }
        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(surface)
            set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            if (fps != null) set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
            if (Build.VERSION.SDK_INT >= 31 &&
                characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES)
                    ?.contains(CaptureRequest.SCALER_ROTATE_AND_CROP_NONE) == true) {
                set(CaptureRequest.SCALER_ROTATE_AND_CROP, CaptureRequest.SCALER_ROTATE_AND_CROP_NONE)
            }
            manualExposure(characteristics)?.let { (exposures, iso) ->
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_FRAME_DURATION, 33_333_333L)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposures.clamp(500_000L))
                set(CaptureRequest.SENSOR_SENSITIVITY, iso.clamp(400))
            }
        }
        standardRequest = builder.build()
        val linearRequest = try {
            val keys = characteristics.availableCaptureRequestKeys.orEmpty()
            val modes = characteristics.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
            val maxPoints = characteristics.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0
            if (CaptureRequest.TONEMAP_MODE in keys && CaptureRequest.TONEMAP_CURVE in keys &&
                modes?.contains(CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE) == true && maxPoints >= 2) {
                val points = floatArrayOf(0f, 0f, 1f, 1f)
                builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                builder.set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(points, points, points))
                builder.setTag(FlashCalibration.ToneMap.LINEAR)
                builder.build()
            } else {
                toneMap = FlashCalibration.ToneMap.UNAVAILABLE
                null
            }
        } catch (_: Exception) {
            toneMap = FlashCalibration.ToneMap.FALLBACK
            null
        }
        val state = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(value: CameraCaptureSession) {
                if (closing) {
                    value.close()
                    return
                }
                session = value
                if (linearRequest != null) {
                    try {
                        value.setRepeatingRequest(linearRequest, captureCallback, handler)
                        toneMap = FlashCalibration.ToneMap.UNCONFIRMED
                        return
                    } catch (_: Exception) {
                        toneMap = FlashCalibration.ToneMap.FALLBACK
                    }
                }
                startStandardCapture(value)
            }

            override fun onConfigureFailed(value: CameraCaptureSession) {
                value.close()
                close(FlashStateFailure(R.string.flash_camera_unavailable))
            }
        }
        if (Build.VERSION.SDK_INT >= 28) {
            val configuration = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(surface)), { handler.post(it) }, state
            )
            if (fps != null && characteristics.availableSessionKeys?.contains(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE) == true) {
                val parameters = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
                }
                configuration.setSessionParameters(parameters.build())
            }
            camera.createCaptureSession(configuration)
        } else camera.createCaptureSession(listOf(surface), state, handler)
    }

    private fun startStandardCapture(session: CameraCaptureSession) {
        try {
            session.setRepeatingRequest(standardRequest, captureCallback, handler)
        } catch (error: Exception) {
            close(cameraError(error))
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureFailed(
            session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure
        ) {
            if (closing || firstFrame != null || request.tag != FlashCalibration.ToneMap.LINEAR ||
                toneMap == FlashCalibration.ToneMap.FALLBACK || failure.wasImageCaptured()) return
            toneMap = FlashCalibration.ToneMap.FALLBACK
            exposureDelay = null
            profiles.clear()
            results.clear()
            startStandardCapture(session)
        }

        override fun onCaptureCompleted(
            session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
        ) {
            if (closing) return
            if (request.tag == FlashCalibration.ToneMap.LINEAR) {
                if (toneMap == FlashCalibration.ToneMap.FALLBACK) return
                if (toneMap == FlashCalibration.ToneMap.UNCONFIRMED && isLinearToneMap(result)) {
                    toneMap = FlashCalibration.ToneMap.LINEAR
                }
            }
            val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP)
            if (timestamp == null) {
                if (expected != null) missingMetadata()
                return
            }
            val metadata = Sensor(
                result.get(CaptureResult.SENSOR_EXPOSURE_TIME), result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
                result.get(CaptureResult.SCALER_CROP_REGION),
                if (Build.VERSION.SDK_INT >= 31) result.get(CaptureResult.SCALER_ROTATE_AND_CROP) else null
            )
            if (exposureDelay == null && hasComparableClock(characteristics)) {
                exposureDelay = (timestamp - sentAt).takeIf { it > 0 }
            }
            if (expected == null) {
                if (exposureDelay != null) close()
                return
            }
            val image = profiles.remove(timestamp)
            if (image != null) match(timestamp, image, metadata) else {
                results[timestamp] = metadata
                if (results.size > 12) results.remove(results.keys.first())
            }
        }
    }

    private fun isLinearToneMap(result: TotalCaptureResult): Boolean {
        if (result.get(CaptureResult.TONEMAP_MODE) != CaptureResult.TONEMAP_MODE_CONTRAST_CURVE) return false
        val curve = result.get(CaptureResult.TONEMAP_CURVE) ?: return false
        return (TonemapCurve.CHANNEL_RED..TonemapCurve.CHANNEL_BLUE).all { channel ->
            val count = curve.getPointCount(channel)
            count >= 2 && (0 until count).all { index ->
                val point = curve.getPoint(channel, index)
                abs(point.x - point.y) <= 1f / 255
            }
        }
    }

    private fun onImage(source: ImageReader) {
        if (closing) return
        try {
            source.acquireNextImage()?.use { image ->
                if (firstFrame == null) {
                    val delay = SystemClock.elapsedRealtimeNanos() - sentAt
                    firstFrame = delay
                    handler.removeCallbacks(receiveTimeout)
                    handler.postDelayed(endOfReply, (windowMillis - delay / 1_000_000).coerceAtLeast(550))
                }
                if (expected == null) return
                val profile = profile(image)
                val sensor = results.remove(image.timestamp)
                if (sensor != null) match(image.timestamp, profile, sensor) else {
                    profiles[image.timestamp] = profile
                    if (profiles.size > 12) profiles.remove(profiles.keys.first())
                }
            }
        } catch (error: Exception) {
            close(cameraError(error))
        }
    }

    private fun profile(image: Image): Profile {
        val crop = image.cropRect
        val plane = image.planes[0]
        val buffer = plane.buffer
        val stride = (crop.height() / 240).coerceAtLeast(1)
        val half = (crop.width() / 2).coerceAtLeast(1)
        val left = crop.left + (crop.width() - half) / 2
        val horizontalStep = ((half + 79) / 80).coerceAtLeast(1)
        val brightness = ShortArray((crop.height() - 1) / stride + 1) { index ->
            val offset = buffer.position() + (crop.top + index * stride) * plane.rowStride
            var sum = 0
            var count = 0
            for (x in left until left + half step horizontalStep) {
                sum += buffer.get(offset + x * plane.pixelStride).toInt() and 255
                count++
            }
            ((sum * OpticalFrameBuffer.LUMA_SCALE + count / 2) / count).toShort()
        }
        return Profile(image.width, image.height, crop, stride, brightness)
    }

    private fun match(timestamp: Long, profile: Profile, sensor: Sensor) {
        val active = checkNotNull(characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE))
        val crop = sensor.crop ?: active
        val exposure = sensor.exposure
        val skew = sensor.skew
        val unrotated = sensor.rotation == null || sensor.rotation == CaptureResult.SCALER_ROTATE_AND_CROP_NONE
        if (exposure == null || exposure <= 0 || skew == null || skew <= 0 || !unrotated) {
            missingMetadata()
            return
        }
        usableFrame = true
        val viewport = minOf(crop.height().toDouble(), crop.width().toDouble() * profile.height / profile.width)
        val line = viewport / profile.height
        val sensorStep = skew.toDouble() / active.height()
        val origin = crop.top - active.top + (crop.height() - viewport) / 2 + (profile.crop.top + .5) * line
        val first = timestamp + (origin * sensorStep).roundToLong()
        if (!frames.add(first + exposure / 2, line * sensorStep * profile.stride, profile.luma)) {
            close(OpticalFrameBuffer.CaptureLimitExceeded())
        }
    }

    private fun missingMetadata() {
        if (!usableFrame && ++framesWithoutMetadata >= 12) close(FlashStateFailure(R.string.flash_camera_sensor_metadata))
    }

    private fun close(error: Exception? = null) {
        if (closing) return
        closing = true
        failure = error
        handler.removeCallbacks(receiveTimeout)
        handler.removeCallbacks(endOfReply)
        session?.close()
        reader?.close()
        val camera = device
        if (camera != null) camera.close()
        else if (!opening) complete()
    }

    private fun complete() {
        if (finished) return
        finished = true
        worker.quitSafely()
        val error = failure ?: when {
            cancelled || firstFrame == null -> null
            expected == null && exposureDelay == null -> FlashStateFailure(R.string.flash_camera_clock)
            expected != null && !usableFrame -> FlashStateFailure(R.string.flash_camera_sensor_metadata)
            else -> null
        }
        if (cancelled || error != null || expected == null) {
            frames.clear()
            callback(Capture(exposureDelay, toneMap), error)
            return
        }
        callback(Capture(exposureDelay, toneMap, frames), null)
    }

    companion object {
        fun supportsManualReception(manager: CameraManager): Boolean = runCatching {
            manualExposure(selectCamera(manager).second) != null
        }.getOrDefault(false)

        private fun manualExposure(camera: CameraCharacteristics): Pair<Range<Long>, Range<Int>>? {
            if (camera.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                    ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) != true) return null
            val exposures = camera.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return null
            val iso = camera.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return null
            return exposures to iso
        }

        private fun selectCamera(manager: CameraManager): Pair<String, CameraCharacteristics> {
            val backCameras = manager.cameraIdList.map { it to manager.getCameraCharacteristics(it) }.filter { (_, camera) ->
                camera.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                    camera.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        ?.getOutputSizes(ImageFormat.YUV_420_888)?.isNotEmpty() == true
            }
            if (backCameras.isEmpty()) throw FlashStateFailure(R.string.flash_camera_unavailable)
            return backCameras.filter { (_, camera) ->
                camera.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) != null
            }.maxByOrNull { (_, camera) ->
                val available = camera.availableCaptureResultKeys.orEmpty()
                val reportsRows = CaptureResult.SENSOR_EXPOSURE_TIME in available &&
                    CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW in available
                // A camera may deliver optional fields even if it omits them from its advertised keys.
                (if (camera.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) 2 else 0) +
                    (if (reportsRows) 4 else 0) +
                    (if (hasComparableClock(camera)) 1 else 0)
            } ?: throw FlashStateFailure(R.string.flash_camera_sensor_metadata)
        }

        private fun hasComparableClock(camera: CameraCharacteristics): Boolean =
            camera.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
    }
}
