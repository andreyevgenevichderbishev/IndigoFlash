package com.example.indigoflash

import org.junit.Assert.*
import org.junit.Test

class AbsoluteTransmitterTest {
    @Test fun fatalCleanupErrorIsNotHiddenByCancellation() {
        var clock = 0L
        var calls = 0
        val fatal = AssertionError("Fatal runtime failure")
        val sender = AbsoluteTransmitter({ clock }, { clock = maxOf(clock, it) }) {
            when (++calls) {
                2 -> throw InterruptedException()
                3 -> throw fatal
            }
        }
        try { sender.transmit(AbsoluteTransmitter.prepare("0", 10, 9)); fail("Expected fatal error") }
        catch (error: AssertionError) {
            assertSame(fatal, error)
            assertTrue(error.suppressed.single() is InterruptedException)
        }
    }
    @Test fun cancellationDuringWaitDoesNotEmitTheNextPulse() {
        var clock = 0L
        var waits = 0
        val states = mutableListOf<Boolean>()
        val sender = AbsoluteTransmitter({ clock }, {
            clock = maxOf(clock, it)
            if (++waits == 2) Thread.currentThread().interrupt()
        }) { states += it }
        try {
            sender.transmit(AbsoluteTransmitter.prepare("0", 10, 9))
            fail("Expected cancellation before LED ON")
        } catch (_: InterruptedException) { assertEquals(listOf(false, false), states) }
        finally { Thread.interrupted() }
    }

    @Test fun sameCameraExceptionDuringCleanupDoesNotMaskOriginal() {
        var clock = 0L
        val failure = IllegalStateException("Driver unavailable")
        val sender = AbsoluteTransmitter({ clock }, { clock = maxOf(clock, it) }) { throw failure }
        try { sender.transmit(AbsoluteTransmitter.prepare("0", 10, 9)); fail("Expected failure") }
        catch (e: IllegalStateException) { assertSame(failure, e) }
    }

    @Test fun invalidDurationsAreRejectedBeforeTouchingHardware() {
        var calls = 0
        val sender = AbsoluteTransmitter({ 0 }, { }, { calls++ })
        val invalid = listOf(AbsoluteTransmitter.Pulse(true, Long.MAX_VALUE), AbsoluteTransmitter.Pulse(false, 1))
        try { sender.transmit(invalid); fail("Expected invalid total duration") }
        catch (_: IllegalArgumentException) { assertEquals(0, calls) }
    }
    @Test fun variableCommandCostsDoNotAccumulate() {
        var clock = 0L
        val starts = mutableListOf<Long>()
        val states = mutableListOf<Boolean>()
        val costs = longArrayOf(3, 2, 4, 1, 3).map { it * 1_000_000L }
        var call = 0
        val sender = AbsoluteTransmitter({ clock }, { deadline -> clock = maxOf(clock, deadline) }) {
            starts += clock
            states += it
            clock += costs[call++]
        }
        sender.transmit(AbsoluteTransmitter.prepare("0 10", 26, 25))
        val origin = 4_003_000_000L
        assertEquals(listOf(0L, origin, origin + 25_000_000L,
            origin + 51_000_000L, origin + 76_000_000L), starts)
        assertEquals(listOf(false, true, false, true, false), states)
    }

    @Test fun smallWakeDelayDoesNotShiftFollowingDeadlines() {
        var clock = 0L
        var waits = 0
        val starts = mutableListOf<Long>()
        val sender = AbsoluteTransmitter({ clock }, { deadline ->
            clock = maxOf(clock, deadline)
            if (++waits == 3) clock += 2_000_000L
        }) { starts += clock }
        sender.transmit(AbsoluteTransmitter.prepare("000", 26, 25))
        assertEquals(listOf(0L, 4_000_000_000L, 4_027_000_000L,
            4_050_000_000L, 4_075_000_000L), starts)
    }

    @Test fun stallDoesNotAbortTransmission() {
        var clock = 0L
        var waits = 0
        val states = mutableListOf<Boolean>()
        val sender = AbsoluteTransmitter({ clock }, { deadline ->
            clock = maxOf(clock, deadline)
            if (++waits == 3) clock += 20_000_000L
        }) { states += it }
        sender.transmit(AbsoluteTransmitter.prepare("000", 26, 25))
        assertEquals(listOf(false, true, true, true, false), states)
        assertEquals(4_075_000_000L, clock)
    }

    @Test fun cancellationStillTurnsTorchOff() {
        var clock = 0L
        val states = mutableListOf<Boolean>()
        val sender = AbsoluteTransmitter({ clock }, { deadline -> clock = maxOf(clock, deadline) }) {
            states += it
            if (it) Thread.currentThread().interrupt()
        }
        try {
            sender.transmit(AbsoluteTransmitter.prepare("00", 26, 25))
            fail("Expected cancellation")
        } catch (_: InterruptedException) {
            assertEquals(listOf(false, true, false), states)
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun cameraFailureIsPreservedEvenIfCleanupFails() {
        var clock = 0L
        val primary = IllegalStateException("Camera failed")
        val cleanup = IllegalStateException("Cleanup failed")
        var calls = 0
        val sender = AbsoluteTransmitter({ clock }, { deadline -> clock = maxOf(clock, deadline) }) {
            when (++calls) {
                2 -> throw primary
                3 -> throw cleanup
            }
        }
        try {
            sender.transmit(AbsoluteTransmitter.prepare("0", 26, 25))
            fail("Expected camera failure")
        } catch (e: IllegalStateException) {
            assertSame(primary, e)
            assertArrayEquals(arrayOf(cleanup), e.suppressed)
        }
    }

    @Test fun finalPulseOverrunStillFinishesAndTurnsOff() {
        var clock = 0L
        var calls = 0
        val sender = AbsoluteTransmitter({ clock }, { deadline -> clock = maxOf(clock, deadline) }) {
            if (++calls == 2) clock += 50_000_000L
        }
        sender.transmit(AbsoluteTransmitter.prepare("0", 26, 25))
        assertEquals(4_050_000_000L, clock)
        assertEquals(3, calls)
    }

    @Test fun repeatedBitsAreRetainedAndZeroDurationRejected() {
        assertEquals(listOf(true, true, false),
            AbsoluteTransmitter.prepare("0 01", 26, 25).map { it.enabled })
        try {
            AbsoluteTransmitter.prepare("01", 0, 25)
            fail("Expected invalid timing")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun fractionalMillisecondsHaveExactDeadlines() {
        var clock = 0L
        val starts = mutableListOf<Long>()
        val sender = AbsoluteTransmitter({ clock }, { clock = maxOf(clock, it) }) {
            starts += clock
            clock += 100_000L
        }
        val timing = TransmissionSettings.parse("9,8", "0.8", "0")
        val pulses = AbsoluteTransmitter.prepareNanos("101", timing.offNanos, timing.onNanos)
        sender.transmit(pulses)
        val origin = 4_000_100_000L
        assertEquals(listOf(0L, origin, origin + 10_200_000L, origin + 19_600_000L,
            origin + 29_800_000L), starts)
    }
}
