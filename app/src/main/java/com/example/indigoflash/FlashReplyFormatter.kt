package com.example.indigoflash

import android.content.Context
import java.util.Locale

internal fun flashAddress(address: Int) = String.format(Locale.ROOT, "0x%04X", address)

internal class FlashReplyFormatter(private val context: Context) {
    fun commandStatus(reply: GekkoBootReply): String? = when (reply.command) {
        GekkoBootCommand.FLASH_UNLOCK -> s(R.string.flash_identify)
        GekkoBootCommand.EEPROM_UNLOCK -> s(R.string.eeprom_identify)
        GekkoBootCommand.BOOT_INFO -> s(R.string.flash_query_boot)
        GekkoBootCommand.MCU_INFO -> s(R.string.flash_query_mcu)
        GekkoBootCommand.FLASH_READ -> s(R.string.flash_read_at, reply.count, flashAddress(reply.address))
        GekkoBootCommand.EEPROM_READ -> s(R.string.eeprom_read_at, reply.count, flashAddress(reply.address))
        GekkoBootCommand.EEPROM_WRITE -> s(R.string.eeprom_write_at, reply.count, flashAddress(reply.address))
        GekkoBootCommand.FLASH_WRITE -> null
    }

    fun linkReport(bitNanos: Long?, reply: OpticalReply?, autotune: Boolean = false, meanExposure: Long? = null): String =
        buildList {
            val exposure = if (autotune) meanExposure else reply?.capture?.firstExposureDelay
            val exposureValue = exposure?.let { s(R.string.link_milliseconds, it / 1_000_000.0) } ?: "—"
            add(if (autotune) s(R.string.link_exposure_average, exposureValue)
                else s(R.string.link_exposure, exposureValue))
            val duration = (reply?.bitNanos ?: bitNanos)?.let { s(R.string.link_bit_milliseconds, TimingValue.format(it)) } ?: "—"
            add(s(R.string.link_bit_duration, duration))
            val tone = when (reply?.capture?.toneMap) {
                FlashCalibration.ToneMap.LINEAR -> s(R.string.link_tone_linear)
                FlashCalibration.ToneMap.UNAVAILABLE, FlashCalibration.ToneMap.FALLBACK -> s(R.string.link_tone_nonlinear)
                FlashCalibration.ToneMap.UNCONFIRMED, null -> "—"
            }
            add(s(R.string.link_tone, tone))
            if (reply != null && reply.valid) {
                add(s(R.string.link_reply_received))
                add(s(if (reply.capture.bytes[1] == 0x55) R.string.link_unlock_success else R.string.frame_unlock_refused))
            } else add(s(R.string.link_reply_missing))
        }.joinToString("\n")

    fun deviceInfo(info: BootDeviceInfo): String {
        val g = info.geometry
        val boot = info.boot
        val mcu = info.mcu
        val version = "%d.%d".format(Locale.ROOT, boot[5] ushr 4, boot[5] and 15)
        val signature = hex(listOf(mcu[5], mcu[7], mcu[9]))
        val (low, lock, high, extended) = mcu.subList(1, 5)
        val clock = when (low and 15) {
            0 -> R.string.clock_external
            2 -> R.string.clock_rc
            4 -> R.string.clock_watchdog
            6 -> R.string.clock_low_frequency
            in 8..15 -> R.string.clock_crystal
            else -> R.string.info_unknown
        }
        val brownout = when (high and 7) {
            4 -> s(R.string.bod_voltage, 4.3)
            5 -> s(R.string.bod_voltage, 2.7)
            6 -> s(R.string.bod_voltage, 1.8)
            7 -> s(R.string.info_off)
            else -> s(R.string.info_unknown)
        }
        val protection = when (lock and 3) {
            3 -> R.string.lock_none
            2 -> R.string.lock_write
            0 -> R.string.lock_write_verify
            else -> R.string.info_unknown
        }
        return listOf(
            s(R.string.info_chip, signature, g.flashSize, info.eepromSize),
            s(R.string.info_loader, version, g.pageSize, g.bufferSize, boot[12]),
            s(R.string.info_addresses, flashAddress(g.headerAddress), flashAddress(g.bootAddress)),
            s(R.string.info_fuses, hex(listOf(low)), hex(listOf(high)), hex(listOf(extended)), hex(listOf(lock))),
            s(R.string.info_clock, s(clock), if (low and 0x80 == 0) 8 else 1, brownout),
            s(R.string.info_programming, state(high and 0x20 == 0), state(extended and 1 == 0),
                state(high and 0x08 == 0)),
            s(R.string.info_protection, s(protection)),
        ).joinToString("\n")
    }

    private fun state(enabled: Boolean) = s(if (enabled) R.string.info_yes else R.string.info_no)

    fun format(report: OpticalReply): String {
        when (report.status) {
            OpticalReply.Status.UNREADABLE -> return s(R.string.frame_no_reply)
            OpticalReply.Status.UNEXPECTED -> return s(R.string.frame_wrong_reply)
            OpticalReply.Status.ACCEPTED -> Unit
        }
        val expected = report.expected
        val bytes = report.capture.bytes
        return when (expected.command) {
            GekkoBootCommand.FLASH_UNLOCK -> s(if (bytes[1] == 0x55) R.string.frame_unlock else R.string.frame_unlock_refused)
            GekkoBootCommand.EEPROM_UNLOCK -> s(if (bytes[1] == 0x55) R.string.frame_eeprom_unlock else R.string.frame_unlock_refused)
            GekkoBootCommand.FLASH_READ, GekkoBootCommand.EEPROM_READ -> if (bytes.size == 3) s(R.string.frame_refused, flashAddress(expected.address))
                else s(R.string.frame_read, bytes.size - 4, flashAddress(expected.address))
            GekkoBootCommand.FLASH_WRITE, GekkoBootCommand.EEPROM_WRITE -> if (bytes[1] == 0) s(R.string.frame_refused, flashAddress(expected.address))
                else s(R.string.frame_write, bytes[1], flashAddress(expected.address))
            GekkoBootCommand.BOOT_INFO -> s(R.string.frame_boot_read)
            GekkoBootCommand.MCU_INFO -> s(R.string.frame_mcu_read)
        }
    }

    private fun hex(bytes: List<Int>) = bytes.joinToString(" ") { "%02X".format(Locale.ROOT, it) }
    private fun s(id: Int, vararg values: Any) = context.getString(id, *values)
}
