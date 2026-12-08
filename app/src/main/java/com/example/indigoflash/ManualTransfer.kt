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

/** Transfer without camera or read-back: after each command the user watches the flashlight and repeats or goes on. */
internal class ManualTransfer(
    private val optical: BootExchange,
    private val area: MemoryArea,
    private val password: String,
    private val onStep: (Step) -> Unit = {},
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
            transmit()
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
        } while (!confirm(step))
    }
}

/** Sends commands with the torch only; manual mode never opens the camera, so there is no reply to return. */
internal class TorchOnlyExchange(context: android.content.Context, private val settings: TransmissionSettings) : BootExchange {
    private val torch = TorchHardware(context.applicationContext)
    private var first = true

    override fun exchange(request: String, reply: GekkoBootReply): List<Int> {
        require(settings.duration in FlashCalibration.supportedDuration) { "Flash timing must be 1–200 ms" }
        val wait = if (first) settings.preparation else FlashTiming.betweenPacketsNanos
        first = false
        torch.transmit(FlashCalibration.pulses(request, settings), System.nanoTime() + wait)
        return emptyList()
    }
}
