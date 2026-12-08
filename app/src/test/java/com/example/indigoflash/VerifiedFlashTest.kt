package com.example.indigoflash

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.Assert.assertThrows

class VerifiedFlashTest {
    private val header = 0x0c80
    private val page = 64
    private val boot = header + page

    @Test fun deltaUsesFileBytesAndKeepsFlashPageSpansAndResetWord() {
        val file = listOf(FlashBlock(0, byteArrayOf(5, 0xc0.toByte(), 1, 3, 4)))
        val current = listOf(FlashBlock(0, byteArrayOf(7, 0xc0.toByte(), 1, 9, 4)))
        val flash = memoryDelta(file, current, MemoryArea.FLASH).single()
        assertEquals(0, flash.address)
        assertArrayEquals(byteArrayOf(5, 0xc0.toByte(), 1, 3), flash.data)
        assertArrayEquals(byteArrayOf(5, 0xc0.toByte()), memoryDelta(
            listOf(FlashBlock(0, byteArrayOf(5))), current, MemoryArea.FLASH).single().data)
        val eeprom = memoryDelta(file, current, MemoryArea.EEPROM)
        assertEquals(listOf(0, 3), eeprom.map { it.address })
        assertArrayEquals(byteArrayOf(5), eeprom[0].data)
        assertArrayEquals(byteArrayOf(3), eeprom[1].data)
        assertEquals(emptyList<FlashBlock>(), memoryDelta(file, file, MemoryArea.FLASH))
    }

