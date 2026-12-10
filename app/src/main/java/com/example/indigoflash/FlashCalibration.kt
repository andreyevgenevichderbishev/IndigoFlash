package com.example.indigoflash

import kotlin.math.roundToLong

internal object FlashCalibration {
    const val sampleCount = 5
    val supportedDuration = 1_000_000L..200_000_000L
    enum class ToneMap { LINEAR, UNCONFIRMED, UNAVAILABLE, FALLBACK }

    data class Attempt(
        val bytes: List<Int>,
        val firstExposureDelay: Long?,
        val decode: RollingShutterReplyDecoder.Outcome? = null,
        val toneMap: ToneMap? = null,
    )

    fun averageNanos(values: List<Long?>): Long? {
        val measured = values.filterNotNull()
        return if (measured.isEmpty()) null else measured.sum() / measured.size
    }

    fun tunedSettings(original: TransmissionSettings, firstExposureDelay: Long): TransmissionSettings {
        val duration = suggestedDuration(firstExposureDelay)
        require(duration in supportedDuration) { "Calculated bit duration is outside 1–200 ms" }
        return original.copy(duration = duration)
    }

    // Autotune Test places the first exposure near the second UART byte.
    private fun suggestedDuration(firstExposureDelay: Long): Long {
        require(firstExposureDelay > 0)
        return (firstExposureDelay / 10_000_000.0).roundToLong().coerceAtLeast(1) * 1_000_000
    }

    fun pulses(
        command: String, settings: TransmissionSettings, startCameraEarly: Boolean = false,
    ): List<AbsoluteTransmitter.Pulse> {
        val signal = if (startCameraEarly) command.removeSuffix(LegacyProtocol.stopBits) else command
        val bits = AbsoluteTransmitter.prepareNanos(signal, settings.offNanos, settings.onNanos)
        return buildList {
            for (bit in bits) {
                val previous = lastOrNull()
                if (previous?.enabled == bit.enabled) {
                    set(lastIndex, previous.copy(durationNanos = previous.durationNanos + bit.durationNanos))
                } else add(bit)
            }
        }
    }
}
