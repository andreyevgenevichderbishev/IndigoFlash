package com.example.indigoflash

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal object RollingShutterReplyDecoder {
    data class Outcome(
        val header: OpticalSignal.Analysis?,
        val tail: OpticalSignal.Analysis?,
        val contrast: Double,
        val transitions: Int,
        val headerAmbiguous: Boolean = false,
        val tailAmbiguous: Boolean = false,
        val unexpected: List<Int>? = null,
    ) {
        val conflict: Boolean get() = headerAmbiguous || tailAmbiguous ||
            (header != null && tail != null && header.bytes != tail.bytes)
        val answer: OpticalSignal.Analysis? get() = if (conflict) null else header ?: tail
    }

    private data class Edge(val from: Long, val to: Long, val rising: Boolean) {
        val midpoint get() = from + (to - from) / 2
    }

    private data class Packet(val bytes: List<Int>, val end: Long)

    fun analyzeCapture(
        raw: OpticalSamples, normalized: OpticalSamples?, bitNanos: Long, reply: GekkoBootReply
    ): Outcome {
        if (normalized == null) return analyze(raw, bitNanos, reply)
        val corrected = analyze(normalized, bitNanos, reply)
        val rawRange = raw.lightRange()
        val rawContrast = rawRange.endInclusive - rawRange.start
        if (corrected.conflict || (corrected.header != null && corrected.tail != null)) {
            return corrected.copy(contrast = rawContrast)
        }
        val baseline = analyze(raw, bitNanos, reply)
        val headerAmbiguous = corrected.headerAmbiguous || baseline.headerAmbiguous ||
            different(corrected.header, baseline.header)
        val tailAmbiguous = corrected.tailAmbiguous || baseline.tailAmbiguous ||
            different(corrected.tail, baseline.tail)
        return Outcome(
            (corrected.header ?: baseline.header).takeUnless { headerAmbiguous },
            (corrected.tail ?: baseline.tail).takeUnless { tailAmbiguous },
            rawContrast, if (corrected.answer != null) corrected.transitions else baseline.transitions,
            headerAmbiguous, tailAmbiguous,
            when {
                corrected.unexpected == null -> baseline.unexpected
                baseline.unexpected == null || corrected.unexpected == baseline.unexpected -> corrected.unexpected
                else -> null
            }
        )
    }

    private fun different(first: OpticalSignal.Analysis?, second: OpticalSignal.Analysis?): Boolean =
        first != null && second != null && first.bytes != second.bytes

    fun analyze(samples: OpticalSamples, bitNanos: Long, reply: GekkoBootReply): Outcome {
        val replyId = reply.command.replyId
        if (samples.size < 3) return Outcome(null, null, 0.0, 0)
        val range = samples.lightRange()
        val low = range.start
        val contrast = range.endInclusive - low
        if (contrast < 12.0) return Outcome(null, null, contrast, 0)

        val headerMatches = linkedMapOf<List<Int>, OpticalSignal.Analysis>()
        val tailMatches = linkedMapOf<List<Int>, OpticalSignal.Analysis>()
        val unexpected = mutableSetOf<List<Int>>()
        var transitions = 0
        for (fraction in listOf(.50, .35, .15)) {
            if (Thread.interrupted()) throw InterruptedException()
            // The lit part of a frame can be much darker near one edge of the field of view.
            // Try a lower threshold only for methods that did not find a packet at the usual levels.
            val tryHeader = fraction != .15 || headerMatches.isEmpty()
            val tryTail = fraction != .15 || tailMatches.isEmpty()
            if (!tryHeader && !tryTail) break
            val signal = Signal(samples, low + contrast * fraction)
            if (fraction == .50) transitions = signal.edges.size
            val estimate = signal.estimateBit(bitNanos)
            val periods = listOf(estimate, bitNanos).distinct()
            for (period in periods) {
                for (edge in signal.candidates) {
                    if (Thread.interrupted()) throw InterruptedException()
                    if (edge.to - edge.from >= period) {
                        continue
                    }
                    val matches = if (edge.rising) tailMatches else headerMatches
                    if ((edge.rising && !tryTail) || (!edge.rising && !tryHeader)) continue
                    if (matches.size > 1) continue
                    for (transition in signal.phases(edge, period)) {
                        val secondStart = if (edge.rising) transition else transition + 3 * period
                        if (!edge.rising && !signal.hasHeader(secondStart, period, replyId)) continue
                        for (length in reply.lengths) {
                            val packet = signal.readTail(secondStart, period, replyId, length) ?: continue
                            val bytes = packet.bytes
                            if (!reply.hasExpectedFormat(bytes)) continue
                            if (!reply.accepts(bytes)) {
                                if (unexpected.size < 2) unexpected += bytes
                                continue
                            }
                            matches.getOrPut(bytes) {
                                OpticalSignal.Analysis(
                                    bitNanos = period.toDouble(),
                                    intervalsNanos = 0.0,
                                    transitions = signal.edges.size,
                                    bytes = bytes,
                                    complete = true,
                                    syncInferred = edge.rising || secondStart - 11 * period < samples.time(0),
                                    endNanos = packet.end,
                                    contrast = contrast,
                                    timingEstimated = period != bitNanos,
                                    expectedReplyId = replyId
                                )
                            }
                        }
                    }
                }
            }
        }

        // Preserve the existing edge-based header decoder for uneven illumination.
        if (headerMatches.isEmpty()) {
            val baseline = OpticalSignal.analyze(samples, bitNanos, replyId)
            if (baseline.checksumValid && reply.hasExpectedFormat(baseline.bytes)) {
                if (reply.accepts(baseline.bytes)) headerMatches[baseline.bytes] = baseline
                else if (unexpected.size < 2) unexpected += baseline.bytes
            }
        }
        return Outcome(
            headerMatches.values.singleOrNull(), tailMatches.values.singleOrNull(), contrast, transitions,
            headerMatches.size > 1, tailMatches.size > 1, unexpected.singleOrNull()
        )
    }

    private class Signal(private val samples: OpticalSamples, threshold: Double) {
        private val lightCount = IntArray(samples.size + 1)
        val edges = ArrayList<Edge>()
        private val startsLight = samples.light(0) >= threshold
        val candidates: Sequence<Edge> get() = sequence {
            val first = samples.time(0)
            if (startsLight) yield(Edge(first, first, true))
            yieldAll(edges)
        }

        init {
            var previous = startsLight
            for (index in 0 until samples.size) {
                val light = samples.light(index) >= threshold
                lightCount[index + 1] = lightCount[index] + if (light) 1 else 0
                if (index > 0 && light != previous) {
                    edges += Edge(samples.time(index - 1), samples.time(index), light)
                }
                previous = light
            }
        }
        private val risingEdges = edges.filter { it.rising }

        fun estimateBit(expected: Long): Long {
            val estimates = LongArray(edges.size)
            var valid = 0
            var previous: Edge? = null
            for (edge in edges) {
                if (edge.to - edge.from >= expected / 8) continue
                val prior = previous
                previous = edge
                if (prior == null) continue
                val span = edge.midpoint - prior.midpoint
                val bits = (span.toDouble() / expected).roundToInt()
                if (bits !in 1..12) continue
                val estimate = span / bits
                if (abs(estimate - expected) <= expected / 12) estimates[valid++] = estimate
            }
            if (valid < 4) return expected
            estimates.sort(0, valid)
            return estimates[valid / 2]
        }

        fun phases(edge: Edge, period: Long): Sequence<Long> = sequence {
            yield(edge.midpoint)
            val step = (period / 80).coerceAtLeast(1)
            // Rows can integrate both levels at a transition, so include nearby phases.
            var phase = edge.from - step
            while (phase <= edge.to + step) {
                yield(phase)
                phase += step
            }
        }

        fun hasHeader(secondStart: Long, period: Long, id: Int): Boolean {
            val start = secondStart - 11 * period
            if (readBit(start + 7 * period, period) != 0) return false
            for (index in 0..10) {
                val value = readBit(start + index * period, period)
                if (value == null) {
                    if (index >= 7) return false
                    continue
                }
                val expected = when (index) {
                    0 -> 0
                    9, 10 -> 1
                    else -> (id ushr (index - 1)) and 1
                }
                if (value != expected) return false
            }
            return true
        }

        fun readTail(secondStart: Long, period: Long, id: Int, length: Int): Packet? {
            val bytes = ArrayList<Int>(length)
            bytes += id
            var start = secondStart
            for (index in 1 until length) {
                if (index > 1) start = nextStart(start + 11 * period, period) ?: return null
                if (readBit(start, period) != 0 || readBit(start + 9 * period, period) != 1 ||
                    readBit(start + 10 * period, period) != 1) return null
                var value = 0
                for (bit in 0..7) {
                    value = value or ((readBit(start + (bit + 1) * period, period) ?: return null) shl bit)
                }
                bytes += value
            }
            val end = start + 11 * period
            if (readBit(end, period) != 1 || readBit(end + period, period) != 1) return null
            return Packet(bytes, end)
        }

        /** Re-anchor every UART byte so timing error does not accumulate over a long Flash read. */
        private fun nextStart(predicted: Long, period: Long): Long? {
            val nearby = period / 2
            var low = 0
            var high = risingEdges.size
            while (low < high) {
                val middle = (low + high) / 2
                if (risingEdges[middle].to < predicted - nearby) low = middle + 1 else high = middle
            }
            var closest: Long? = null
            var distance = nearby + 1
            for (index in low until risingEdges.size) {
                val edge = risingEdges[index]
                if (edge.from > predicted + nearby) break
                val candidate = predicted.coerceIn(edge.from, edge.to)
                val offset = abs(candidate - predicted)
                if (offset < distance) {
                    closest = candidate
                    distance = offset
                }
            }
            return closest
        }

        private fun firstAt(time: Long): Int {
            var start = 0
            var end = samples.size
            while (start < end) {
                val middle = (start + end) / 2
                if (samples.time(middle) < time) start = middle + 1 else end = middle
            }
            return start
        }

        private fun readBit(start: Long, period: Long): Int? {
            val margin = period / 20
            val first = firstAt(start + margin)
            val after = firstAt(start + period - margin)
            val count = after - first
            if (count < 3) return null
            val light = lightCount[after] - lightCount[first]
            return when {
                light * 10 >= count * 9 -> 0
                (count - light) * 10 >= count * 9 -> 1
                else -> null
            }
        }
    }
}
