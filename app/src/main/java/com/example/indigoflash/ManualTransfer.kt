package com.example.indigoflash

internal fun manualPackets(blocks: List<FlashBlock>, area: MemoryArea): List<FlashBlock> {
    val geometry = FlashGeometry.indigo17
    if (area == MemoryArea.EEPROM) return eepromPackets(blocks, buffer = geometry.pageSize)
    val pages = IntelHex.pageSpans(blocks, geometry)
    if (pages.first().address < geometry.pageSize) throw InvalidFlashData(R.string.manual_page_zero)
    return pages
}

internal class ManualTransfer(
    private val area: MemoryArea,
    private val password: String,
    private val transmit: (GekkoBootReply, String) -> Unit,
    private val onStep: (Step) -> Unit = {},
    private val confirm: (Step) -> Boolean,
) {
    sealed interface Step {
        data object Unlock : Step
        data class Write(val index: Int, val total: Int, val packet: FlashBlock) : Step
    }

    fun run(packets: List<FlashBlock>) {
        val unlock = GekkoBootReply(area.unlock)
        send(Step.Unlock, unlock, unlock.request(password = password))
        for ((index, packet) in packets.withIndex()) {
            val write = GekkoBootReply(area.write, packet.address, packet.data.size)
            send(Step.Write(index, packets.size, packet), write, write.request(packet.data))
        }
    }

    private fun send(step: Step, command: GekkoBootReply, request: String) {
        do {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            onStep(step)
            transmit(command, request)
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
        } while (!confirm(step))
    }
}
