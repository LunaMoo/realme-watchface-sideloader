package com.lunamoo.wfsideload.ble

/** CRC16/CCITT-FALSE: poly=0x1021, init=0xFFFF, no reflection, xorout=0x0000. */
object Crc {
    fun crc16CcittFalse(data: ByteArray, from: Int = 0, to: Int = data.size): Int {
        var crc = 0xFFFF
        for (i in from until to) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if (crc and 0x8000 != 0) ((crc shl 1) xor 0x1021) and 0xFFFF
                else (crc shl 1) and 0xFFFF
            }
        }
        return crc and 0xFFFF
    }

    /** CRC16/CCITT-FALSE packed little-endian (2 bytes). */
    fun crc16Le(data: ByteArray, from: Int = 0, to: Int = data.size): ByteArray {
        val c = crc16CcittFalse(data, from, to)
        return byteArrayOf((c and 0xFF).toByte(), ((c shr 8) and 0xFF).toByte())
    }
}
