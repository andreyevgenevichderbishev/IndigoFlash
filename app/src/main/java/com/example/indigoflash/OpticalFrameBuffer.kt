package com.example.indigoflash

import kotlin.math.roundToLong

internal interface OpticalSamples {
    val size: Int
    fun time(index: Int): Long
    fun light(index: Int): Double

    fun lightRange(): ClosedFloatingPointRange<Double> {
        if (size == 0) return 0.0..0.0
        var low = light(0)
        var high = low
        for (index in 1 until size) {
            val value = light(index)
            low = minOf(low, value)
            high = maxOf(high, value)
        }
        return low..high
    }

    fun select(indices: IntArray, count: Int): OpticalSamples = object : OpticalSamples {
        override val size = count
        override fun time(index: Int) = this@OpticalSamples.time(indices[index])
        override fun light(index: Int) = this@OpticalSamples.light(indices[index])
    }
}

internal class OpticalFrameBuffer {
    private data class Frame(val first: Long, val step: Double, val luma: ShortArray)

    private val frames = ArrayList<Frame>()
    private var rowCount = 0

    fun add(first: Long, step: Double, luma: ShortArray): Boolean {
        if (rowCount + luma.size > MAX_ROWS) return false
        frames += Frame(first, step, luma)
        rowCount += luma.size
        return true
    }

    fun decode(bitNanos: Long, expected: GekkoBootReply): RollingShutterReplyDecoder.Outcome {
        return checkNotNull(read(bitNanos, expected, true).outcome)
    }

    data class Reading(val samples: OpticalSamples, val outcome: RollingShutterReplyDecoder.Outcome?)

    fun read(bitNanos: Long, expected: GekkoBootReply, decode: Boolean): Reading {
        val samples = try {
            pack(bitNanos, expected.lengths.max() == 3)
        } finally {
            clear()
        }
        val outcome = if (decode) RollingShutterReplyDecoder.analyzeCapture(samples.raw, samples.normalized(), bitNanos, expected)
            else null
        return Reading(samples.raw, outcome)
    }

    fun clear() {
        frames.clear()
        rowCount = 0
    }

    private fun pack(bitNanos: Long, useEveryRow: Boolean): PackedSamples {
        val ordered = frames.sortedBy { it.first }
        val rows = ordered.firstOrNull()?.luma?.size ?: return PackedSamples(0, LongArray(0), null)
        val references = if (ordered.all { it.luma.size == rows }) {
            OpticalRowLevels.estimate(ordered.size, rows) { frame, row ->
                ordered[frame].luma[row] / LUMA_SCALE.toDouble()
            }
        } else null
        fun stride(frame: Frame) = if (useEveryRow) 1 else
            (minOf(bitNanos / 80, 750_000L) / frame.step).toInt().coerceIn(1, frame.luma.size)

        val count = ordered.sumOf { (it.luma.lastIndex / stride(it)) + 1 }
        if (count > MAX_SAMPLES) throw CaptureLimitExceeded()
        val points = LongArray(count)
        val origin = ordered.first().first
        var index = 0
        for (frame in ordered) {
            for (row in frame.luma.indices step stride(frame)) {
                // Relative nanoseconds occupy the high bits so a primitive sort orders the samples.
                val timestamp = frame.first - origin + (frame.step * row).roundToLong()
                points[index++] = (timestamp shl TIME_SHIFT) or (row.toLong() shl LUMA_BITS) or frame.luma[row].toLong()
            }
        }
        points.sort()
        return PackedSamples(origin, points, references)
    }

    private class PackedSamples(
        private val origin: Long,
        private val points: LongArray,
        private val references: Array<OpticalRowLevels.Reference?>?
    ) {
        val raw: OpticalSamples = object : OpticalSamples {
            override val size = points.size
            override fun time(index: Int) = origin + (points[index] ushr TIME_SHIFT)
            override fun light(index: Int) = (points[index] and LUMA_MASK) / LUMA_SCALE.toDouble()
        }

        fun normalized(): OpticalSamples? {
            val levels = references ?: return null
            val indices = IntArray(points.size)
            var count = 0
            for (index in points.indices) {
                if (levels[row(index)] != null) indices[count++] = index
            }
            return object : OpticalSamples {
                override val size = count
                override fun time(index: Int) = raw.time(indices[index])
                override fun light(index: Int): Double {
                    val original = indices[index]
                    return checkNotNull(levels[row(original)]).normalize(raw.light(original))
                }
            }
        }

        private fun row(index: Int) = ((points[index] ushr LUMA_BITS) and ROW_MASK).toInt()
    }

    class CaptureLimitExceeded : IllegalStateException(), LocalizedFailure {
        override val messageId = R.string.flash_camera_capture_limit
    }

    companion object {
        const val LUMA_SCALE = 8
        // Bound the retained profiles and the decoder input independently.
        private const val MAX_ROWS = 6_000_000
        private const val MAX_SAMPLES = 1_000_000
        private const val LUMA_BITS = 11
        private const val ROW_BITS = 9
        private const val TIME_SHIFT = LUMA_BITS + ROW_BITS
        private const val LUMA_MASK = (1L shl LUMA_BITS) - 1
        private const val ROW_MASK = (1L shl ROW_BITS) - 1
    }
}
