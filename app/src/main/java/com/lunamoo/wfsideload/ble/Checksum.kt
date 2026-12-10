package com.lunamoo.wfsideload.ble

import java.util.zip.CRC32

/**
 * END_TRANSFER checksum of the streamed (compressed) payload.
 *
 * The exact algorithm is NOT confirmed. Observed values from captures are
 * 24-bit (0x727A7B, 0x6F8FCC), which argues against CRC32. SUM32 (byte sum) is
 * the default best guess; switch in the UI if the watch rejects END_TRANSFER.
 */
enum class ChecksumKind(val label: String) {
    SUM32("Sum of bytes (u32)"),
    CRC32("CRC32"),
    CRC16("CRC16/CCITT");

    fun compute(data: ByteArray): Long = when (this) {
        SUM32 -> {
            var s = 0L
            for (b in data) s += (b.toInt() and 0xFF).toLong()
            s and 0xFFFFFFFFL
        }
        CRC32 -> {
            val c = CRC32(); c.update(data); c.value and 0xFFFFFFFFL
        }
        CRC16 -> Crc.crc16CcittFalse(data).toLong() and 0xFFFFFFFFL
    }
}
