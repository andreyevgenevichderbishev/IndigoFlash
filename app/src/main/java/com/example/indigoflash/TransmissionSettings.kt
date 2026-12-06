package com.example.indigoflash

import java.math.BigDecimal

data class TransmissionSettings(val duration: Long, val correction: Long, val preparation: Long) {
    enum class Problem { CORRECTION, WAIT, DECIMAL, DURATION, LARGE_CORRECTION }
    class ValidationError(val problem: Problem, val scale: Int = 0) : IllegalArgumentException(problem.name)
    val offNanos get() = duration + correction / 2
    val onNanos get() = duration - correction / 2

    init {
        if (duration !in 1..MAX_NANOS) throw ValidationError(Problem.DURATION)
        if (correction !in -MAX_NANOS..MAX_NANOS) throw ValidationError(Problem.LARGE_CORRECTION)
        if (offNanos <= 0 || onNanos <= 0) throw ValidationError(Problem.CORRECTION)
        if (preparation !in 0..60_000_000_000L) throw ValidationError(Problem.WAIT)
    }

    companion object {
        const val MAX_NANOS = Int.MAX_VALUE.toLong() * 1_000_000L
        fun parse(duration: String, correction: String, seconds: String): TransmissionSettings {
            fun decimal(text: String, signed: Boolean, scale: Int): BigDecimal {
                val value = text.trim().replace(',', '.')
                if (value.length > 32) throw ValidationError(Problem.DECIMAL, scale)
                val sign = if (signed) "[+-]?" else ""
                if (!value.matches(Regex("$sign[0-9]+(?:\\.[0-9]{1,$scale})?"))) throw ValidationError(Problem.DECIMAL, scale)
                return BigDecimal(value)
            }
            val base = decimal(duration, false, 2)
            if (base <= BigDecimal.ZERO || base > BigDecimal(Int.MAX_VALUE)) throw ValidationError(Problem.DURATION)
            val adjustment = decimal(correction, true, 1)
            if (adjustment.abs() > BigDecimal(Int.MAX_VALUE)) throw ValidationError(Problem.LARGE_CORRECTION)
            val wait = decimal(seconds, false, 1)
            if (wait < BigDecimal.ZERO || wait > BigDecimal(60)) throw ValidationError(Problem.WAIT)
            return TransmissionSettings(base.movePointRight(6).longValueExact(),
                adjustment.movePointRight(6).longValueExact(), wait.movePointRight(9).longValueExact())
        }
    }
}
