package com.example.indigoflash

import android.content.Context
import android.graphics.Canvas
import android.graphics.ImageFormat
import android.graphics.Paint
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureResult as Result
import android.os.Build
import android.util.Size
import android.view.View
import java.io.Writer
import java.util.Locale

internal data class CameraReading(
    val timestamp: Long, val exposure: Long?, val iso: Int?, val skew: Long?, val physicalId: String?,
    val boost: Int?, val whiteBalance: Int?, val tone: Int?, val noiseReduction: Int?,
    val exposureCompensationSteps: Int?,
) {
    companion object {
        fun from(timestamp: Long, frame: Result) = CameraReading(timestamp, frame.get(Result.SENSOR_EXPOSURE_TIME),
            frame.get(Result.SENSOR_SENSITIVITY), frame.get(Result.SENSOR_ROLLING_SHUTTER_SKEW),
            if (Build.VERSION.SDK_INT >= 29) frame.get(Result.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) else null,
            frame.get(Result.CONTROL_POST_RAW_SENSITIVITY_BOOST), frame.get(Result.CONTROL_AWB_MODE),
            frame.get(Result.TONEMAP_MODE), frame.get(Result.NOISE_REDUCTION_MODE),
            frame.get(Result.CONTROL_AE_EXPOSURE_COMPENSATION))
    }
}

internal data class CameraCaptureInfo(
    val id: String, val size: Size, val processing: Set<CameraProcessing>, val requestedExposure: Long?,
    val reading: CameraReading?, val fps: Double?, val images: Int, val matchedFrames: Int,
    val opened: Long?, val sessionReady: Long?, val firstImage: Long?,
    val requestedEv: Double? = null, val reportedEv: Double? = null,
)

internal class OpticalCaptureDetails(val camera: CameraCaptureInfo, val samples: OpticalSamples?) {
    val graph = samples?.takeIf { it.size > 1 }?.let { TraceGraph(it) }

    fun writeCsv(reply: OpticalReply, out: Writer) {
        fun property(key: String, value: Any?) {
            val escaped = value?.toString().orEmpty().replace("\"", "\"\"").replace('\n', ' ').replace('\r', ' ')
            out.appendLine("# $key,\"$escaped\"")
        }
        val outcome = reply.capture.decode
        val actual = camera.reading
        property("camera_id", camera.id)
        property("physical_id", actual?.physicalId)
        property("resolution_yuv", camera.size)
        property("command", reply.expected.command.name)
        property("expected_reply_id", reply.expected.command.replyId)
        property("address", reply.expected.address)
        property("bytes_requested", reply.expected.count)
        property("bit_ns", reply.bitNanos)
        property("requested_exposure_ns", camera.requestedExposure)
        property("measured_exposure_ns", actual?.exposure)
        property("requested_exposure_compensation_ev", camera.requestedEv)
        property("reported_exposure_compensation_ev", camera.reportedEv)
        property("iso", actual?.iso)
        property("rolling_shutter_skew_ns", actual?.skew)
        property("measured_fps", camera.fps)
        property("images", camera.images)
        property("matched_frames", camera.matchedFrames)
        property("camera_opened_ns", camera.opened)
        property("camera_session_ready_ns", camera.sessionReady)
        property("first_image_ns", camera.firstImage)
        property("first_sensor_exposure_ns", reply.capture.firstExposureDelay)
        property("requested_processing", camera.processing.joinToString("|"))
        property("post_raw_boost_pct", actual?.boost)
        property("awb_mode", actual?.whiteBalance)
        property("tonemap_mode", actual?.tone)
        property("noise_reduction_mode", actual?.noiseReduction)
        property("header_hex", outcome?.header?.hex)
        property("tail_hex", outcome?.tail?.hex)
        property("center_vote_hex", outcome?.centerVote?.hex)
        property("phase_vote_hex", outcome?.phaseVote?.hex)
        property("recovery_tried", outcome?.recoveryTried)
        property("decoder_conflict", outcome?.conflict)
        property("verified", reply.valid)
        property("error", reply.error)
        out.appendLine("sensor_timestamp_ns,time_from_first_ns,luma_y")
        val rows = samples ?: return
        if (rows.size == 0) return
        val first = rows.time(0)
        for (i in 0 until rows.size) {
            val time = rows.time(i)
            out.appendLine("$time,${time - first},${rows.light(i)}")
        }
    }
}

