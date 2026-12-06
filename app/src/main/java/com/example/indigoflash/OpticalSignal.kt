package com.example.indigoflash

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Optical reply with a command-specific first byte, additive checksum and UART 8N2 framing. */
internal object OpticalSignal {
    enum class Detection { GLOBAL_THRESHOLD, LOCAL_STEPS, LOWER_THRESHOLD }

    data class Analysis(
        val bitNanos: Double, val intervalsNanos: Double, val transitions: Int,
        val bytes: List<Int> = emptyList(), val complete: Boolean = false,
        val syncInferred: Boolean = false, val endNanos: Long? = null,
        val contrast: Double = 0.0, val gaps: Int = 0, val timingEstimated: Boolean = false,
        val expectedReplyId: Int,
        val detection: Detection = Detection.GLOBAL_THRESHOLD
    ) {
        val checksumValid get() = complete && bytes.size >= 3 && bytes.first() == expectedReplyId &&
            (bytes.sum() and 255) == 0
        val hex get() = bytes.joinToString(" ") { String.format(Locale.US, "%02X", it) }
    }

    fun analyze(samples: OpticalSamples, expectedBit: Long, expectedReplyId: Int): Analysis {
        require(expectedBit > 0)
        require(expectedReplyId in 0x80..0x87)
        val sync = "0" + LegacyProtocol.getinBin(expectedReplyId).take(7)
        val prefix = sync.trimEnd('0')
        val empty = Analysis(expectedBit.toDouble(), 0.0, 0, expectedReplyId = expectedReplyId)
        if (samples.size < 3) return empty
        val distinct = IntArray(samples.size)
        var count = 0
        for (index in 0 until samples.size) {
            if (count == 0 || samples.time(index) != samples.time(distinct[count - 1])) distinct[count++] = index
        }
        if (count < 3) return empty
        val ordered = if (count == samples.size) samples else samples.select(distinct, count)
        val intervals = DoubleArray(ordered.size - 1) { (ordered.time(it + 1) - ordered.time(it)).toDouble() }
        intervals.sort()
        val interval = intervals[intervals.size / 2]
        val range = ordered.lightRange()
        val low = range.start
        val contrast = range.endInclusive - low
        val gaps = intervals.count { it > interval * 1.8 }
        val last = ordered.size - 1

        fun decode(initial: Boolean, edges: List<Double>, detection: Detection): Analysis {
            val estimates = edges.zipWithNext { a, b -> b - a }.mapNotNull { duration ->
                val n = (duration / expectedBit).roundToInt()
                if (n in 1..8 && abs(duration / n - expectedBit) < expectedBit * .25) duration / n else null
            }.sorted()
            val estimated = estimates.size >= 4 && interval <= expectedBit * .5
            val bit = if (estimated) estimates[estimates.size / 2] else expectedBit.toDouble()
            val base = Analysis(bit, interval, edges.size, contrast = contrast, gaps = gaps, timingEstimated = estimated,
                expectedReplyId = expectedReplyId, detection = detection)
            if (contrast < 12 || interval > bit * .5 || edges.size < 3) return base

            // Missing frames must never be silently replaced by confident bits.
            fun sample(time: Double): Boolean? {
                var lo = 0
                var hi = last
                while (lo < hi) {
                    val mid = (lo + hi) / 2
                    if (ordered.time(mid) < time) lo = mid + 1 else hi = mid
                }
                val index = if (lo > 0 && abs(ordered.time(lo - 1) - time) <
                    abs(ordered.time(lo) - time)) lo - 1 else lo
                if (time < ordered.time(0) || time > ordered.time(last) ||
                    abs(ordered.time(index) - time) > bit * .4) return null
                val edgeIndex = edges.binarySearch(time)
                val precedingEdges = if (edgeIndex >= 0) edgeIndex + 1 else -edgeIndex - 1
                return if (precedingEdges % 2 == 0) initial else !initial
            }

            // Each expected ID ends in three dark bits. Its final light run anchors the
            // preceding bits of the first frame, including any prefix the camera missed.
            val lightRun = (8 - prefix.length) * bit
            candidate@ for (i in 0 until edges.lastIndex) {
                if (Thread.interrupted()) throw InterruptedException()
                val beforeLight = if (i % 2 == 0) initial else !initial
                if (!beforeLight) continue
                val fall = edges[i]
                val nextStart = edges[i + 1]
                if (abs(nextStart - fall - 3 * bit) > bit * .35) continue
                val pulseStart = if (i == 0) ordered.time(0).toDouble() else edges[i - 1]
                var inferred = i == 0 && initial
                val width = fall - pulseStart
                if (if (inferred) width < bit || width > lightRun + bit * .4 else abs(width - lightRun) > bit * .5) continue
                for (prefixIndex in prefix.indices) {
                    val sampleAt = fall - (7.5 - prefixIndex) * bit
                    if (sampleAt < ordered.time(0)) inferred = true
                    else if (sample(sampleAt) != (prefix[prefixIndex] == '0')) continue@candidate
                }
                val bytes = arrayListOf(expectedReplyId)
                var start = nextStart
                var end: Long? = null
                var complete = false
                repeat(64) {
                    if (end != null) return@repeat
                    val frame = (0..10).map { sample(start + (it + .5) * bit) }
                    if (frame.any { it == null } || frame[0] != true || frame[9] != false || frame[10] != false) {
                        end = start.toLong()
                        return@repeat
                    }
                    var value = 0
                    for (n in 0..7) if (frame[n + 1] == false) value = value or (1 shl n)
                    bytes += value
                    val boundary = start + 11 * bit
                    // Re-anchor each byte on its observed start edge: no cumulative clock drift.
                    val following = edges.indices.firstOrNull { n ->
                        val wasLight = if (n % 2 == 0) initial else !initial
                        !wasLight && abs(edges[n] - boundary) <= bit * .35
                    }?.let { edges[it] }
                    if (following != null) start = following else {
                        // Two additional idle bits after the stops establish the end of the packet.
                        complete = sample(start + 11.5 * bit) == false &&
                            sample(start + 12.5 * bit) == false &&
                            edges.none { it > start + 9.5 * bit && it <= start + 13 * bit }
                        end = (start + 13 * bit).toLong()
                    }
                }
                return base.copy(bytes = bytes, complete = complete, syncInferred = inferred,
                    endNanos = if (complete) end else null)
            }
            return base
        }

        fun decodeThreshold(risingFraction: Double, fallingFraction: Double, detection: Detection): Analysis {
            val risingThreshold = low + contrast * risingFraction
            val fallingThreshold = low + contrast * fallingFraction
            val initial = ordered.light(0) >= (risingThreshold + fallingThreshold) / 2
            val edges = ArrayList<Double>()
            var state = initial
            for (i in 1..last) {
                val next = ordered.light(i) >= (if (state) fallingThreshold else risingThreshold)
                if (next != state) edges += midpoint(ordered.time(i - 1), ordered.time(i))
                state = next
            }
            return decode(initial, edges, detection)
        }

        val primary = decodeThreshold(.65, .35, Detection.GLOBAL_THRESHOLD)
        if (primary.checksumValid || contrast < 12 || interval > expectedBit * .5) return primary

        // The local windows need several actual frames per bit.
        if (interval <= expectedBit / 4.0) {
            val steps = findLocalSteps(ordered, interval, expectedBit)
            if (steps.isNotEmpty()) {
                val local = decode(!steps.first().rising, steps.map { it.time }, Detection.LOCAL_STEPS)
                if (local.checksumValid) return local
            }
        }

        val lower = decodeThreshold(.45, .30, Detection.LOWER_THRESHOLD)
        return if (lower.checksumValid) lower else primary
    }

