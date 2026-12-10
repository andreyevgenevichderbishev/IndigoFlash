package com.example.indigoflash

internal enum class GekkoBootCommand(val code: Int, val replySize: Int) {
    EEPROM_UNLOCK(0, 3), FLASH_UNLOCK(1, 3), EEPROM_READ(2, 0), FLASH_READ(3, 0),
    EEPROM_WRITE(4, 3), FLASH_WRITE(5, 3), BOOT_INFO(6, 18), MCU_INFO(7, 11);
    val replyId get() = 0x80 + code
    val isRead get() = this == FLASH_READ || this == EEPROM_READ
}

internal enum class MemoryArea(val unlock: GekkoBootCommand, val read: GekkoBootCommand, val write: GekkoBootCommand) {
    FLASH(GekkoBootCommand.FLASH_UNLOCK, GekkoBootCommand.FLASH_READ, GekkoBootCommand.FLASH_WRITE),
    EEPROM(GekkoBootCommand.EEPROM_UNLOCK, GekkoBootCommand.EEPROM_READ, GekkoBootCommand.EEPROM_WRITE);

    val stockPassword get() = if (this == FLASH) LegacyProtocol.stockFlashPassword else LegacyProtocol.stockEepromPassword
}

internal data class GekkoBootReply(val command: GekkoBootCommand, val address: Int = 0, val count: Int = 0) {
    val lengths: List<Int> = if (command.isRead) listOf(4 + count, 3)
        else listOf(command.replySize)

    fun request(data: ByteArray = byteArrayOf(), password: String =
        if (command == GekkoBootCommand.EEPROM_UNLOCK) LegacyProtocol.stockEepromPassword else LegacyProtocol.stockFlashPassword,
    ): String {
        val prefix = byteArrayOf(0, command.code.toByte())
        val location = byteArrayOf(address.toByte(), (address ushr 8).toByte())
        return when (command) {
            GekkoBootCommand.FLASH_UNLOCK -> LegacyProtocol.flashUnlockMessage(password)
            GekkoBootCommand.EEPROM_UNLOCK -> LegacyProtocol.eepromUnlockMessage(password)
            GekkoBootCommand.FLASH_READ, GekkoBootCommand.EEPROM_READ -> LegacyProtocol.flashMessage(prefix + location + count.toByte())
            GekkoBootCommand.FLASH_WRITE, GekkoBootCommand.EEPROM_WRITE -> LegacyProtocol.flashMessage(prefix + location + data)
            GekkoBootCommand.BOOT_INFO, GekkoBootCommand.MCU_INFO -> LegacyProtocol.flashMessage(prefix)
        }
    }

    fun hasExpectedFormat(bytes: List<Int>): Boolean =
        bytes.size in lengths && bytes.first() == command.replyId && (bytes.sum() and 255) == 0

    fun accepts(bytes: List<Int>): Boolean {
        if (!hasExpectedFormat(bytes)) return false
        return when (command) {
            GekkoBootCommand.FLASH_UNLOCK, GekkoBootCommand.EEPROM_UNLOCK -> bytes[1] == 0x55 || bytes[1] == 0
            GekkoBootCommand.FLASH_WRITE, GekkoBootCommand.EEPROM_WRITE -> bytes[1] == count || bytes[1] == 0
            GekkoBootCommand.FLASH_READ, GekkoBootCommand.EEPROM_READ -> if (bytes.size == 3) bytes[1] == 0
                else bytes[1] == (address and 255) && bytes[2] == (address ushr 8)
            GekkoBootCommand.BOOT_INFO, GekkoBootCommand.MCU_INFO -> true
        }
    }
}

internal data class FlashGeometry(
    val flashSize: Int,
    val pageSize: Int,
    val bufferSize: Int,
    val headerAddress: Int,
) {
    val bootAddress get() = headerAddress + pageSize
    val packetSize get() = (bufferSize / pageSize) * pageSize

    companion object {
        val indigo17 = FlashGeometry(4096, 64, 128, 0x0c80)

        fun discover(boot: List<Int>, mcu: List<Int>): FlashGeometry {
            val signature = listOf(mcu[5], mcu[7], mcu[9])
            val flashSize = when (signature) {
                listOf(0x1e, 0x92, 0x07) -> 4096 // ATtiny44
                else -> throw FlashStateFailure(R.string.flash_unsupported_mcu)
            }
            if (boot.subList(1, 6) != listOf(0x54, 0x46, 0x42, 0, 0x11)) throw InvalidFlashData(R.string.flash_unsupported_loader)
            if (boot.subList(8, 11) != signature) throw InvalidFlashData(R.string.flash_signature_mismatch)
            val page = boot[11]
            val buffer = boot[12] - 4 // command, two address bytes and checksum
            val header = boot[13] or (boot[14] shl 8)
            if (page !in 4..128 || page and (page - 1) != 0 || buffer !in page..251 ||
                header < 2 * page || header % page != 0 || header + page >= flashSize) {
                throw InvalidFlashData(R.string.flash_invalid_geometry)
            }
            return FlashGeometry(flashSize, page, buffer, header)
        }
    }
}

internal fun interface BootExchange {
    fun exchange(request: String, reply: GekkoBootReply): List<Int>
    fun unlock(request: String, reply: GekkoBootReply): List<Int> = exchange(request, reply)
}

internal class NoBootReply(message: String, val command: GekkoBootCommand? = null) : IllegalStateException(message)
internal class FlashReadRejected(val address: Int) : IllegalStateException("Flash read rejected at 0x${address.toString(16)}")

internal data class BootDeviceInfo(val boot: List<Int>, val mcu: List<Int>) {
    val geometry get() = FlashGeometry.discover(boot, mcu)
    val eepromSize get() = boot[15] or (boot[16] shl 8)
}

internal class GekkoFlashLink(
    private val optical: BootExchange,
    private val password: String? = null,
    private val area: MemoryArea = MemoryArea.FLASH,
) {
    fun connect(): FlashGeometry = connectDevice().geometry

    fun connectDevice(): BootDeviceInfo {
        unlock()
        return deviceInfo()
    }

    fun unlock() {
        val expected = GekkoBootReply(area.unlock)
        val unlocked = optical.unlock(expected.request(password = password ?: area.stockPassword), expected)
        if (!expected.accepts(unlocked)) throw NoBootReply("No valid unlock reply", expected.command)
        if (unlocked[1] != 0x55) throw FlashStateFailure(R.string.frame_unlock_refused)
    }

    fun deviceInfo() = BootDeviceInfo(query(GekkoBootCommand.BOOT_INFO), query(GekkoBootCommand.MCU_INFO))

    private fun query(command: GekkoBootCommand) =
        exchange(GekkoBootReply(command))

    private fun exchange(expected: GekkoBootReply, data: ByteArray = byteArrayOf()): List<Int> {
        val reply = optical.exchange(expected.request(data), expected)
        if (!expected.accepts(reply)) throw NoBootReply("No valid reply for command 0x${expected.command.code.toString(16)}", expected.command)
        return reply
    }

    fun read(address: Int, count: Int): ByteArray {
        require(count in 1..128)
        val reply = exchange(GekkoBootReply(area.read, address, count))
        if (reply.size != count + 4) throw FlashReadRejected(address)
        return reply.subList(3, 3 + count).map(Int::toByte).toByteArray()
    }

    fun write(address: Int, data: ByteArray): Boolean {
        val reply = exchange(GekkoBootReply(area.write, address, data.size), data)
        return reply[1] == data.size
    }
}
