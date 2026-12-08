package com.example.indigoflash

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ManualTransferTest {
    @Test fun flashGoesOnePagePerTransmissionAndRefusesResetPage() {
        val packets = manualPackets(listOf(FlashBlock(0x7f0, ByteArray(0x90) { it.toByte() })), MemoryArea.FLASH)
        assertEquals(listOf(0x7f0, 0x800, 0x840), packets.map { it.address })
        assertEquals(listOf(0x10, 0x40, 0x40), packets.map { it.data.size })
        val failure = assertThrows(InvalidFlashData::class.java) {
            manualPackets(listOf(FlashBlock(0x3e, ByteArray(4))), MemoryArea.FLASH)
        }
        assertEquals(R.string.manual_page_zero, failure.messageId)
        assertEquals(listOf(0, 64, 128), manualPackets(listOf(FlashBlock(0, ByteArray(130))), MemoryArea.EEPROM).map { it.address })
    }

    @Test fun unlocksFirstThenRepeatsOrAdvancesOnUserDecision() {
        val sent = mutableListOf<GekkoBootReply>()
        val optical = object : BootExchange {
            override fun exchange(request: String, reply: GekkoBootReply): List<Int> {
                sent += reply
                if (reply.command == GekkoBootCommand.FLASH_WRITE && sent.size == 2) throw NoBootReply("timeout")
                return emptyList()
            }
        }
        val answers = ArrayDeque(listOf(true, false, true, true))
        val missed = mutableListOf<ManualTransfer.Step>()
        val pages = listOf(FlashBlock(0x300, ByteArray(2)), FlashBlock(0x340, ByteArray(64)))
        ManualTransfer(optical, MemoryArea.FLASH, "key", onNoReply = { step, _ -> missed += step }) { answers.removeFirst() }
            .run(pages)
        assertEquals(listOf(GekkoBootCommand.FLASH_UNLOCK, GekkoBootCommand.FLASH_WRITE, GekkoBootCommand.FLASH_WRITE,
            GekkoBootCommand.FLASH_WRITE), sent.map { it.command })
        assertEquals(listOf(0, 0x300, 0x300, 0x340), sent.map { it.address })
        assertEquals(1, missed.size)
        assertArrayEquals(pages[0].data, (missed.single() as ManualTransfer.Step.Write).packet.data)
        assertEquals(0, answers.size)
    }

    @Test fun torchFailureStopsTransfer() {
        val optical = BootExchange { _, _ -> throw TorchHardware.Unavailable() }
        assertThrows(TorchHardware.Unavailable::class.java) {
            ManualTransfer(optical, MemoryArea.EEPROM, "key") { true }.run(emptyList())
        }
    }
}