    private data class Step(val time: Double, val change: Double, val immediateChange: Double) {
        val rising get() = change > 0
    }

    private fun findLocalSteps(samples: OpticalSamples, interval: Double, expectedBit: Long): List<Step> {
        val noise = DoubleArray(samples.size - 1)
        var noiseCount = 0
        for (index in 1 until samples.size) {
            if (samples.time(index) - samples.time(index - 1) <= interval * 1.8) {
                noise[noiseCount++] = abs(samples.light(index) - samples.light(index - 1))
            }
        }
        noise.sort(0, noiseCount)
        val minimumStep = maxOf(5.0, noise[noiseCount / 2] * 6)
        val maxGap = minOf(interval * 2.5, expectedBit * .6)
        val steps = ArrayList<Step>()
        val lastSample = samples.size - 1
        for (index in 2 until lastSample) {
            val first = (index - 3).coerceAtLeast(0)
            val last = (index + 2).coerceAtMost(lastSample)
            if ((first until last).any { samples.time(it + 1) - samples.time(it) > maxGap }) continue
            val change = medianBrightness(samples, index, last) - medianBrightness(samples, first, index - 1)
            val immediate = samples.light(index) - samples.light(index - 1)
            if (abs(change) < minimumStep || abs(immediate) < minimumStep / 2 ||
                (change > 0) != (immediate > 0)) continue
            val step = Step(midpoint(samples.time(index - 1), samples.time(index)), change, abs(immediate))
            val previous = steps.lastOrNull()
            // Several adjacent windows can mark a single edge. Keep the strongest
            // candidate until there is evidence of a transition in the other direction.
            if (previous == null || previous.rising != step.rising) {
                steps += step
            } else if (abs(step.change) > abs(previous.change) ||
                (abs(step.change) == abs(previous.change) && step.immediateChange > previous.immediateChange)) {
                steps[steps.lastIndex] = step
            }
        }
        // Prefer the weaker pair when two short excursions share an edge.
        // Otherwise a spike near a genuine transition can erase that transition.
        val minimumDuration = expectedBit * .65
        val settled = ArrayList<Step>()
        var index = 0
        while (index < steps.size) {
            val start = steps[index]
            val end = steps.getOrNull(index + 1)
            val next = steps.getOrNull(index + 2)
            val short = end != null && end.time - start.time < minimumDuration
            val weakerFollowing = end != null && next != null && next.time - end.time < minimumDuration &&
                abs(next.change) < abs(start.change)
            if (short && !weakerFollowing) {
                index += 2
            } else {
                settled += start
                index++
            }
        }
        return settled
    }

    private fun medianBrightness(samples: OpticalSamples, first: Int, last: Int): Double {
        val a = samples.light(first)
        val c = samples.light(last)
        if (last - first == 1) return (a + c) / 2
        val b = samples.light(first + 1)
        return a + b + c - minOf(a, b, c) - maxOf(a, b, c)
    }

    private fun midpoint(left: Long, right: Long) = left.toDouble() + (right - left) / 2.0
}
