package com.example.indigoflash

internal const val INDIGO_EEPROM_SIZE = 256

internal fun eepromPackets(blocks: List<FlashBlock>, size: Int = INDIGO_EEPROM_SIZE, buffer: Int = 128): List<FlashBlock> =
    buildList {
        require(buffer in 1..128)
        for (block in blocks) {
            if (block.address !in 0 until size || block.data.isEmpty() || block.data.size > size - block.address) {
                throw InvalidFlashData(R.string.hex_outside_eeprom)
            }
            for (offset in block.data.indices step buffer) {
                add(FlashBlock(block.address + offset, block.data.copyOfRange(offset, minOf(offset + buffer, block.data.size))))
            }
        }
    }

internal class EepromTransfer(private val link: GekkoFlashLink) {
    fun run(
        blocks: List<FlashBlock>, write: Boolean,
        onPlan: (List<FlashBlock>) -> Unit,
        onDone: (FlashBlock, Boolean) -> Unit,
        retry: (FlashPacketFailure) -> Boolean,
        info: BootDeviceInfo = link.connectDevice(),
    ): List<FlashBlock> {
        val buffer = minOf(info.geometry.bufferSize, 128)
        if (info.eepromSize != INDIGO_EEPROM_SIZE) throw FlashStateFailure(R.string.flash_invalid_geometry)
        val packets = eepromPackets(blocks, info.eepromSize, buffer)
        onPlan(packets)
        val backup = mutableListOf<FlashBlock>()
        for (packet in packets) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            if (write) {
                while (true) {
                    val confirmedByRead = try {
                        link.writeVerified(FlashWritePacket(packet.address, packet.data, readBack = false))
                    } catch (failure: FlashPacketFailure) {
                        if (!retry(failure)) throw failure
                        continue
                    }
                    onDone(packet, confirmedByRead)
                    break
                }
            } else {
                backup += FlashBlock(packet.address, link.readReliable(packet.address, packet.data.size))
                onDone(packet, false)
            }
        }
        return backup
    }
}
