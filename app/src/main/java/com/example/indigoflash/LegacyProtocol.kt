package com.example.indigoflash

internal object LegacyProtocol {
    const val stopBits = "11"
    const val stockFlashPassword = "gekko_3sT7Njtv4mk"

    const val stockEepromPassword = "GekkoEE4k"

    fun flashUnlockMessage(password: String = stockFlashPassword): String = unlockMessage(1, password)

    fun eepromUnlockMessage(password: String = stockEepromPassword): String = unlockMessage(0, password)

    private fun unlockMessage(command: Byte, password: String): String {
        require(password.length in 1..29 && password.all { it in ' '..'~' })
        return flashMessage(byteArrayOf(0, command) + password.toByteArray(Charsets.US_ASCII))
    }

    fun flashMessage(payload: ByteArray): String {
        val checksum = (-payload.sumOf { it.toInt() and 255 }).toByte()
        return (payload + checksum).joinToString(" ") { "0${getinBin(it.toInt() and 255)}$stopBits" }
    }

    fun getinBin(value: Int): String =
        value.toString(2).padStart(8, '0').reversed()
}
