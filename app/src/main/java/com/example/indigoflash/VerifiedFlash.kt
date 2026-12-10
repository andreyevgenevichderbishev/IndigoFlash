package com.example.indigoflash

internal data class FlashSource(val blocks: List<FlashBlock>)
internal data class FlashWritePacket(val address: Int, val data: ByteArray, val readBack: Boolean)
internal class FlashPacketFailure(val address: Int, val unreadable: Boolean, cause: Throwable? = null) :
    IllegalStateException("Could not confirm Flash packet at 0x${address.toString(16)}", cause)
internal class RecoveryPagesMismatch : IllegalArgumentException("Recovery HEX must contain all affected pages in full")

internal data class FlashRecovery(
    val geometry: FlashGeometry,
    val bootPrefix: ByteArray,
    val header: ByteArray,
    val pages: List<FlashBlock>,
    val secondPage: ByteArray?,
)

internal interface FlashJournal {
    fun load(): FlashRecovery?
    fun save(recovery: FlashRecovery)
    fun clear()
}

internal fun packFlashSpans(spans: List<FlashBlock>, geometry: FlashGeometry): List<FlashBlock> {
    val packets = mutableListOf<FlashBlock>()
    for (span in spans) {
        val previous = packets.lastOrNull()
        if (previous != null && previous.address + previous.data.size == span.address &&
            previous.data.size + span.data.size <= geometry.packetSize &&
            (span.address + span.data.lastIndex) / geometry.pageSize - previous.address / geometry.pageSize <
            geometry.packetSize / geometry.pageSize) {
            packets[packets.lastIndex] = FlashBlock(previous.address, previous.data + span.data)
        } else packets += span
    }
    return packets
}

internal fun requireRecoveryPages(spans: List<FlashBlock>, recovery: FlashRecovery) {
    val size = recovery.geometry.pageSize
    if (spans.any { it.address % size != 0 || it.data.size != size } ||
        spans.map { it.address } != recovery.pages.map { it.address / size * size }
    ) throw RecoveryPagesMismatch()
}

internal fun planBackupReads(source: FlashSource, geometry: FlashGeometry): List<GekkoBootReply> {
    val size = geometry.pageSize
    val pages = IntelHex.pageSpans(source.blocks, geometry)
        .map { FlashBlock(it.address / size * size, ByteArray(size)) }
    return buildList {
        if (pages.first().address == 0) add(GekkoBootReply(GekkoBootCommand.FLASH_READ, geometry.headerAddress + 2, 2))
        for (packet in packFlashSpans(pages, geometry)) {
            add(GekkoBootReply(GekkoBootCommand.FLASH_READ, packet.address, packet.data.size))
        }
    }
}

