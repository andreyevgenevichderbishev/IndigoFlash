package com.example.indigoflash

internal object LegacyProtocol {
    const val stockFlashPassword = "gekko_3sT7Njtv4mk"

    fun flashUnlockMessage(password: String = stockFlashPassword): String {
        require(password.length in 1..29 && password.all { it in ' '..'~' })
        return flashMessage(byteArrayOf(0, 1) + password.toByteArray(Charsets.US_ASCII))
    }

    fun flashMessage(payload: ByteArray): String {
        val checksum = (-payload.sumOf { it.toInt() and 255 }).toByte()
        return (payload + checksum).joinToString(" ") { "0${getinBin(it.toInt() and 255)}11" }
    }

    fun getinBin(value: Int): String =
        value.toString(2).padStart(8, '0').reversed()
}
