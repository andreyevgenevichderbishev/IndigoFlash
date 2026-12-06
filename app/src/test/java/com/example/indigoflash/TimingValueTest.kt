package com.example.indigoflash

import org.junit.Assert.*
import org.junit.Test

class TimingValueTest {
    @Test fun commaDotAndWholeMilliseconds() {
        assertEquals(10_200_000L, parseDuration("10,2"))
        assertEquals(9_400_000L, parseDuration(" 9.4 "))
        assertEquals(10_000_000L, parseDuration("10"))
        assertEquals(440_000L, parseDuration("0.44"))
        assertEquals(2_147_483_647_000_000L, parseDuration("2147483647"))
    }

    @Test fun invalidOrOverpreciseInputIsRejected() {
        for (text in listOf("", "0", "-1", "NaN", "Infinity", "9.444", "9,444", "1e2",
            "1,2.3", "2147483647.1")) {
            try {
                parseDuration(text)
                fail("Should reject: $text")
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun valuesRoundTripWithoutFloatingPointRounding() {
        for (tenths in 1..1000) {
            val nanos = tenths * 100_000L
            assertEquals(nanos, parseDuration(TimingValue.format(nanos)))
        }
        assertEquals("26", TimingValue.format(26_000_000L))
        assertEquals("9.4", TimingValue.format(9_400_000L))
    }

    private fun parseDuration(value: String) = TransmissionSettings.parse(value, "0", "0").duration
}