internal class VerifiedFlash(
    private val link: GekkoFlashLink,
    private val journal: FlashJournal,
    private val retry: (FlashPacketFailure) -> Boolean = { false },
    private val progress: (Step) -> Unit = {},
) {
    sealed interface Step {
        data object Identify : Step
        data object Prepare : Step
        data object DisableEntry : Step
        data object PrepareSecondPage : Step
        data class Write(val address: Int, val pages: Int) : Step
        data class Plan(val geometry: FlashGeometry, val packets: List<FlashWritePacket>) : Step
        data class PacketStarted(val index: Int) : Step
        data class ConfirmedByRead(val address: Int, val bytes: Int) : Step
        data class Verified(val done: Int, val total: Int, val packetsDone: Int = 0, val bytes: Int = 0) : Step
        data object EnableEntry : Step
    }

    private data class PlannedWrite(val stage: Step, val packet: FlashWritePacket, val pages: Int)

    fun backup(
        source: FlashSource,
        onPlan: (FlashGeometry, List<GekkoBootReply>, Int) -> Unit = { _, _, _ -> },
        onReadStart: (Int) -> Unit = {},
        onRead: (Int, Int) -> Unit = { _, _ -> },
        geometry: FlashGeometry = link.connect(),
    ): List<FlashBlock> {
        val size = geometry.pageSize
        val plan = planBackupReads(source, geometry)
        onPlan(geometry, plan, plan.sumOf { it.count / size })
        val captured = mutableListOf<FlashBlock>()
        var resetVector: Int? = null
        for ((index, packet) in plan.withIndex()) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            onReadStart(index)
            val data = read(packet.address, packet.count)
            if (packet.count == 2) {
                val entry = data.word()
                if (entry !in 1 until geometry.headerAddress / 2) throw InvalidFlashData(R.string.flash_invalid_entry)
                resetVector = rjmp(0, entry * 2)
            } else {
                if (packet.address == 0) data.setWord(0, checkNotNull(resetVector))
                for (offset in data.indices step size) {
                    captured += FlashBlock(packet.address + offset, data.copyOfRange(offset, offset + size))
                }
            }
            onRead(index, captured.size)
        }
        return captured
    }

    fun run(source: FlashSource?, connectedGeometry: FlashGeometry? = null) {
        val pending = journal.load()
        if (source == null && pending == null) throw InvalidFlashData(R.string.flash_no_resume)
        progress(Step.Identify)
        val geometry = connectedGeometry ?: link.connect()
        val bootPrefix = read(geometry.bootAddress, 8)
        if (bootPrefix.all { it == 0xff.toByte() }) throw InvalidFlashData(R.string.flash_missing_loader)
        val header = read(geometry.headerAddress, geometry.pageSize)
        val reset = rjmp(0, geometry.bootAddress)
        progress(Step.Prepare)
        if (pending != null) {
            if (pending.geometry != geometry || !pending.bootPrefix.contentEquals(bootPrefix) ||
                header.indices.drop(4).any { header[it] != pending.header[it] && header[it] != 0xff.toByte() }) {
                throw FlashStateFailure(R.string.flash_recovery_loader_mismatch)
            }
        } else {
            if (read(0, 2).word() != reset) throw FlashStateFailure(R.string.flash_reset_vector)
        }
        val recovery = if (source != null) {
            val spans = IntelHex.pageSpans(source.blocks, geometry)
            if (pending != null) requireRecoveryPages(spans, pending)
            prepare(spans, geometry, pending?.header ?: header, bootPrefix, pending?.secondPage).also(journal::save)
        } else checkNotNull(pending)

        val disabled = recovery.header.copyOf().apply { setWord(2, 0xffff) }
        val disableEntry = !header.contentEquals(disabled)
        val size = geometry.pageSize
        val first = recovery.pages.firstOrNull { it.address == 0 }
        val fallback = recovery.secondPage?.copyOf()?.apply {
            setWord(0, rjmp(geometry.pageSize, geometry.bootAddress))
        }
        val bulk = recovery.pages.filter { it.address != 0 && (first == null || it.address / size != 1) }
        val writes = buildList {
            fun add(stage: Step, address: Int, data: ByteArray, readBack: Boolean = true, pages: Int = 0) {
                add(PlannedWrite(stage, FlashWritePacket(address, data, readBack), pages))
            }
            if (disableEntry) add(Step.DisableEntry, geometry.headerAddress, disabled)
            if (fallback != null) {
                add(Step.PrepareSecondPage, geometry.pageSize, fallback)
            }
            if (first != null) add(Step.Write(0, 1), 0, first.data, pages = 1)
            for (block in packFlashSpans(bulk, geometry)) {
                val pages = (block.address + block.data.lastIndex) / size - block.address / size + 1
                add(Step.Write(block.address, pages), block.address, block.data, readBack = false, pages = pages)
            }
            if (recovery.secondPage != null) {
                val pages = if (recovery.pages.any { it.address / size == 1 }) 1 else 0
                add(Step.Write(size, 1), size, recovery.secondPage, pages = pages)
            }
            add(Step.EnableEntry, geometry.headerAddress, recovery.header)
        }
        progress(Step.Plan(geometry, writes.map { it.packet }))
        val total = writes.sumOf { it.pages }
        var completed = 0
        var bytes = 0
        progress(Step.Verified(0, total))
        for ((index, plan) in writes.withIndex()) {
            val (stage, packet, pages) = plan
            while (true) {
                progress(stage)
                progress(Step.PacketStarted(index))
                try {
                    if (link.writeVerified(packet)) progress(Step.ConfirmedByRead(packet.address, packet.data.size))
                    break
                } catch (error: FlashPacketFailure) {
                    if (!retry(error)) throw error
                }
            }
            completed += pages
            if (pages > 0) bytes += packet.data.size
            progress(Step.Verified(completed, total, index + 1, bytes))
        }
        journal.clear()
    }

    private fun prepare(
        spans: List<FlashBlock>,
        geometry: FlashGeometry,
        header: ByteArray,
        bootPrefix: ByteArray,
        savedSecondPage: ByteArray?,
    ): FlashRecovery {
        val size = geometry.pageSize
        val final = spans.associateBy { it.address / size * size }.toMutableMap()
        val first = final[0]
        if (first != null && first.address < 2 && (first.address != 0 || first.data.size < 2)) {
            throw InvalidFlashData(R.string.hex_incomplete_reset)
        }
        val entry = if (first?.address == 0) {
            val word = first.data.word()
            if (word and 0xf000 != 0xc000) throw InvalidFlashData(R.string.hex_reset_rjmp)
            val offset = (word and 0xfff).let { if (it >= 0x800) it - 0x1000 else it }
            Math.floorMod(1 + offset, geometry.flashSize / 2)
        } else header.word(2)
        if (entry !in 1 until geometry.headerAddress / 2) throw InvalidFlashData(R.string.flash_invalid_entry)
        val entryAddress = entry * 2
        val entrySpan = final[entryAddress / size * size]
        val entryOffset = if (entrySpan != null) entryAddress - entrySpan.address else -1
        val supplied = entrySpan?.data
        val entryBytes = if (supplied != null && entryOffset >= 0 && entryOffset + 1 < supplied.size) {
            supplied.copyOfRange(entryOffset, entryOffset + 2)
        } else read(entryAddress, 2).apply {
            for (i in indices) supplied?.getOrNull(entryOffset + i)?.let { this[i] = it }
        }
        if (entryBytes.word() == 0xffff) throw InvalidFlashData(R.string.flash_erased_entry)
        fun completePage(address: Int, block: FlashBlock?): ByteArray {
            if (block?.address == address && block.data.size == size) return block.data.copyOf()
            return read(address, size).apply { block?.data?.copyInto(this, block.address - address) }
        }
        val second = if (first != null) {
            final[0] = FlashBlock(0, completePage(0, first).apply { setWord(0, rjmp(0, geometry.bootAddress)) })
            if (final[size] == null && savedSecondPage != null) savedSecondPage.copyOf()
            else completePage(size, final[size])
        } else null
        val finalHeader = header.copyOf().apply {
            setWord(0, rjmp(geometry.headerAddress, geometry.bootAddress))
            setWord(2, entry)
        }
        return FlashRecovery(geometry, bootPrefix, finalHeader, final.values.sortedBy { it.address }, second)
    }

    private fun read(address: Int, count: Int) = link.readReliable(address, count)
}