    @Test fun fullBackupRequiresBothUnlocksEvenForEepromOnly() {
        val lamp = Lamp()
        val keys = listOf(LegacyProtocol.stockFlashPassword, LegacyProtocol.stockEepromPassword)
        lamp.rejectEepromUnlock = true
        assertThrows(FlashStateFailure::class.java) {
            readMemoryBackup(lamp, keys[0], keys[1], setOf(MemoryArea.EEPROM), Journal())
        }
        assertEquals(listOf(GekkoBootCommand.FLASH_UNLOCK, GekkoBootCommand.EEPROM_UNLOCK), lamp.commands.map { it.command })

        lamp.rejectEepromUnlock = false
        lamp.commands.clear()
        val files = readMemoryBackup(lamp, keys[0], keys[1], setOf(MemoryArea.EEPROM), Journal())
        assertEquals(setOf("indigo-eeprom.eep"), files.keys)
        assertArrayEquals(lamp.eeprom, IntelHex.parse(files.getValue("indigo-eeprom.eep").reader()).single().data)
        assertEquals(0, lamp.commands.count { it.command == GekkoBootCommand.FLASH_READ })

        val both = readMemoryBackup(lamp, keys[0], keys[1], MemoryArea.entries.toSet(), Journal())
        val output = java.io.ByteArrayOutputStream()
        writeMemoryBackup(output, both)
        java.util.zip.ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            assertEquals("indigo-flash.hex", zip.nextEntry.name)
            val snapshot = IntelHex.parse(zip.readBytes().toString(Charsets.US_ASCII).reader()).single().data
            assertEquals(header, snapshot.size)
            assertArrayEquals(byteArrayOf(0x8b.toByte(), 0xc0.toByte()), snapshot.copyOf(2))
            assertEquals("indigo-eeprom.eep", zip.nextEntry.name)
        }
    }

    @Test fun eepromBackupAndWriteTouchOnlySelectedByteRanges() {
        val lamp = Lamp()
        val originalFlash = lamp.flash.copyOf()
        val blocks = listOf(FlashBlock(2, byteArrayOf(0x0f)), FlashBlock(6, byteArrayOf(9, 8)))
        val eeprom = EepromTransfer(GekkoFlashLink(lamp, area = MemoryArea.EEPROM))
        val captured = eeprom.run(blocks, write = false, {}, { _, _ -> }, { error("Unexpected retry") })
        assertEquals(listOf(2, 6), captured.map { it.address })
        assertArrayEquals(byteArrayOf(55), captured[0].data)
        assertArrayEquals(byteArrayOf(55, 55), captured[1].data)

        val recovered = mutableListOf<Int>()
        lamp.dropReplyAt = 2
        eeprom.run(blocks, write = true, {}, { packet, byRead -> if (byRead) recovered += packet.address },
            { error("A matching EEPROM packet must not be retried") })
        assertEquals(listOf(2), recovered)
        assertArrayEquals(byteArrayOf(55, 55, 0x0f, 55, 55, 55, 9, 8, 55), lamp.eeprom.copyOf(9))
        assertArrayEquals(originalFlash, lamp.flash)
        assertEquals(emptyList<GekkoBootReply>(), lamp.commands.filter { it.command in
            setOf(GekkoBootCommand.FLASH_UNLOCK, GekkoBootCommand.FLASH_READ, GekkoBootCommand.FLASH_WRITE) })
        assertEquals(listOf(128, 128), eepromPackets(listOf(FlashBlock(0, ByteArray(256)))).map { it.data.size })
        assertThrows(InvalidFlashData::class.java) { eepromPackets(listOf(FlashBlock(255, byteArrayOf(1, 2)))) }
    }

    @Test fun sparseHexIsSortedAndCoalescedAcrossExtendedAddressRecords() {
        val hex = listOf(
            record(2, 0, 0, 1),
            record(0, 0x15, 8, 9),
            record(4, 0, 0, 0),
            record(0, 0x24, 7),
            record(0, 3, 1, 2),
            record(5, 0, 0, 0, 0, 6),
            record(1, 0),
        ).joinToString("\n")
        val blocks = IntelHex.parse(hex.reader())
        assertEquals(listOf(3, 0x24), blocks.map { it.address })
        assertArrayEquals(byteArrayOf(1, 2), blocks[0].data)
        assertArrayEquals(byteArrayOf(7, 8, 9), blocks[1].data)
        val eof = record(1, 0)
        assertThrows(IllegalArgumentException::class.java) { IntelHex.parse(record(0, 1, 4).reader()) }
        assertThrows(IllegalArgumentException::class.java) { IntelHex.parse(":010001000400\n$eof".reader()) }
        assertThrows(IllegalArgumentException::class.java) {
            IntelHex.parse(listOf(record(0, 1, 4), record(0, 1, 5), eof).joinToString("\n").reader())
        }
    }

    @Test fun completePagesUseReportedBufferWithoutReadingOrdinaryPages() {
        val memory = Journal()
        val lamp = Lamp()
        val original = lamp.flash.clone()
        lamp.flash[header] = 0 // Damaged header vector, with reset at address zero still valid.
        val progress = mutableListOf<VerifiedFlash.Step.Verified>()
        val started = mutableListOf<Int>()
        val source = FlashSource(listOf(
            FlashBlock(0x80, original.copyOfRange(0x80, 0xc0).apply { this[3] = 11 }),
            FlashBlock(0xc0, original.copyOfRange(0xc0, 0x100).apply { this[5] = 22 }),
        ))
        VerifiedFlash(GekkoFlashLink(lamp), memory) { step ->
            if (step is VerifiedFlash.Step.Verified) progress += step
            if (step is VerifiedFlash.Step.PacketStarted) {
                assertEquals(step.index, lamp.writes.size)
                started += step.index
            }
        }.run(source)
        assertEquals(listOf(0, 1, 2), started)
        assertEquals(listOf(header to page, 0x80 to 128, header to page), lamp.writes)
        assertNoOrdinaryReads(lamp)
        val firstWrite = lamp.commands.indexOfFirst { it.command == GekkoBootCommand.FLASH_WRITE }
        assertEquals(listOf(header, header), lamp.commands.drop(firstWrite)
            .filter { it.command == GekkoBootCommand.FLASH_READ }.map { it.address })
        assertEquals(listOf(VerifiedFlash.Step.Verified(0, 2), VerifiedFlash.Step.Verified(0, 2, 1),
            VerifiedFlash.Step.Verified(2, 2, 2, 128), VerifiedFlash.Step.Verified(2, 2, 3, 128)), progress)
        original[0x83] = 11
        original[0xc5] = 22
        assertArrayEquals(original, lamp.flash)
        assertEquals(listOf(0xffff, 0x8c), lamp.headerEntries)
        assertNull(memory.load())
    }

    @Test fun usesOnePageWhenTheLoaderReportsOnePageOfPayload() {
        val lamp = Lamp(receiveBytes = 68)
        lamp.run(Journal(), FlashSource(listOf(FlashBlock(0x80, ByteArray(128) { 42 }))))
        assertEquals(listOf(header to page, 0x80 to page, 0xc0 to page, header to page), lamp.writes)
    }

    @Test fun writesOnlyTheSpecifiedRangesAndSkipsOrdinaryReadback() {
        val lamp = Lamp()
        val original = lamp.flash.clone()
        lamp.run(Journal(), FlashSource(listOf(FlashBlock(0xbd, byteArrayOf(1, 2, 3, 4, 5)),
            FlashBlock(0x10a, byteArrayOf(6, 7)))))
        assertEquals(listOf(header to page, 0xbd to 5, 0x10a to 2, header to page), lamp.writes)
        assertNoOrdinaryReads(lamp)
        byteArrayOf(1, 2, 3, 4, 5).copyInto(original, 0xbd)
        byteArrayOf(6, 7).copyInto(original, 0x10a)
        assertArrayEquals(original, lamp.flash)
    }

    @Test fun backsUpWholeAffectedPagesWithoutWritingAndRecoversTheOriginalResetInstruction() {
        val lamp = Lamp()
        val source = FlashSource(listOf(FlashBlock(3, byteArrayOf(42)), FlashBlock(0x83, byteArrayOf(23))))
        val progress = mutableListOf<Int>()
        val backup = VerifiedFlash(GekkoFlashLink(lamp), Journal()).backup(source,
            onPlan = { geometry, packets, pages ->
                assertEquals(FlashGeometry.indigo17, geometry)
                assertEquals(2, pages)
                assertEquals(listOf(header + 2 to 2, 0 to page, 0x80 to page), packets.map { it.address to it.count })
            },
            onRead = { _, done -> progress += done },
        )
        assertEquals(listOf(0, 1, 2), progress)
        assertEquals(listOf(0, 0x80), backup.map { it.address })
        assertArrayEquals(lamp.flash.copyOfRange(0, page).apply { this[0] = 0x8b.toByte(); this[1] = 0xc0.toByte() }, backup[0].data)
        assertArrayEquals(lamp.flash.copyOfRange(0x80, 0xc0), backup[1].data)
        val encoded = IntelHex.pageSpans(IntelHex.parse(IntelHex.encode(backup).reader()), FlashGeometry.indigo17)
        assertEquals(backup.map { it.address }, encoded.map { it.address })
        backup.zip(encoded).forEach { (original, decoded) -> assertArrayEquals(original.data, decoded.data) }
        assertEquals(emptyList<Pair<Int, Int>>(), lamp.writes)
    }

    @Test fun backupProgressOnlyCountsPagesAfterACompleteRead() {
        val lamp = Lamp()
        val source = FlashSource(listOf(FlashBlock(0x083, byteArrayOf(1)), FlashBlock(0x0c3, byteArrayOf(2))))
        val progress = mutableListOf<Int>()
        val backup = VerifiedFlash(GekkoFlashLink(lamp), Journal()).backup(source,
            onReadStart = { assertEquals(0, it); assertEquals(0, lamp.commands.count { cmd -> cmd.command == GekkoBootCommand.FLASH_READ }) },
            onRead = { _, done -> progress += done },
        )
        assertEquals(listOf(0x80, 0xc0), backup.map { it.address })
        assertEquals(listOf(2), progress)
        assertEquals(listOf(0x80 to 128), lamp.commands.filter { it.command == GekkoBootCommand.FLASH_READ }.map { it.address to it.count })
    }

    @Test fun mapsOnlyTouchedPagesAndKeepsARepeatedPagePendingUntilItsFinalPacket() {
        val map = FlashPageProgress(FlashGeometry.indigo17, listOf(0xc80..0xcbf, 0x98a..0x9ff, 0xc80..0xcbf))
        val headerPage = header / page
        val first = 0x980 / page
        val untouched = first - 1
        assertEquals(64, map.pageCount)
        assertEquals(FlashPageProgress.State.OUTSIDE_PLAN, map.state(untouched))
        assertEquals(FlashPageProgress.State.WAITING, map.state(first))
        map.begin(0)
        assertEquals(FlashPageProgress.State.ACTIVE, map.state(headerPage))
        map.finish(0)
        assertEquals(FlashPageProgress.State.WAITING, map.state(headerPage))
        map.begin(1)
        assertEquals(FlashPageProgress.State.ACTIVE, map.state(first))
        assertEquals(FlashPageProgress.State.ACTIVE, map.state(first + 1))
        map.pause()
        assertEquals(FlashPageProgress.State.WAITING, map.state(first))
        map.begin(1)
        map.finish(1)
        assertEquals(FlashPageProgress.State.DONE, map.state(first))
        assertEquals(FlashPageProgress.State.DONE, map.state(first + 1))
        map.begin(2)
        map.finish(2)
        assertEquals(FlashPageProgress.State.DONE, map.state(headerPage))
        assertEquals(FlashPageProgress.State.OUTSIDE_PLAN, map.state(untouched))
    }

    @Test fun readsTheDeviceParametersWithoutUnlockingFlash() {
        val lamp = Lamp()
        assertEquals(FlashGeometry.indigo17, GekkoFlashLink(lamp).deviceInfo().geometry)
        assertEquals(listOf(GekkoBootCommand.BOOT_INFO, GekkoBootCommand.MCU_INFO), lamp.commands.map { it.command })
    }

    @Test fun usesAFullRecoveryHexIfTheOriginalWriteIsPending() {
        val lamp = Lamp()
        val original = lamp.flash.clone()
        val journal = Journal()
        val source = FlashSource(listOf(FlashBlock(0, resetPage(4)), FlashBlock(0x83, byteArrayOf(23))))
        val backup = VerifiedFlash(GekkoFlashLink(lamp), journal).backup(source)
        lamp.interruptAt = 0
        assertThrows(InterruptedException::class.java) { lamp.run(journal, source) }
        assertThrows(RecoveryPagesMismatch::class.java) { lamp.run(journal, FlashSource(backup.take(1))) }
        assertEquals(0xc63f, lamp.word(page))
        lamp.run(journal, FlashSource(backup))
        assertArrayEquals(original, lamp.flash)
        assertNull(journal.load())
    }

    @Test fun protectsPageZeroAndRestoresTheSecondPageEvenWhenHexOmitsIt() {
        val lamp = Lamp()
        val second = lamp.flash.copyOfRange(page, 2 * page)
        lamp.run(Journal(), FlashSource(listOf(FlashBlock(0, resetPage(4)))))
        assertEquals(listOf(header, page, 0, page, header), lamp.writes.map { it.first })
        val firstWrite = lamp.commands.indexOfFirst { it.command == GekkoBootCommand.FLASH_WRITE }
        assertEquals(listOf(header, page, 0, page, header), lamp.commands.drop(firstWrite)
            .filter { it.command == GekkoBootCommand.FLASH_READ }.map { it.address })
        assertEquals(0xc65f, lamp.word(0))
        assertEquals(0x100, lamp.word(header + 2))
        assertArrayEquals(second, lamp.flash.copyOfRange(page, 2 * page))
        assertEquals(listOf(0xffff, 0x100), lamp.headerEntries)
    }

    @Test fun interruptedPageZeroResumesUsingTheSavedSecondPage() {
        val lamp = Lamp()
        val journal = Journal()
        lamp.interruptAt = 0
        val second = lamp.flash.copyOfRange(page, 2 * page).apply { this[9] = 66 }
        val source = FlashSource(listOf(
            FlashBlock(0, resetPage(8)),
            FlashBlock(page, second),
        ))
        assertThrows(InterruptedException::class.java) { lamp.run(journal, source) }
        assertEquals(0xffff, lamp.word(header + 2))
        assertEquals(0xc63f, lamp.word(page))
        assertEquals(0xffff, lamp.word(0))
        assertNotNull(journal.load())
        lamp.run(journal, null)
        assertEquals(listOf(header, page, 0, page, 0, page, header), lamp.writes.map { it.first })
        assertEquals(0xc65f, lamp.word(0))
        assertEquals(0x100, lamp.word(header + 2))
        assertArrayEquals(second, lamp.flash.copyOfRange(page, 2 * page))
        assertNull(journal.load())
    }

    @Test fun continuesWithoutRewritingWhenLostReplyIsConfirmedByReadingTheWholePacket() {
        val lamp = Lamp()
        val journal = Journal()
        lamp.dropReplyAt = 0x80
        val source = FlashSource(listOf(FlashBlock(0x80, ByteArray(128) { 10 })))
        val confirms = mutableListOf<VerifiedFlash.Step.ConfirmedByRead>()
        VerifiedFlash(GekkoFlashLink(lamp), journal, retry = { error("A matching packet must not be retried") }) { step ->
            if (step is VerifiedFlash.Step.ConfirmedByRead) confirms += step
        }.run(source)
        assertEquals(listOf(header to page, 0x80 to 128, header to page), lamp.writes)
        assertEquals(listOf(VerifiedFlash.Step.ConfirmedByRead(0x80, 128)), confirms)
        assertEquals(listOf(GekkoBootReply(GekkoBootCommand.FLASH_READ, 0x80, 128)),
            lamp.commands.filter { it.command == GekkoBootCommand.FLASH_READ && it.address == 0x80 })
        assertEquals(0x8c, lamp.word(header + 2))
        assertNull(journal.load())
    }

    @Test fun offersRetryForAMismatchedPacketAndResendsOnlyThatPacket() {
        val lamp = Lamp()
        val journal = Journal()
        lamp.dropReplyAt = 0x140
        lamp.corruptAt = 0x150
        val source = FlashSource(listOf(FlashBlock(0x80, ByteArray(64) { 10 }), FlashBlock(0x140, ByteArray(64) { 20 })))
        val failures = mutableListOf<FlashPacketFailure>()
        VerifiedFlash(GekkoFlashLink(lamp), journal, retry = { failure ->
            failures += failure
            assertEquals(0xffff, lamp.word(header + 2))
            assertNotNull(journal.load())
            lamp.dropReplyAt = null
            true
        }).run(source)
        assertEquals(false, failures.single().unreadable)
        assertEquals(0x140, failures.single().address)
        assertEquals(listOf(header, 0x80, 0x140, 0x140, header), lamp.writes.map { it.first })
        assertEquals(listOf(0x140), lamp.commands.filter {
            it.command == GekkoBootCommand.FLASH_READ && it.address in setOf(0x80, 0x140)
        }.map { it.address })
        assertEquals(20.toByte(), lamp.flash[0x150])
        assertEquals(0x8c, lamp.word(header + 2))
        assertNull(journal.load())
    }

    @Test fun keepsEntryDisabledWhenTheUnconfirmedPacketCannotBeReadAndUserStops() {
        val lamp = Lamp()
        val journal = Journal()
        lamp.dropReplyAt = 0x80
        lamp.rejectReadAt = 0x80
        val failure = assertThrows(FlashPacketFailure::class.java) {
            VerifiedFlash(GekkoFlashLink(lamp), journal, retry = { false })
                .run(FlashSource(listOf(FlashBlock(0x80, ByteArray(64) { 10 }))))
        }
        assertEquals(true, failure.unreadable)
        assertEquals(0x80, failure.address)
        assertEquals(listOf(header, 0x80), lamp.writes.map { it.first })
        assertEquals(0xffff, lamp.word(header + 2))
        assertNotNull(journal.load())
    }

    @Test fun mismatchedBootHeaderReadbackStopsBeforeOrdinaryPagesAreSent() {
        val lamp = Lamp()
        val journal = Journal()
        lamp.corruptAt = header
        val source = FlashSource(listOf(FlashBlock(0x80, ByteArray(128) { 42 })))
        assertThrows(FlashPacketFailure::class.java) { lamp.run(journal, source) }
        assertEquals(0xffff, lamp.word(header + 2))
        assertEquals(listOf(header to page), lamp.writes)
        assertNoOrdinaryReads(lamp)
    }

    @Test fun negativeWriteConfirmationStopsBeforeEnablingEntry() {
        val lamp = Lamp()
        val journal = Journal()
        lamp.rejectAt = 0x80
        val source = FlashSource(listOf(FlashBlock(0x80, ByteArray(64) { 42 })))
        val failure = assertThrows(FlashPacketFailure::class.java) { lamp.run(journal, source) }
        assertEquals(listOf(header, 0x80), lamp.writes.map { it.first })
        assertEquals(GekkoBootReply(GekkoBootCommand.FLASH_READ, 0x80, 64), lamp.commands.last())
        assertEquals(false, failure.unreadable)
        assertEquals(0xffff, lamp.word(header + 2))
        assertNotNull(journal.load())
    }

    @Test fun invalidTargetOrFlashRangeOrResetIsRejectedBeforeWriting() {
        val validPatch = FlashSource(listOf(FlashBlock(0x80, ByteArray(page) { 3 })))
        val wrongMcu = Lamp(correctMcu = false)
        assertThrows(IllegalStateException::class.java) { wrongMcu.run(Journal(), validPatch) }
        assertEquals(emptyList<Pair<Int, Int>>(), wrongMcu.writes)
        val lamp = Lamp()
        for (block in listOf(
            FlashBlock(header, ByteArray(page) { 1 }),
            FlashBlock(1, byteArrayOf(1)),
            FlashBlock(0, ByteArray(page) { 1 }),
            FlashBlock(0, resetPage(4).apply { this[0] = 0x5f; this[1] = 0xc6.toByte() }),
        )) {
            assertThrows(IllegalArgumentException::class.java) { lamp.run(Journal(), FlashSource(listOf(block))) }
            assertEquals(emptyList<Pair<Int, Int>>(), lamp.writes)
        }
        assertThrows(MultiplePageSpans::class.java) {
            lamp.run(Journal(), FlashSource(listOf(FlashBlock(0x83, byteArrayOf(1)), FlashBlock(0x85, byteArrayOf(2)))))
        }
        assertEquals(emptyList<Pair<Int, Int>>(), lamp.writes)
    }

    private fun resetPage(value: Byte): ByteArray = ByteArray(page) { 99 }.apply {
        this[0] = 0xff.toByte()
        this[1] = 0xc0.toByte()
        this[2] = value
    }

    private fun assertNoOrdinaryReads(lamp: Lamp) {
        assertEquals(emptyList<GekkoBootReply>(), lamp.commands.filter {
            it.command == GekkoBootCommand.FLASH_READ && it.address in 0x80..0xff
        })
    }

    private class Journal : FlashJournal {
        private var data: FlashRecovery? = null
        override fun load() = data
        override fun save(recovery: FlashRecovery) { data = recovery }
        override fun clear() { data = null }
    }

    private inner class Lamp(receiveBytes: Int = 132, correctMcu: Boolean = true) : BootExchange {
        val eeprom = ByteArray(256) { 55 }
        val flash = ByteArray(4096) { 99 }.apply {
            this[0] = 0x5f
            this[1] = 0xc6.toByte()
            this[header] = 0x1f
            this[header + 1] = 0xc0.toByte()
            this[header + 2] = 0x8c.toByte()
            this[header + 3] = 0
        }
        var dropReplyAt: Int? = null
        var rejectEepromUnlock = false
        var rejectAt: Int? = null
        var rejectReadAt: Int? = null
        var corruptAt: Int? = null
        var interruptAt: Int? = null
        val writes = mutableListOf<Pair<Int, Int>>()
        val commands = mutableListOf<GekkoBootReply>()
        val headerEntries = mutableListOf<Int>()
        private val bootInfo = listOf(0x54, 0x46, 0x42, 0, 0x11, 0x5b, 0x2b, 0x1e, 0x92, 0x07, 64, receiveBytes, 0x80, 0x0c, 0, 1)
        private val mcuInfo = listOf(0x42, 0xfc, 0xfe, 0xde, 0x1e, 0xb1, 0x92, 0, if (correctMcu) 7 else 5)

        fun run(journal: Journal, source: FlashSource?) = VerifiedFlash(GekkoFlashLink(this), journal).run(source)

        override fun exchange(request: String, reply: GekkoBootReply): List<Int> {
            val wire = request.split(' ').map { it.substring(1, 9).reversed().toInt(2) }
            assertEquals(0, wire.sum() and 255)
            assertEquals(reply.command.code, wire[1])
            commands += reply
            val body = when (reply.command) {
                GekkoBootCommand.FLASH_UNLOCK -> listOf(0x55)
                GekkoBootCommand.EEPROM_UNLOCK -> {
                    assertEquals(LegacyProtocol.stockEepromPassword, wire.subList(2, wire.lastIndex).map { it.toChar() }.joinToString(""))
                    listOf(if (rejectEepromUnlock) 0 else 0x55)
                }
                GekkoBootCommand.EEPROM_READ -> {
                    assertEquals(reply.address, wire[2] or (wire[3] shl 8))
                    assertEquals(reply.count, wire[4])
                    wire.subList(2, 4) + eeprom.copyOfRange(reply.address, reply.address + reply.count).map { it.toInt() and 255 }
                }
                GekkoBootCommand.EEPROM_WRITE -> {
                    assertEquals(reply.address, wire[2] or (wire[3] shl 8))
                    wire.subList(4, wire.lastIndex).map(Int::toByte).toByteArray().copyInto(eeprom, reply.address)
                    if (dropReplyAt == reply.address) return emptyList()
                    listOf(reply.count)
                }
                GekkoBootCommand.BOOT_INFO -> bootInfo
                GekkoBootCommand.MCU_INFO -> mcuInfo
                GekkoBootCommand.FLASH_READ -> {
                    assertEquals(reply.address, wire[2] or (wire[3] shl 8))
                    assertEquals(reply.count, wire[4])
                    if (reply.address == rejectReadAt) listOf(0)
                    else wire.subList(2, 4) + flash.copyOfRange(reply.address, reply.address + reply.count).map { it.toInt() and 255 }
                }
                GekkoBootCommand.FLASH_WRITE -> {
                    val address = reply.address
                    assertEquals(address, wire[2] or (wire[3] shl 8))
                    writes += address to reply.count
                    if (address == rejectAt) {
                        val denied = listOf(reply.command.replyId, 0)
                        return denied + (-denied.sum() and 255)
                    }
                    if (address != header) assertEquals(0xffff, word(header + 2))
                    if (address == 0) assertEquals(0xc63f, word(page))
                    if (address == interruptAt) {
                        interruptAt = null
                        flash.fill(0xff.toByte(), address, address + reply.count)
                        throw InterruptedException()
                    }
                    wire.subList(4, wire.lastIndex).map(Int::toByte).toByteArray().copyInto(flash, address)
                    if (address == 0) {
                        flash[0] = 0x5f
                        flash[1] = 0xc6.toByte()
                    }
                    if (address == header) headerEntries += word(header + 2)
                    corruptAt?.takeIf { it in address until address + reply.count }?.let {
                        flash[it] = 111
                        corruptAt = null
                    }
                    if (dropReplyAt == address) return emptyList()
                    listOf(reply.count)
                }
            }
            val frame = listOf(reply.command.replyId) + body
            return frame + (-frame.sum() and 255)
        }

        fun word(at: Int) = (flash[at].toInt() and 255) or ((flash[at + 1].toInt() and 255) shl 8)
    }

    private fun record(type: Int, address: Int, vararg data: Int): String {
        val bytes = listOf(data.size, address ushr 8, address and 255, type) + data.toList()
        return ":" + (bytes + (-bytes.sum() and 255)).joinToString("") { "%02X".format(it) }
    }
}
