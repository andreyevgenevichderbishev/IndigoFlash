package com.example.indigoflash

import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun memoryDelta(file: List<FlashBlock>, current: List<FlashBlock>, area: MemoryArea): List<FlashBlock> {
    val observed = mutableMapOf<Int, Byte>()
    for (block in current) for (offset in block.data.indices) observed[block.address + offset] = block.data[offset]
    return buildList {
        for (block in file) {
            val start = block.address
            val changed = block.data.indices.filter { block.data[it] != checkNotNull(observed[start + it]) }
            if (changed.isEmpty()) continue
            if (area == MemoryArea.FLASH) {
                val first = start + changed.first()
                val last = start + changed.last()
                // A Flash patch at the reset vector must carry the whole RJMP instruction.
                val from = if (first < 2) 0 else first
                val until = if (first < 2) maxOf(2, last + 1) else last + 1
                add(FlashBlock(from, ByteArray(until - from) { offset ->
                    val address = from + offset
                    block.data.getOrNull(address - start) ?: checkNotNull(observed[address])
                }))
            } else {
                var first = changed.first()
                var previous = first
                for (offset in changed.drop(1)) {
                    if (offset != previous + 1) {
                        add(FlashBlock(start + first, block.data.copyOfRange(first, previous + 1)))
                        first = offset
                    }
                    previous = offset
                }
                add(FlashBlock(start + first, block.data.copyOfRange(first, previous + 1)))
            }
        }
    }
}

internal fun readMemoryBackup(
    exchange: BootExchange, flashPassword: String, eepromPassword: String, areas: Set<MemoryArea>, journal: FlashJournal,
): Map<String, String> {
    require(flashPassword.isNotEmpty() && eepromPassword.isNotEmpty() && areas.isNotEmpty())
    val flash = GekkoFlashLink(exchange, flashPassword, MemoryArea.FLASH)
    val eeprom = GekkoFlashLink(exchange, eepromPassword, MemoryArea.EEPROM)
    // Keep both unlocks in the same optical session, regardless of which areas will be copied.
    flash.unlock()
    eeprom.unlock()
    val info = flash.deviceInfo()
    val geometry = info.geometry
    return buildMap {
        if (MemoryArea.FLASH in areas) {
            val source = FlashSource(listOf(FlashBlock(0, ByteArray(geometry.headerAddress))))
            put("indigo-flash.hex", IntelHex.encode(VerifiedFlash(flash, journal).backup(source, geometry = geometry)))
        }
        if (MemoryArea.EEPROM in areas) {
            val source = listOf(FlashBlock(0, ByteArray(INDIGO_EEPROM_SIZE)))
            val data = EepromTransfer(eeprom).run(source, write = false, onPlan = {}, onDone = { _, _ -> },
                retry = { false }, info = info)
            put("indigo-eeprom.eep", IntelHex.encode(data))
        }
    }
}

internal fun writeMemoryBackup(output: OutputStream, files: Map<String, String>) {
    ZipOutputStream(output).use { archive ->
        for ((name, contents) in files) {
            archive.putNextEntry(ZipEntry(name))
            archive.write(contents.toByteArray(Charsets.US_ASCII))
            archive.closeEntry()
        }
    }
}
