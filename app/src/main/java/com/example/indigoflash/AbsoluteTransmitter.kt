package com.example.indigoflash

/** Times refer to software commands, not measured optical transitions. */
class AbsoluteTransmitter(
    private val now: () -> Long,
    private val waitUntil: (Long) -> Unit,
    private val setTorch: (Boolean) -> Unit
) {
    data class Pulse(val enabled: Boolean, val durationNanos: Long)

    companion object {
        fun prepare(message: String, offMillis: Int, onMillis: Int): List<Pulse> {
            return prepareNanos(message, offMillis.toLong() * 1_000_000L, onMillis.toLong() * 1_000_000L)
        }

        fun prepareNanos(message: String, offNanos: Long, onNanos: Long): List<Pulse> {
            require(offNanos > 0 && onNanos > 0) { "Длительности должны быть больше нуля" }
            return message.mapNotNull { bit ->
                when (bit) {
                    '1' -> Pulse(false, offNanos)
                    '0' -> Pulse(true, onNanos)
                    else -> null
                }
            }.also { require(it.isNotEmpty()) { "Сообщение пустое" } }
        }
    }

    fun transmit(pulses: List<Pulse>, preparationNanos: Long = 4_000_000_000L, startAtNanos: Long? = null) {
        require(pulses.isNotEmpty())
        require(preparationNanos >= 0)
        var total = 0L
        for (pulse in pulses) {
            require(pulse.durationNanos > 0 && pulse.durationNanos <= Long.MAX_VALUE - total)
            total += pulse.durationNanos
        }
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        var failure: Throwable? = null
        try {
            setTorch(false)
            waitUntil(startAtNanos ?: (now() + preparationNanos))
            // Preparation can oversleep without shortening the first data pulse.
            val start = now()
            var offset = 0L
            for (pulse in pulses) {
                val deadline = start + offset
                waitUntil(deadline)
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                // Repeat commands for repeated bits, just as in the baseline.
                setTorch(pulse.enabled)
                offset += pulse.durationNanos
            }
            waitUntil(start + offset)
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try {
                setTorch(false)
            } catch (cleanup: Throwable) {
                if (failure == null) throw cleanup
                if (cleanup is Error && failure !is Error) {
                    if (cleanup !== failure) cleanup.addSuppressed(failure)
                    throw cleanup
                }
                if (failure !== cleanup) failure.addSuppressed(cleanup)
            }
        }
    }
}
