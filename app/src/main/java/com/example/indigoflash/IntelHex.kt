package com.example.indigoflash

import java.io.Reader
import java.util.Locale

internal data class FlashBlock(val address: Int, val data: ByteArray)

internal class MultiplePageSpans(val page: Int) : IllegalArgumentException("More than one HEX span in page 0x${page.toString(16)}")

internal object IntelHex {
    fun pageSpans(blocks: List<FlashBlock>, geometry: FlashGeometry): List<FlashBlock> {
        require(blocks.isNotEmpty())
        val pageSize = geometry.pageSize
        val spans = linkedMapOf<Int, FlashBlock>()
        for (block in blocks.sortedBy { it.address }) {
            if (block.address !in 0 until geometry.headerAddress || block.data.isEmpty() ||
                block.data.size > geometry.headerAddress - block.address) {
                throw InvalidFlashData(R.string.hex_outside_flash)
            }
            var offset = 0
            while (offset < block.data.size) {
                val address = block.address + offset
                val page = address / pageSize * pageSize
                val size = minOf(page + pageSize - address, block.data.size - offset)
                val bytes = block.data.copyOfRange(offset, offset + size)
                val earlier = spans[page]
                if (earlier != null && earlier.address + earlier.data.size != address) throw MultiplePageSpans(page)
                spans[page] = if (earlier == null) FlashBlock(address, bytes)
                else FlashBlock(earlier.address, earlier.data + bytes)
                offset += size
            }
        }
        return spans.values.toList()
    }

    fun encode(blocks: List<FlashBlock>): String = buildString {
        for (block in blocks.sortedBy { it.address }) {
            for (offset in block.data.indices step 16) {
                val address = block.address + offset
                val bytes = block.data.copyOfRange(offset, minOf(offset + 16, block.data.size))
                val record = byteArrayOf(bytes.size.toByte(), (address ushr 8).toByte(), address.toByte(), 0) + bytes
                val checksum = (-record.sumOf { it.toInt() and 255 }).toByte()
                append(':')
                for (byte in record + checksum) append(String.format(Locale.ROOT, "%02X", byte.toInt() and 255))
                appendLine()
            }
        }
        appendLine(":00000001FF")
    }

    fun parse(input: Reader): List<FlashBlock> {
        val data = sortedMapOf<Int, Byte>()
        var base = 0L
        var ended = false
        input.buffered().lineSequence().forEachIndexed { index, raw ->
            val line = raw.trim().let { if (index == 0) it.removePrefix("\uFEFF") else it }
            if (line.isEmpty()) return@forEachIndexed
            fun checkRecord(valid: Boolean) {
                if (!valid) throw InvalidFlashData(R.string.hex_invalid_record, index + 1)
            }
            checkRecord(!ended && line.startsWith(':') && line.length in 11..521 && line.length % 2 == 1)
            val bytes = line.substring(1).chunked(2).map { pair ->
                checkRecord(pair.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' })
                pair.toInt(16)
            }
            val count = bytes[0]
            val offset = (bytes[1] shl 8) or bytes[2]
            checkRecord(bytes.size == count + 5 && (bytes.sum() and 255) == 0)
            when (bytes[3]) {
                0 -> {
                    val start = base + offset
                    checkRecord(offset + count <= 0x10000 && start + count <= 0x10000)
                    for (i in 0 until count) {
                        val value = bytes[4 + i].toByte()
                        val previous = data.putIfAbsent(start.toInt() + i, value)
                        checkRecord(previous == null || previous == value)
                    }
                }
                1 -> {
                    checkRecord(offset == 0 && count == 0)
                    ended = true
                }
                2, 4 -> {
                    checkRecord(offset == 0 && count == 2)
                    base = ((bytes[4] shl 8) or bytes[5]).toLong() shl (if (bytes[3] == 2) 4 else 16)
                }
                3, 5 -> checkRecord(offset == 0 && count == 4) // AVR starts via its reset instruction.
                else -> checkRecord(false)
            }
        }
        if (!ended || data.isEmpty()) throw InvalidFlashData(R.string.hex_missing_data_or_end)
        val blocks = mutableListOf<FlashBlock>()
        var start = -1
        val run = java.io.ByteArrayOutputStream()
        for ((address, value) in data) {
            if (start == -1 || address != start + run.size()) {
                if (start != -1) blocks += FlashBlock(start, run.toByteArray())
                start = address
                run.reset()
            }
            run.write(value.toInt())
        }
        blocks += FlashBlock(start, run.toByteArray())
        return blocks
    }
}
