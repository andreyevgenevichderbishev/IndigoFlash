package com.example.indigoflash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class FlashCalibrationTest {
    @Test fun cameraStartsDuringOnlyTheFinalTwoStopBits() {
        val timing = TransmissionSettings(50_000_000, 6_000_000, 0)
        for (lastDataBitIsDark in listOf(false, true)) {
            val request = LegacyProtocol.flashMessage(byteArrayOf(0, if (lastDataBitIsDark) 1 else 0))
            val full = FlashCalibration.pulses(request, timing)
            val early = FlashCalibration.pulses(request, timing, startCameraEarly = true)
            val lead = FlashTiming.cameraLeadNanos(timing)
            assertEquals(106_000_000L, lead)
            assertEquals(lead, full.sumOf { it.durationNanos } - early.sumOf { it.durationNanos })
            if (lastDataBitIsDark) {
                // The checksum ends in a dark data bit merged with the final stop bits.
                assertEquals(full.dropLast(1), early.dropLast(1))
                assertEquals(full.last().copy(durationNanos = full.last().durationNanos - lead), early.last())
            } else {
                assertEquals(full.dropLast(1), early)
                assertEquals(AbsoluteTransmitter.Pulse(false, lead), full.last())
            }
        }
    }

    private val saved = TransmissionSettings(30_000_000, 4_000_000, 4_000_000_000)
    @Test fun calculatesBitDurationFromOneExposureAndPreservesTheOtherSettings() {
        assertEquals(saved.copy(duration = 23_000_000), FlashCalibration.tunedSettings(saved, 233_000_000))
        assertEquals(saved.copy(duration = 24_000_000), FlashCalibration.tunedSettings(saved, 235_000_000))
    }

    @Test fun calculatesSpeedFromTheAverageOfFiveExposures() {
        val samples = listOf(181_000_000L, 221_000_000L, 261_000_000L, 301_000_000L, 341_000_000L)
        assertEquals(FlashCalibration.sampleCount, samples.size)
        val average = checkNotNull(FlashCalibration.averageNanos(samples))
        assertEquals(261_000_000L, average)
        assertEquals(26_000_000L, FlashCalibration.tunedSettings(saved, average).duration)
    }

    @Test fun averagesOnlyAvailableReadings() {
        assertEquals(250_000_000L, FlashCalibration.averageNanos(listOf(null, 200_000_000, 300_000_000, null, null)))
        assertEquals(null, FlashCalibration.averageNanos(List(5) { null }))
    }

    @Test fun rejectsInvalidExposureAndCorrection() {
        assertThrows(IllegalArgumentException::class.java) { FlashCalibration.tunedSettings(saved, 0) }
        assertThrows(IllegalArgumentException::class.java) { FlashCalibration.tunedSettings(saved, 1_000_000) }
        assertThrows(IllegalArgumentException::class.java) { FlashCalibration.tunedSettings(saved, 2_100_000_000) }
    }

    @Test fun sendsCustomPasswordWithTheStockFrameAndChecksum() {
        val request = GekkoBootReply(GekkoBootCommand.FLASH_UNLOCK).request(password = "Ab-42")
        val wire = request.split(' ').map { it.substring(1, 9).reversed().toInt(2) }
        assertEquals(listOf(0, 1) + "Ab-42".map(Char::code), wire.dropLast(1))
        assertEquals(0, wire.sum() and 255)
        assertThrows(IllegalArgumentException::class.java) { LegacyProtocol.flashUnlockMessage("я") }
    }

    @Test fun unreadableUnlockPreventsGeometryQueriesAndAnyWrite() {
        val link = GekkoFlashLink(object : BootExchange {
            override fun unlock(request: String, reply: GekkoBootReply) = emptyList<Int>()
            override fun exchange(request: String, reply: GekkoBootReply): List<Int> =
                error("No command should be sent after an unreadable unlock")
        })
        assertThrows(NoBootReply::class.java) { link.connect() }
    }

    @Test fun refusedUnlockPreventsOpeningTheFlashWriteSession() {
        val link = GekkoFlashLink(object : BootExchange {
            override fun unlock(request: String, reply: GekkoBootReply) = listOf(0x81, 0x00, 0x7f)
            override fun exchange(request: String, reply: GekkoBootReply): List<Int> =
                error("No command should be sent after a rejected unlock")
        })
        val failure = assertThrows(FlashStateFailure::class.java) { link.connect() }
        assertEquals(R.string.frame_unlock_refused, failure.messageId)
    }

    @Test fun combinesConsecutiveLightAndDarkBitsWithoutChangingTheirDuration() {
        val pulses = FlashCalibration.pulses("00 11 0", saved)
        assertEquals(
            listOf(AbsoluteTransmitter.Pulse(true, 56_000_000), AbsoluteTransmitter.Pulse(false, 64_000_000),
                AbsoluteTransmitter.Pulse(true, 28_000_000)),
            pulses
        )
    }
}
