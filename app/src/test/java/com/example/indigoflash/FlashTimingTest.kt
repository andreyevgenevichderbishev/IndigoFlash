package com.example.indigoflash

import org.junit.Assert.assertEquals
import org.junit.Test

class FlashTimingTest {
    @Test fun earlyCameraStartPreservesTheEndOfTheReceiveWindow() {
        val timing = TransmissionSettings(50_000_000, 6_000_000, 0)
        val reply = GekkoBootReply(GekkoBootCommand.FLASH_WRITE, 0x300, 64)
        val normal = FlashTiming.receiveWindowMillis(reply, timing.duration, 0)
        val early = FlashTiming.receiveWindowMillis(reply, timing.duration, FlashTiming.cameraLeadNanos(timing))
        assertEquals(106L, early - normal)
    }

    @Test fun backupEstimateIncludesUnlockGeometryAndReadPackets() {
        val timing = TransmissionSettings(50_000_000L, 0, 1_000_000_000L)
        val password = LegacyProtocol.stockFlashPassword
        val ordinary = FlashSource(listOf(FlashBlock(0x80, ByteArray(128))))
        val withResetVector = FlashSource(listOf(FlashBlock(0, ByteArray(128))))
        assertEquals(114_000L, FlashTiming.previewBackupMillis(ordinary, timing, password))
        assertEquals(121_950L, FlashTiming.previewBackupMillis(withResetVector, timing, password))
    }

    @Test fun truniteEstimateAccountsForAllPayloadPacketsAndHeaderReadbacks() {
        val timing = TransmissionSettings(30_000_000, 0, 4_000_000_000)
        val header = FlashWritePacket(0xc80, ByteArray(64), true)
        val ordinary = listOf(FlashWritePacket(0x300, ByteArray(128), false),
            FlashWritePacket(0x500, ByteArray(64), false), FlashWritePacket(0x780, ByteArray(64), false)) +
            (0x980..0xc00 step 128).map { FlashWritePacket(it, ByteArray(128), false) }
        assertEquals(16 * 64, ordinary.sumOf { it.data.size })
        fun estimate(packets: List<FlashWritePacket>) =
            (listOf(header) + packets + header).sumOf { FlashTiming.estimateMillis(it, timing) }
        assertEquals(473_510L, estimate(ordinary))
        assertEquals(851_840L, estimate(ordinary.map { it.copy(readBack = true) }))
    }
}
