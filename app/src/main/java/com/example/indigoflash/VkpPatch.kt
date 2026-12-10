package com.example.indigoflash

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset

internal data class VkpChange(val address: Int, val old: ByteArray, val new: ByteArray,
    val memory: MemoryArea = MemoryArea.FLASH,
) {
    val end get() = address + old.size

    fun packet(rollback: Boolean) = FlashBlock(address, if (rollback) old else new)
}

internal enum class VkpState { INSTALLABLE, INSTALLED, DIFFERENT }

internal class VkpPatch(val header: String, val changes: List<VkpChange>) {
    fun pages(geometry: FlashGeometry): List<VkpChange> {
        val used = mutableSetOf<Int>()
        val size = geometry.pageSize
        val pages = buildList {
            for (change in changes.filter { it.memory == MemoryArea.FLASH }) {
                if (change.end > geometry.headerAddress) throw InvalidFlashData(R.string.hex_outside_flash)
                var address = change.address
                while (address < change.end) {
                    val page = address / size
                    if (!used.add(page)) throw InvalidFlashData(R.string.vkp_one_change_per_page, flashAddress(page * size))
                    val end = minOf(change.end, (page + 1) * size)
                    val from = address - change.address
                    val until = end - change.address
                    add(VkpChange(address, change.old.copyOfRange(from, until), change.new.copyOfRange(from, until)))
                    address = end
                }
            }
        }
        val first = pages.firstOrNull()
        if (first != null && (first.address == 1 || first.address == 0 && first.old.size < 2)) {
            throw InvalidFlashData(R.string.hex_incomplete_reset)
        }
        return pages
    }

    fun eeprom(size: Int = INDIGO_EEPROM_SIZE, buffer: Int = 128): List<VkpChange> = buildList {
        var previousEnd = 0
        for (change in changes.filter { it.memory == MemoryArea.EEPROM }) {
            if (change.end > size) throw InvalidFlashData(R.string.hex_outside_eeprom)
            if (change.address < previousEnd) throw InvalidFlashData(R.string.vkp_eeprom_overlap, flashAddress(change.address))
            previousEnd = change.end
            for (offset in change.old.indices step buffer) {
                val end = minOf(offset + buffer, change.old.size)
                add(VkpChange(change.address + offset, change.old.copyOfRange(offset, end),
                    change.new.copyOfRange(offset, end), MemoryArea.EEPROM))
            }
        }
    }
}

internal fun vkpReadPlan(changes: List<VkpChange>, geometry: FlashGeometry): List<GekkoBootReply> =
    buildList {
        if (changes.firstOrNull()?.let { it.memory == MemoryArea.FLASH && it.address == 0 } == true) {
            add(GekkoBootReply(GekkoBootCommand.FLASH_READ, geometry.headerAddress + 2, 2))
        }
        for (change in changes) add(GekkoBootReply(change.memory.read, change.address, change.old.size))
    }

internal fun readVkp(
    link: GekkoFlashLink, geometry: FlashGeometry, changes: List<VkpChange>,
    onReading: (Int, Boolean) -> Unit = { _, _ -> },
): List<FlashBlock> = buildList {
    var entry = 0
    vkpReadPlan(changes, geometry).forEachIndexed { index, request ->
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        onReading(index, false)
        val bytes = link.readReliable(request.address, request.count)
        if (request.command == GekkoBootCommand.FLASH_READ && request.address == geometry.headerAddress + 2) {
            entry = bytes.word()
            if (entry !in 1 until geometry.headerAddress / 2) throw InvalidFlashData(R.string.flash_invalid_entry)
        } else {
            if (request.command == GekkoBootCommand.FLASH_READ && request.address == 0) {
                bytes.setWord(0, rjmp(0, entry * 2))
            }
            add(FlashBlock(request.address, bytes))
        }
        onReading(index, true)
    }
}

internal fun vkpState(changes: List<VkpChange>, current: List<FlashBlock>): VkpState {
    check(changes.size == current.size)
    val pairs = changes.zip(current)
    check(pairs.all { (change, block) -> change.address == block.address })
    return when {
        pairs.all { (change, block) -> change.new.contentEquals(block.data) } -> VkpState.INSTALLED
        pairs.all { (change, block) -> change.old.contentEquals(block.data) } -> VkpState.INSTALLABLE
        else -> VkpState.DIFFERENT
    }
}

