package com.example.indigoflash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FlashCameraReplyTest {
    private val bit = 10_000_000L
    private data class Sample(val sensorNanos: Long, val brightness: Double)

    private fun List<Sample>.series(): OpticalSamples = object : OpticalSamples {
        override val size = this@series.size
        override fun time(index: Int) = this@series[index].sensorNanos
        override fun light(index: Int) = this@series[index].brightness
    }

    @Test fun decodesWriteConfirmationAfterCameraMissesItsHeader() {
        val reply = GekkoBootReply(GekkoBootCommand.FLASH_WRITE, 0x980, 128)
        val bytes = withChecksum(listOf(0x85, 128))
        val reading = RollingShutterReplyDecoder.analyze(samples(bytes, skipBits = 8).series(), bit, reply)
        assertNull(reading.header)
        assertEquals(bytes, reading.answer?.bytes)
    }

    @Test fun decodesTwoPagesWithClockDriftAndRejectsOtherAddresses() {
        val reply = GekkoBootReply(GekkoBootCommand.FLASH_READ, 0x980, 128)
        val bytes = withChecksum(listOf(0x83, 0x80, 0x09) + List(128) { (it * 5) and 255 })
        val waveform = samples(bytes, drift = true).series()
        assertEquals(bytes, RollingShutterReplyDecoder.analyze(waveform, bit, reply).answer?.bytes)
        assertNull(RollingShutterReplyDecoder.analyze(waveform, bit, reply.copy(address = 0xa00)).answer)
    }

    @Test fun readsFlashUnlockWithDimIlluminatedRowsUsingBuild31Threshold() {
        val period = 50_000_000L
        val reply = GekkoBootReply(GekkoBootCommand.FLASH_UNLOCK)
        val bytes = withChecksum(listOf(0x81, 0x55))
        val raw = samplesByRow(bytes, period).flatten().map { sample ->
            sample.copy(brightness = when {
                sample.brightness < 100 -> 2.0
                sample.sensorNanos % 33_320_000L < 13_000_000L -> 245.0
                else -> 44.0
            })
        }
        assertEquals(bytes, RollingShutterReplyDecoder.analyzeCapture(raw.series(), null, period, reply).tail?.bytes)
    }

    @Test fun normalizesRowsWhenTheirLightAndDarkRangesOverlap() {
        val period = 50_000_000L
        val reply = GekkoBootReply(GekkoBootCommand.FLASH_UNLOCK)
        val bytes = withChecksum(listOf(0x81, 0x55))
        val frames = samplesByRow(bytes, period).map { frame ->
            frame.mapIndexed { row, sample ->
                sample.copy(brightness = when {
                    row == 0 -> 32.0
                    row < 108 && sample.brightness > 100 -> 245.0
                    row < 108 -> 95.0
                    sample.brightness > 100 -> 44.0
                    else -> 2.0
                })
            }
        }
        val refs = checkNotNull(OpticalRowLevels.estimate(frames.size, frames.first().size) { frame, row ->
            frames[frame][row].brightness
        })
        assertNull(refs[0])
        val raw = frames.flatten()
        val normalized = frames.flatMap { frame ->
            frame.mapIndexedNotNull { row, sample ->
                refs[row]?.let { sample.copy(brightness = it.normalize(sample.brightness)) }
            }
        }
        assertNull(RollingShutterReplyDecoder.analyze(raw.series(), period, reply).answer)
        val corrected = RollingShutterReplyDecoder.analyzeCapture(raw.series(), normalized.series(), period, reply)
        assertEquals(bytes, corrected.header?.bytes)
        assertEquals(bytes, corrected.tail?.bytes)
        assertEquals(243.0, corrected.contrast, 0.001)

        val buffer = OpticalFrameBuffer()
        for (frame in frames.asReversed()) {
            val luma = ShortArray(frame.size) { (frame[it].brightness * OpticalFrameBuffer.LUMA_SCALE).toInt().toShort() }
            assertTrue(buffer.add(frame.first().sensorNanos + 123_456_789_000_000L, 5 * 23_553.0, luma))
        }
        val compact = buffer.decode(period, reply)
        assertEquals(bytes, compact.header?.bytes)
        assertEquals(bytes, compact.tail?.bytes)
        assertEquals(243.0, compact.contrast, 0.001)
    }

    @Test fun decodesTheLongestReplyAtTheSlowestSettingFromCompactFrames() {
        val period = 200_000_000L
        val frameDuration = 33_333_333L
        val rowDuration = 100_000L
        val startsAt = 650_000_000L
        val reply = GekkoBootReply(GekkoBootCommand.FLASH_READ, 0x980, 128)
        val bytes = withChecksum(listOf(0x83, 0x80, 9) + List(128) { (it * 5) and 255 })
        val wire = bytes.joinToString("") { "0" + LegacyProtocol.getinBin(it) + "11" }
        val buffer = OpticalFrameBuffer()
        val end = startsAt + (wire.length + 3L) * period
        for (firstRow in 0L..end step frameDuration) {
            val luma = ShortArray(270) { row ->
                val time = firstRow + rowDuration * row
                val lit = time >= startsAt && wire.getOrNull(((time - startsAt) / period).toInt()) == '0'
                ((if (lit) 154 else 25) * OpticalFrameBuffer.LUMA_SCALE).toShort()
            }
            assertTrue(buffer.add(firstRow, rowDuration.toDouble(), luma))
        }
        assertEquals(bytes, buffer.decode(period, reply).answer?.bytes)
        assertNull(buffer.decode(period, reply).answer)
    }

    @Test fun boundsRetainedRows() {
        val buffer = OpticalFrameBuffer()
        val luma = ShortArray(250)
        repeat(24_000) { assertTrue(buffer.add(it * 33_333_333L, 100_000.0, luma)) }
        assertFalse(buffer.add(1_000_000_000_000L, 100_000.0, luma))
        buffer.clear()
        assertTrue(buffer.add(0, 100_000.0, luma))
    }

    private fun samplesByRow(bytes: List<Int>, period: Long): List<List<Sample>> {
        val wire = bytes.joinToString("") { "0" + LegacyProtocol.getinBin(it) + "11" }
        val startsAt = 150_000_000L
        return (0..70).map { frame ->
            (0 until 1080 step 5).map { row ->
                val time = frame * 33_320_000L + row * 23_553L + 250_000L
                val lit = time >= startsAt && wire.getOrNull(((time - startsAt) / period).toInt()) == '0'
                Sample(time, if (lit) 130.0 else 13.0)
            }
        }
    }

    private fun withChecksum(bytes: List<Int>) = bytes + (-bytes.sum() and 255)

    private fun samples(bytes: List<Int>, skipBits: Long = 0, drift: Boolean = false): List<Sample> {
        val wire = bytes.joinToString("") { "0" + LegacyProtocol.getinBin(it) + "11" }
        val framePeriod = 33_320_000L
        val rowPeriod = 23_553L
        val start = 45_000_000L
        val boundaries = LongArray(wire.length + 1)
        for (index in wire.indices) {
            val change = if (!drift) 0 else if (index < wire.length / 2) 24_000L else -24_000L
            boundaries[index + 1] = boundaries[index] + bit + change
        }
        val end = start + boundaries.last() + 6 * bit
        return buildList {
            for (frame in 0..(end / framePeriod)) for (row in 0 until 1080 step 4) {
                val time = frame * framePeriod + row * rowPeriod + 250_000L
                if (skipBits > 0 && time < start + skipBits * bit) continue
                val lit = listOf(-250_000L, -125_000L, 0L, 125_000L, 250_000L).count { offset ->
                    val relative = time + offset - start
                    if (relative !in 0 until boundaries.last()) false else {
                        val match = boundaries.binarySearch(relative)
                        wire[if (match >= 0) match else -match - 2] == '0'
                    }
                }
                add(Sample(time, 15.0 + lit * 24))
            }
        }
    }

    @Test fun recoversFlashUnlockWithTheFirstByteMissingAndRejectsAnEepromReply() {
        val reply = GekkoBootReply(GekkoBootCommand.FLASH_UNLOCK)
        val unlocked = withChecksum(listOf(0x81, 0x55))
        val both = RollingShutterReplyDecoder.analyze(samples(unlocked).series(), bit, reply)
        assertEquals(unlocked, both.header?.bytes)
        assertEquals(unlocked, both.tail?.bytes)
        for (lost in listOf(8L, 10L, 11L)) {
            val partial = RollingShutterReplyDecoder.analyze(samples(unlocked, skipBits = lost).series(), bit, reply)
            assertNull(partial.header)
            assertEquals(unlocked, partial.answer?.bytes)
        }
        val eeprom = withChecksum(listOf(0x80, 0x55))
        assertNull(RollingShutterReplyDecoder.analyze(samples(eeprom, skipBits = 8).series(), bit, reply).answer)
    }

    @Test fun decodesUnlockRefusalWithOrWithoutTheFirstByte() {
        val reply = GekkoBootReply(GekkoBootCommand.FLASH_UNLOCK)
        val refused = withChecksum(listOf(0x81, 0))
        for (lost in listOf(0L, 8L, 11L)) {
            val reading = RollingShutterReplyDecoder.analyze(samples(refused, skipBits = lost).series(), bit, reply)
            assertEquals(refused, reading.answer?.bytes)
        }
    }

    @Test fun centerVotingRecoversFlashUnlockFromNoisyRows() {
        val period = 50_000_000L
        val reply = GekkoBootReply(GekkoBootCommand.FLASH_UNLOCK)
        val bytes = withChecksum(listOf(reply.command.replyId, 0x55))
        val noisy = samplesByRow(bytes, period).flatten()
            .filter { it.sensorNanos >= 150_000_000L + 8 * period }
            .mapIndexed { index, sample ->
                val light = (sample.brightness > 100) != (index % 7 == 0)
                sample.copy(brightness = if (light) 230.0 else 5.0)
            }.series()
        val result = RollingShutterReplyDecoder.analyzeCapture(noisy, noisy, period, reply)
        assertNull(result.header)
        assertNull(result.tail)
        assertEquals(bytes, result.centerVote?.bytes)
        assertEquals(bytes, result.answer?.bytes)
    }

    @Test fun shiftedPhaseRecoversSmearedUnlockAndRejectsBadChecksum() {
        val period = 100_000_000L
        val reply = GekkoBootReply(GekkoBootCommand.FLASH_UNLOCK)
        val bytes = withChecksum(listOf(reply.command.replyId, 0x55))
        fun smearedTail(checksum: Int): OpticalSamples {
            val tail = listOf(bytes[1], checksum).joinToString("") { "0${LegacyProtocol.getinBin(it)}11" }
            val lit = tail.indices.filter { tail[it] == '0' }.map { 200_000_000L + it * period }
            return (0..2700).map { ms ->
                val time = ms * 1_000_000L
                val light = lit.any { time >= it - 18_000_000L && time < it + period + 32_000_000L }
                Sample(time, if (light) 254.0 else 2.0)
            }.series()
        }
        val waveform = smearedTail(bytes.last())
        val result = RollingShutterReplyDecoder.analyzeCapture(waveform, waveform, period, reply)
        assertNull(result.header)
        assertNull(result.tail)
        assertNull(result.centerVote)
        assertEquals(bytes, result.phaseVote?.bytes)
        assertEquals(bytes, result.answer?.bytes)

        val invalid = smearedTail(bytes.last() xor 1)
        assertNull(RollingShutterReplyDecoder.analyzeCapture(invalid, invalid, period, reply).answer)
    }

    @Test fun votingRecoversLongFlashRepliesOnlyForTheRequestedAddress() {
        val reply = GekkoBootReply(GekkoBootCommand.FLASH_READ, 0x0398, 16)
        val bytes = withChecksum(listOf(reply.command.replyId, 0x98, 0x03) + List(reply.count) { it * 13 })
        val wire = bytes.drop(1).joinToString("") { "0${LegacyProtocol.getinBin(it)}11" }
        val pointsPerBit = 40
        val waveform = List((wire.length + 5) * pointsPerBit) { position ->
            val bitIndex = position / pointsPerBit - 1
            val lit = wire.getOrNull(bitIndex) == '0'
            val noisy = position % 7 == 0 && bitIndex in wire.indices
            Sample(position * bit / pointsPerBit, if (lit != noisy) 230.0 else 5.0)
        }.series()
        val result = RollingShutterReplyDecoder.analyzeCapture(waveform, waveform, bit, reply)
        assertNull(result.header)
        assertNull(result.tail)
        assertEquals(bytes, result.answer?.bytes)
        assertNull(RollingShutterReplyDecoder.analyzeCapture(waveform, waveform, bit,
            reply.copy(address = 0x0498)).answer)
    }
}
