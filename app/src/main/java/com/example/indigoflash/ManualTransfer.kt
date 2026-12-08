package com.example.indigoflash

/**
 * One transmission per Flash page, or per page-sized EEPROM chunk. Manual mode cannot read the header,
 * so it refuses the reset page that the verified mode rewrites to keep the loader reachable.
 */
internal fun manualPackets(
    blocks: List<FlashBlock>, area: MemoryArea, geometry: FlashGeometry = FlashGeometry.indigo17,
): List<FlashBlock> = if (area == MemoryArea.FLASH) {
    IntelHex.pageSpans(blocks, geometry).also { spans ->
        if (spans.any { it.address < geometry.pageSize }) throw InvalidFlashData(R.string.manual_page_zero)
    }
} else eepromPackets(blocks, buffer = geometry.pageSize)

/** Transfer without read-back: after each command the user decides whether to repeat it or go on. */
internal class ManualTransfer(
    private val optical: BootExchange,
    private val area: MemoryArea,
    private val password: String,
    private val onStep: (Step) -> Unit = {},
    private val onNoReply: (Step, Exception) -> Unit = { _, _ -> },
    /** Blocks until the user answers: true goes on, false repeats the same transmission. */
    private val confirm: (Step) -> Boolean,
) {
    sealed interface Step {
        data object Unlock : Step
        data class Write(val index: Int, val total: Int, val packet: FlashBlock) : Step
    }

    fun run(packets: List<FlashBlock>) {
        val unlock = GekkoBootReply(area.unlock)
        send(Step.Unlock) { optical.unlock(unlock.request(password = password), unlock) }
        for ((index, packet) in packets.withIndex()) {
            val expected = GekkoBootReply(area.write, packet.address, packet.data.size)
            send(Step.Write(index, packets.size, packet)) { optical.exchange(expected.request(packet.data), expected) }
        }
    }

    private fun send(step: Step, transmit: () -> Unit) {
        do {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            onStep(step)
            try {
                transmit()
            } catch (error: InterruptedException) {
                throw error
            } catch (error: TorchHardware.Unavailable) {
                throw error
            } catch (error: Exception) {
                // The camera only helps the user judge the reply; a missing reply is not a failure here.
                onNoReply(step, error)
            }
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
        } while (!confirm(step))
    }
}