internal fun MemoryDelta.vkpRecovery(memory: MemoryArea): List<VkpChange> = apply.zip(rollback) { target, previous ->
    VkpChange(target.address, target.data, previous.data, memory)
}

internal object VkpFile {
    private const val maxBytes = 64 * 1024
    private val row = Regex("""([0-9a-fA-F]{1,8})\s*:\s*([0-9a-fA-F]+)(?:\s+([0-9a-fA-F]+))?""")
    private val shift = Regex("""([+-])([0-9a-fA-F]{1,8})""")
    private val pragma = Regex("""#pragma\s+(enable|disable)\s+old_equal_ff""", RegexOption.IGNORE_CASE)
    private val section = Regex("""(?:memory|память)\s*:\s*(.*)""", RegexOption.IGNORE_CASE)

    fun parse(input: InputStream): VkpPatch {
        val bytes = ByteArray(maxBytes + 1)
        var length = 0
        while (length < bytes.size) {
            val read = input.read(bytes, length, bytes.size - length)
            if (read < 0) break
            length += read
        }
        if (length > maxBytes) throw InvalidFlashData(R.string.vkp_too_large)
        val text = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, 0, length)).toString()
        } catch (_: CharacterCodingException) {
            String(bytes, 0, length, Charset.forName("windows-1251"))
        }
        return parse(text)
    }

    fun parse(text: String): VkpPatch {
        val header = mutableListOf<String>()
        val records = mutableListOf<VkpChange>()
        var offset = 0L
        var oldIsBlank = false
        var memory = MemoryArea.FLASH
        text.removePrefix("\uFEFF").lineSequence().forEachIndexed { index, raw ->
            val line = raw.substringBefore(';').trim()
            val number = index + 1
            if (line.isEmpty()) {
                if (';' in raw) {
                    val comment = raw.substringAfter(';').trim()
                    val label = section.matchEntire(comment)?.groupValues?.get(1)
                    if (label != null) {
                        memory = when (label.uppercase()) {
                            "FLASH" -> MemoryArea.FLASH
                            "EEPROM" -> MemoryArea.EEPROM
                            else -> throw InvalidFlashData(R.string.vkp_invalid_line, number)
                        }
                        offset = 0
                        oldIsBlank = false
                    } else if (records.isEmpty()) header += comment
                }
                return@forEachIndexed
            }
            shift.matchEntire(line)?.let {
                val magnitude = it.groupValues[2].toLong(16)
                offset = if (it.groupValues[1] == "-") -magnitude else magnitude
                return@forEachIndexed
            }
            pragma.matchEntire(line)?.let {
                oldIsBlank = it.groupValues[1].equals("enable", ignoreCase = true)
                return@forEachIndexed
            }
            val fields = row.matchEntire(line)?.groupValues ?: throw InvalidFlashData(R.string.vkp_invalid_line, number)
            val address = fields[1].toLong(16) + offset
            val single = fields[3].isEmpty()
            val to = if (single) fields[2] else fields[3]
            if (to.length % 2 != 0 || single != oldIsBlank || !single && fields[2].length != to.length ||
                address !in 0L..0xffffL || address + to.length / 2 > 0x10000L) {
                throw InvalidFlashData(R.string.vkp_invalid_line, number)
            }
            val new = hexBytes(to)
            val old = if (single) ByteArray(new.size) { 0xff.toByte() } else hexBytes(fields[2])
            records += VkpChange(address.toInt(), old, new, memory)
        }
        if (records.none { !it.old.contentEquals(it.new) }) {
            throw InvalidFlashData(R.string.vkp_no_changes)
        }
        return VkpPatch(header.joinToString("\n").trim(), records.sortedBy { it.address })
    }

    fun encode(header: String, changes: List<VkpChange>): String = buildString {
        for (line in header.lineSequence()) appendLine("; $line")
        for ((area, rows) in changes.groupBy { it.memory }) {
            appendLine("; Memory: ${if (area == MemoryArea.FLASH) "Flash" else "EEPROM"}")
            for (row in rows.sortedBy { it.address }) {
                appendLine("${flashAddress(row.address).removePrefix("0x")}: ${hex(row.old)} ${hex(row.new)}")
            }
        }
    }

    private fun hex(data: ByteArray): String = data.joinToString("") { "%02X".format(java.util.Locale.ROOT, it.toInt() and 255) }

    private fun hexBytes(text: String) = ByteArray(text.length / 2) { i -> text.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}