internal class TraceGraph(samples: OpticalSamples) {
    val low = FloatArray(512) { Float.NaN }
    val high = FloatArray(low.size) { Float.NaN }
    val span = (samples.time(samples.size - 1) - samples.time(0)).coerceAtLeast(1)

    init {
        val origin = samples.time(0)
        for (index in 0 until samples.size) {
            val bin = ((samples.time(index) - origin).toDouble() * low.lastIndex / span).toInt()
            val value = samples.light(index).toFloat()
            low[bin] = if (low[bin].isNaN()) value else minOf(low[bin], value)
            high[bin] = if (high[bin].isNaN()) value else maxOf(high[bin], value)
        }
    }
}

internal class TraceGraphView(context: Context, private val graph: TraceGraph) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private val foreground = context.getColor(R.color.ink)
    private val grid = context.getColor(R.color.border)
    private val line = context.getColor(R.color.accent)

    init { contentDescription = context.getString(R.string.details_graph) }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = 29 * density
        val right = width - 8 * density
        val top = 12 * density
        val bottom = height - 23 * density
        if (right <= left || bottom <= top) return
        paint.color = grid
        paint.strokeWidth = density
        for (tick in 0..4) {
            val y = top + (bottom - top) * tick / 4
            canvas.drawLine(left, y, right, y, paint)
        }
        paint.color = foreground
        paint.textSize = 11 * density
        paint.textAlign = Paint.Align.RIGHT
        canvas.drawText("255", left - 4 * density, top + 4 * density, paint)
        canvas.drawText("0", left - 4 * density, bottom, paint)
        canvas.drawText(context.getString(R.string.details_seconds, graph.span / 1e9), right, height - 4 * density, paint)
        paint.textAlign = Paint.Align.LEFT
        canvas.drawText("0", left, height - 4 * density, paint)
        paint.color = line
        var previous = Float.NaN
        var previousX = left
        for (i in graph.low.indices) {
            val low = graph.low[i]
            if (low.isNaN()) {
                previous = Float.NaN
                continue
            }
            val x = left + (right - left) * i / graph.low.lastIndex
            val y1 = bottom - (bottom - top) * low / 255
            val y2 = bottom - (bottom - top) * graph.high[i] / 255
            canvas.drawLine(x, y1, x, y2.coerceAtMost(y1 - density), paint)
            val middle = (y1 + y2) / 2
            if (!previous.isNaN()) canvas.drawLine(previousX, previous, x, middle, paint)
            previous = middle
            previousX = x
        }
    }
}

internal class DetailedOpticalReport(private val context: Context) {
    fun describe(reply: OpticalReply): String = buildString {
        val camera = reply.details?.camera
        val actual = camera?.reading
        val a = reply.capture.decode
        appendLine(s(R.string.details_command, reply.expected.command.name, TimingValue.format(reply.bitNanos)))
        appendLine(s(R.string.details_result, a?.answer?.hex ?: "—",
            s(if (reply.valid) R.string.details_confirmed else R.string.details_unconfirmed)))
        if (a != null) {
            appendLine(when {
                a.conflict -> s(R.string.details_conflict)
                a.answer?.syncInferred == true -> s(R.string.details_inferred)
                else -> ""
            })
            appendLine(decoder(R.string.details_decoder_header, a.header, a.headerAmbiguous))
            appendLine(decoder(R.string.details_decoder_tail, a.tail, a.tailAmbiguous))
            appendLine(decoder(R.string.details_decoder_center, a.centerVote, a.centerAmbiguous, a.recoveryTried))
            appendLine(decoder(R.string.details_decoder_phase, a.phaseVote, a.phaseAmbiguous, a.recoveryTried))
            appendLine(s(R.string.details_signal, a.contrast, a.transitions))
        } else appendLine(s(R.string.details_not_run))
        if (camera != null) {
            appendLine()
            appendLine(s(R.string.details_camera_used, camera.id, actual?.physicalId ?: "—", camera.size))
            appendLine(s(R.string.details_exposure, ms(camera.requestedExposure), ms(actual?.exposure),
                actual?.iso ?: "—", ms(actual?.skew)))
            camera.requestedEv?.let { ev ->
                appendLine(s(R.string.details_ev, s(R.string.camera_ev_value, ev),
                    camera.reportedEv?.let { s(R.string.camera_ev_value, it) } ?: "—"))
            }
            appendLine(s(R.string.details_frames, camera.images, camera.matchedFrames,
                camera.fps?.let { "%.1f".format(Locale.ROOT, it) } ?: "—", reply.details.samples?.size ?: 0))
            appendLine(s(R.string.details_delays, ms(camera.opened), ms(camera.sessionReady),
                ms(camera.firstImage), ms(reply.capture.firstExposureDelay)))
            appendLine(s(R.string.details_processing_requested,
                camera.processing.joinToString { s(it.label) }.ifEmpty { "—" }))
            appendLine(s(R.string.details_processing_values, actual?.boost ?: "—",
                actual?.whiteBalance ?: "—", actual?.tone ?: "—", actual?.noiseReduction ?: "—"))
        }
        reply.error?.let { appendLine(it) }
    }.trimEnd()

