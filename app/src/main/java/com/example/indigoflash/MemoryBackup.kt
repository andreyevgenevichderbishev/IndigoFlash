package com.example.indigoflash

import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class MemoryDelta(val apply: List<FlashBlock>, val rollback: List<FlashBlock>)

internal fun memoryDelta(file: List<FlashBlock>, current: List<FlashBlock>, area: MemoryArea): MemoryDelta {
    val observed = mutableMapOf<Int, Byte>()
    for (block in current) for (offset in block.data.indices) observed[block.address + offset] = block.data[offset]
    val apply = mutableListOf<FlashBlock>()
    val rollback = mutableListOf<FlashBlock>()
    for (block in file) {
        val start = block.address
        val changed = block.data.indices.filter { block.data[it] != observed.getValue(start + it) }
        if (changed.isEmpty()) continue
        fun addRange(from: Int, until: Int) {
            val previous = ByteArray(until - from) { observed.getValue(from + it) }
            val target = ByteArray(previous.size) { block.data.getOrNull(from + it - start) ?: previous[it] }
            apply += FlashBlock(from, target)
            rollback += FlashBlock(from, previous)
        }
        if (area == MemoryArea.FLASH) {
            val first = start + changed.first()
            val end = start + changed.last() + 1
            // A Flash patch at the reset vector must carry the whole RJMP instruction.
            if (first < 2) addRange(0, maxOf(2, end)) else addRange(first, end)
        } else {
            var first = changed.first()
            var previous = first
            for (offset in changed.drop(1)) {
                if (offset != previous + 1) {
                    addRange(start + first, start + previous + 1)
                    first = offset
                }
                previous = offset
            }
            addRange(start + first, start + previous + 1)
        }
    }
    return MemoryDelta(apply, rollback)
}

internal fun readMemoryBackup(
    exchange: BootExchange, flashPassword: String, eepromPassword: String, areas: Set<MemoryArea>,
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
            val snapshot = ByteArray(geometry.flashSize)
            val packetSize = minOf(geometry.packetSize, 128)
            for (address in snapshot.indices step packetSize) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val count = minOf(packetSize, snapshot.size - address)
                flash.readReliable(address, count).copyInto(snapshot, address)
            }

            val entry = snapshot.word(geometry.headerAddress + 2)
            if (entry in 1 until geometry.headerAddress / 2) {
                val application = snapshot.copyOf(geometry.headerAddress)
                application.setWord(0, rjmp(0, entry * 2))
                put("indigo-flash.hex", IntelHex.encode(listOf(FlashBlock(0, application))))
            }
            put("indigo-flash-full.hex", IntelHex.encode(listOf(FlashBlock(0, snapshot))))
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