internal fun rjmp(from: Int, to: Int): Int {
    val displacement = (to - from) / 2 - 1
    require(displacement in -2048..2047)
    return 0xc000 or (displacement and 0xfff)
}

internal fun ByteArray.word(offset: Int = 0) = (this[offset].toInt() and 255) or ((this[offset + 1].toInt() and 255) shl 8)

internal fun ByteArray.setWord(offset: Int, value: Int) {
    this[offset] = value.toByte()
    this[offset + 1] = (value ushr 8).toByte()
}

internal fun GekkoFlashLink.readReliable(address: Int, count: Int): ByteArray {
    try {
        if (count <= 128) return read(address, count)
    } catch (error: NoBootReply) {
        if (count <= 16) throw error
    }
    val half = count / 2
    return readReliable(address, half) + readReliable(address + half, count - half)
}

internal fun GekkoFlashLink.writeVerified(packet: FlashWritePacket): Boolean {
    val (address, data, readBack) = packet
    val acknowledged = try {
        write(address, data)
    } catch (_: NoBootReply) {
        false
    }
    if (acknowledged && !readBack) return false
    val actual = try {
        readReliable(address, data.size)
    } catch (error: NoBootReply) {
        throw FlashPacketFailure(address, unreadable = true, cause = error)
    } catch (error: FlashReadRejected) {
        throw FlashPacketFailure(address, unreadable = true, cause = error)
    }
    if (!actual.contentEquals(data)) throw FlashPacketFailure(address, unreadable = false)
    return !acknowledged
}
