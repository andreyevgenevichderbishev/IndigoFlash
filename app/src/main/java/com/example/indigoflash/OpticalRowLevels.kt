package com.example.indigoflash

import kotlin.math.abs

/** Estimates a dark and a light reference independently for each output row. */
internal object OpticalRowLevels {
    data class Reference(val dark: Double, val light: Double) {
        fun normalize(brightness: Double) = ((brightness - dark) * 255 / (light - dark)).coerceIn(0.0, 255.0)
    }

    fun estimate(
        frames: Int, rows: Int, brightness: (frame: Int, row: Int) -> Double
    ): Array<Reference?>? {
        if (frames < 8 || rows <= 0) return null
        // Equally spaced frames keep estimates bounded for long memory reads.
        val count = minOf(frames, 192)
        val values = DoubleArray(count)
        val differences = DoubleArray(count - 1)
        val references = Array<Reference?>(rows) { row ->
            for (index in values.indices) {
                val frame = (index.toLong() * (frames - 1) / (count - 1)).toInt()
                values[index] = brightness(frame, row)
                if (index > 0) differences[index - 1] = abs(values[index] - values[index - 1])
            }
            values.sort()
            differences.sort()
            val dark = values[(values.lastIndex * .08).toInt()]
            val light = values[(values.lastIndex * .94).toInt()]
            val noise = differences[(differences.lastIndex * .20).toInt()]
            if (light - dark >= maxOf(8.0, 5 * noise)) Reference(dark, light) else null
        }
        return references.takeIf { it.any { reference -> reference != null } }
}
}