    fun cameras(): String = buildString {
        appendLine("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT}")
        appendLine(s(R.string.details_camera_capabilities))
        val manager = context.getSystemService(CameraManager::class.java)
        val ids = runCatching { manager?.cameraIdList }.getOrNull().orEmpty()
        if (ids.isEmpty()) appendLine(s(R.string.flash_camera_unavailable))
        for (id in ids) {
            appendLine()
            try {
                val c = checkNotNull(manager).getCameraCharacteristics(id)
                val direction = when (c.get(C.LENS_FACING)) {
                    C.LENS_FACING_BACK -> R.string.receiver_camera_rear
                    C.LENS_FACING_FRONT -> R.string.receiver_camera_front
                    C.LENS_FACING_EXTERNAL -> R.string.receiver_camera_external
                    else -> R.string.receiver_camera_id
                }
                val level = when (c.get(C.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                    C.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                    C.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                    C.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                    C.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                    C.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
                    else -> "—"
                }
                appendLine("${s(direction, id)} · $level")
                val physical = if (Build.VERSION.SDK_INT >= 28) c.physicalCameraIds.joinToString() else ""
                appendLine(s(R.string.details_camera_specs, s(if (c.get(C.FLASH_INFO_AVAILABLE) == true) R.string.info_yes
                    else R.string.info_no), physical.ifEmpty { "—" },
                    if (c.get(C.SENSOR_INFO_TIMESTAMP_SOURCE) == C.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) "REALTIME" else "UNKNOWN"))
                val exposed = c.get(C.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                appendLine(s(R.string.details_camera_ranges, "${ms(exposed?.lower)}–${ms(exposed?.upper)}",
                    c.get(C.SENSOR_INFO_SENSITIVITY_RANGE) ?: "—",
                    c.get(C.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.joinToString() ?: "—"))
                val map = c.get(C.SCALER_STREAM_CONFIGURATION_MAP)
                val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
                if (sizes.isNotEmpty()) appendLine("YUV: " + sizes.joinToString { size ->
                    val period = runCatching { map?.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size) }
                        .getOrNull()?.takeIf { it > 0 }
                    if (period == null) size.toString() else "${size} @ ${"%.1f".format(Locale.ROOT, 1e9 / period)} fps"
                })
            } catch (_: CameraAccessException) {
                appendLine(s(R.string.flash_camera_unavailable))
            } catch (_: IllegalArgumentException) {
                appendLine(s(R.string.flash_camera_unavailable))
            } catch (_: SecurityException) {
                appendLine(s(R.string.flash_camera_unavailable))
            }
        }
    }.trimEnd()

    private fun decoder(label: Int, a: OpticalSignal.Analysis?, ambiguous: Boolean, ran: Boolean = true): String {
        val result = when {
            !ran -> s(R.string.details_not_run)
            ambiguous -> s(R.string.details_conflict)
            a != null -> a.hex
            else -> s(R.string.frame_no_reply)
        }
        return "${s(label)} · $result"
    }

    private fun ms(value: Long?) = value?.let { "%.2f".format(Locale.ROOT, it / 1e6) } ?: "—"
    private fun s(id: Int, vararg args: Any) = context.getString(id, *args)
}
