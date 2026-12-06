package com.example.indigoflash

import java.math.BigDecimal

internal object TimingValue {
    fun format(nanos: Long): String = BigDecimal.valueOf(nanos, 6).stripTrailingZeros().toPlainString()
}
