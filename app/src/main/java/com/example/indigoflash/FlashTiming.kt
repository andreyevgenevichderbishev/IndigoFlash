package com.example.indigoflash

internal object FlashTiming {
    const val betweenPacketsNanos = 200_000_000L

    private val openCommands = listOf(GekkoBootReply(GekkoBootCommand.FLASH_UNLOCK),
        GekkoBootReply(GekkoBootCommand.BOOT_INFO), GekkoBootReply(GekkoBootCommand.MCU_INFO))

    fun cameraLeadNanos(timing: TransmissionSettings): Long = timing.offNanos * LegacyProtocol.stopBits.length

    fun receiveWindowMillis(reply: GekkoBootReply, bitNanos: Long, cameraLeadNanos: Long): Long =
        maxOf(1000, 750 + (reply.lengths.max() * 11L + 8) * bitNanos / 1_000_000) +
            (cameraLeadNanos + 999_999) / 1_000_000

    private fun exchangeNanos(reply: GekkoBootReply, request: String, timing: TransmissionSettings): Long =
        betweenPacketsNanos + FlashCalibration.pulses(request, timing, startCameraEarly = true).sumOf { it.durationNanos } +
            receiveWindowMillis(reply, timing.duration, cameraLeadNanos(timing)) * 1_000_000

    private fun openingMillis(commands: List<GekkoBootReply>, timing: TransmissionSettings, password: String): Long =
        (commands.sumOf { exchangeNanos(it, it.request(password = password), timing) } +
            timing.preparation - betweenPacketsNanos + 999_999) / 1_000_000

    fun estimateReadMillis(read: GekkoBootReply, timing: TransmissionSettings): Long =
        (exchangeNanos(read, read.request(), timing) + 999_999) / 1_000_000

    fun previewBackupMillis(source: FlashSource, timing: TransmissionSettings, password: String): Long =
        openingMillis(openCommands, timing, password) +
            planBackupReads(source, FlashGeometry.indigo17).sumOf { estimateReadMillis(it, timing) }

    fun estimateMillis(packet: FlashWritePacket, timing: TransmissionSettings, area: MemoryArea = MemoryArea.FLASH): Long {
        val count = packet.data.size
        val write = GekkoBootReply(area.write, packet.address, count)
        var nanos = exchangeNanos(write, write.request(packet.data), timing)
        if (packet.readBack) {
            val read = GekkoBootReply(area.read, packet.address, count)
            nanos += exchangeNanos(read, read.request(), timing)
        }
        return (nanos + 999_999) / 1_000_000
    }

    fun eepromPacketMillis(packet: FlashBlock, timing: TransmissionSettings, write: Boolean): Long =
        if (write) estimateMillis(FlashWritePacket(packet.address, packet.data, false), timing, MemoryArea.EEPROM)
        else estimateReadMillis(GekkoBootReply(GekkoBootCommand.EEPROM_READ, packet.address, packet.data.size), timing)

    fun previewEepromMillis(packets: List<FlashBlock>, timing: TransmissionSettings, password: String, write: Boolean): Long =
        openingMillis(listOf(GekkoBootReply(GekkoBootCommand.EEPROM_UNLOCK)) + openCommands.drop(1), timing, password) +
            packets.sumOf { eepromPacketMillis(it, timing, write) }

    fun previewPatchMillis(
        pages: List<VkpChange>, eeprom: List<VkpChange>, timing: TransmissionSettings,
        password: (MemoryArea) -> String,
    ): Long {
        val firstArea = if (pages.isEmpty()) MemoryArea.EEPROM else MemoryArea.FLASH
        val commands = listOf(GekkoBootReply(firstArea.unlock)) + openCommands.drop(1)
        var millis = openingMillis(commands, timing, password(firstArea))
        val geometry = FlashGeometry.indigo17
        if (pages.isNotEmpty()) {
            millis += vkpReadPlan(pages, geometry).sumOf { estimateReadMillis(it, timing) }
            millis += previewFlashTransferMillis(pages.map { it.packet(rollback = false) }, timing)
        }
        if (eeprom.isNotEmpty()) {
            if (pages.isNotEmpty()) {
                val unlock = GekkoBootReply(MemoryArea.EEPROM.unlock)
                millis += (exchangeNanos(unlock, unlock.request(password = password(MemoryArea.EEPROM)), timing) +
                    999_999) / 1_000_000
            }
            millis += vkpReadPlan(eeprom, geometry).sumOf { estimateReadMillis(it, timing) }
            millis += eeprom.sumOf { eepromPacketMillis(it.packet(rollback = false), timing, write = true) }
        }
        return millis
    }

    fun previewMillis(spans: List<FlashBlock>, timing: TransmissionSettings, password: String): Long =
        openingMillis(openCommands, timing, password) + previewFlashTransferMillis(spans, timing)

    private fun previewFlashTransferMillis(spans: List<FlashBlock>, timing: TransmissionSettings): Long {
        val geometry = FlashGeometry.indigo17
        val size = geometry.pageSize
        val header = geometry.headerAddress
        val boot = geometry.bootAddress
        val first = spans.firstOrNull { it.address < size }
        val second = spans.firstOrNull { it.address / size == 1 }
        val initial = buildList {
            add(GekkoBootReply(GekkoBootCommand.FLASH_READ, boot, 8))
            add(GekkoBootReply(GekkoBootCommand.FLASH_READ, header, size))
            add(GekkoBootReply(GekkoBootCommand.FLASH_READ, count = 2))
            // The factory entry point is 0x0118 and the exact target may be set by the HEX.
            add(GekkoBootReply(GekkoBootCommand.FLASH_READ, 0x0118, 2))
            if (first != null) {
                if (first.data.size != size) add(GekkoBootReply(GekkoBootCommand.FLASH_READ, 0, size))
                if (second?.data?.size != size) add(GekkoBootReply(GekkoBootCommand.FLASH_READ, size, size))
            }
        }
        val readMillis = initial.sumOf { estimateReadMillis(it, timing) }
        val protected = FlashWritePacket(header, ByteArray(size), true)
        val auxiliary = if (first != null) {
            listOf(FlashWritePacket(size, ByteArray(size), true), FlashWritePacket(0, ByteArray(size), true),
                FlashWritePacket(size, ByteArray(size), true))
        } else emptyList()
        val bulk = packFlashSpans(spans.filter { first == null || it.address >= size * 2 }, geometry)
            .map { FlashWritePacket(it.address, it.data, false) }
        return readMillis + (listOf(protected, protected) + auxiliary + bulk).sumOf { estimateMillis(it, timing) }
    }
}
