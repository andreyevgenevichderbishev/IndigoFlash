package com.example.indigoflash

import org.junit.Assert.*
import org.junit.Test

class TransmissionSettingsTest {
    @Test fun overflowingPersistedValuesAndHugeInputsAreRejected() {
        for (duration in listOf(Long.MIN_VALUE, Long.MAX_VALUE, 0L)) {
            try { TransmissionSettings(duration, 0, 0); fail("Invalid duration") }
            catch (_: TransmissionSettings.ValidationError) { }
        }
        try { TransmissionSettings(1_000_000L, Long.MIN_VALUE, 0); fail("Invalid correction") }
        catch (_: TransmissionSettings.ValidationError) { }
        try { TransmissionSettings.parse("9".repeat(10000), "0", "4"); fail("Huge input") }
        catch (_: TransmissionSettings.ValidationError) { }
    }
    @Test fun settingsRoundTripPreservesPulseIntervalsExactly() {
        for (offTenths in 1..100) for (onTenths in 1..100) {
            val off = offTenths * 100_000L
            val on = onTenths * 100_000L
            val settings = TransmissionSettings((off + on) / 2, off - on, 4_000_000_000)
            val reparsed = TransmissionSettings.parse(TimingValue.format(settings.duration),
                TimingValue.format(settings.correction), "4")
            assertEquals(off, reparsed.offNanos)
            assertEquals(on, reparsed.onNanos)
        }
    }

    @Test fun correctionAndZeroPreparation() {
        val settings = TransmissionSettings.parse("9,5", "+1", "0")
        assertEquals(10_000_000L, settings.offNanos)
        assertEquals(9_000_000L, settings.onNanos)
        assertEquals(0L, settings.preparation)
        val reverse = TransmissionSettings.parse("9.5", "-1", "2,5")
        assertEquals(9_000_000L, reverse.offNanos)
        assertEquals(10_000_000L, reverse.onNanos)
        assertEquals(2_500_000_000L, reverse.preparation)
    }

    @Test fun invalidSettingsRejected() {
        for ((base, correction, wait) in listOf(Triple("0", "0", "4"),
            Triple("1", "2", "4"), Triple("1", "-2", "4"),
            Triple("9.5", "0", "60.1"), Triple("9.5", "0", "-1"),
            Triple("9.5", "a", "4"))) {
            try {
                TransmissionSettings.parse(base, correction, wait)
                fail("Invalid values accepted")
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun preparationUsesTimeOfButtonPress() {
        var clock = 1_000_000_000L // Already spent one second preparing the camera.
        val calls = mutableListOf<Long>()
        val sender = AbsoluteTransmitter({ clock }, { clock = maxOf(clock, it) }) { calls += clock }
        sender.transmit(AbsoluteTransmitter.prepare("0", 10, 9), startAtNanos = 4_000_000_000L)
        assertEquals(listOf(1_000_000_000L, 4_000_000_000L, 4_009_000_000L), calls)
    }
}
