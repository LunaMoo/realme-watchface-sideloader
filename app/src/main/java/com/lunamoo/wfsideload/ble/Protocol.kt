package com.lunamoo.wfsideload.ble

import java.util.UUID

/** VeryFit / IDO "protocol V3" constants for watch-face upload. */
object Proto {
    // GATT (vendor service 0x0AF0; write 0x0AF6 -> notify 0x0AF7)
    val SERVICE: UUID = UUID.fromString("00000af0-0000-1000-8000-00805f9b34fb")
    val WRITE: UUID = UUID.fromString("00000af6-0000-1000-8000-00805f9b34fb")
    val NOTIFY: UUID = UUID.fromString("00000af7-0000-1000-8000-00805f9b34fb")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // V3 frame
    const val V3_PREFIX = 0x33
    val V3_MAGIC = byteArrayOf(0xDA.toByte(), 0xAD.toByte(), 0xDA.toByte(), 0xAD.toByte())
    const val V3_VERSION = 0x01
    const val CMD_APPLY_WATCHFACE = 0x0008
    const val APPLY_NAME_FIELD = 30

    // D1 file-transfer family
    const val D1 = 0xD1
    const val D1_SET_FILE_INFO = 0x08
    const val D1_START_TRANSFER = 0x01
    const val D1_SET_BATCH_SIZE = 0x05
    const val D1_SEND_DATA = 0x02
    const val D1_END_TRANSFER = 0x03
    const val D1_STATUS_OK = 0x00
    const val DATA_HEADER = 3            // D1 02 <rsv>

    const val COMPRESSION_FASTLZ = 0x02
    const val COMPRESSION_NONE = 0x00
}

/** V3 wrapped command frame (little-endian fields, CRC16/CCITT-FALSE trailer). */
object V3Frame {
    fun encode(cmdId: Int, nseq: Int, payload: ByteArray): ByteArray {
        val body = ByteArray(4 + payload.size)
        body[0] = (cmdId and 0xFF).toByte(); body[1] = ((cmdId shr 8) and 0xFF).toByte()
        body[2] = (nseq and 0xFF).toByte(); body[3] = ((nseq shr 8) and 0xFF).toByte()
        System.arraycopy(payload, 0, body, 4, payload.size)
        val headerLen = 1 + Proto.V3_MAGIC.size + 1          // prefix + magic + version
        val total = headerLen + 2 + body.size + 2            // + length(2) + body + crc(2)
        val lengthValue = total - 3
        val out = ByteArray(headerLen + 2 + body.size)
        var p = 0
        out[p++] = Proto.V3_PREFIX.toByte()
        for (b in Proto.V3_MAGIC) out[p++] = b
        out[p++] = Proto.V3_VERSION.toByte()
        out[p++] = (lengthValue and 0xFF).toByte(); out[p++] = ((lengthValue shr 8) and 0xFF).toByte()
        System.arraycopy(body, 0, out, p, body.size)
        return out + Crc.crc16Le(out, 1, out.size)           // CRC16 over frame[1:] (excludes 0x33 prefix)
    }

    /** payload[0]==0x00 means success for the matching cmd ack. */
    fun ackOk(raw: ByteArray, cmdId: Int): Boolean {
        if (raw.size < 14 || (raw[0].toInt() and 0xFF) != Proto.V3_PREFIX) return false
        val rc = (raw[8].toInt() and 0xFF) or ((raw[9].toInt() and 0xFF) shl 8)
        return rc == cmdId && (raw[12].toInt() and 0xFF) == 0x00
    }
}

/** 0xD1 file-transfer control frames. */
object D1 {
    private fun u32le(v: Int) = byteArrayOf(
        (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte()
    )
    private fun u32le(v: Long) = byteArrayOf(
        (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte()
    )

    fun setFileInfo(originalSize: Int, compType: Int, filename: String) =
        byteArrayOf(Proto.D1.toByte(), Proto.D1_SET_FILE_INFO.toByte(), 0xFF.toByte()) +
            u32le(originalSize) + byteArrayOf(compType.toByte()) + filename.toByteArray(Charsets.US_ASCII)

    fun startTransfer(compressedSize: Int, compType: Int, filename: String) =
        byteArrayOf(Proto.D1.toByte(), Proto.D1_START_TRANSFER.toByte(), 0xFF.toByte()) +
            u32le(compressedSize) + byteArrayOf(compType.toByte()) + filename.toByteArray(Charsets.US_ASCII)

    fun setBatchSize(batch: Int) =
        byteArrayOf(Proto.D1.toByte(), Proto.D1_SET_BATCH_SIZE.toByte(), batch.toByte())

    fun endTransfer(checksum: Long) =
        byteArrayOf(Proto.D1.toByte(), Proto.D1_END_TRANSFER.toByte()) + u32le(checksum)

    fun dataPacket(chunk: ByteArray, offset: Int, len: Int): ByteArray {
        val out = ByteArray(Proto.DATA_HEADER + len)
        out[0] = Proto.D1.toByte(); out[1] = Proto.D1_SEND_DATA.toByte(); out[2] = 0x00
        System.arraycopy(chunk, offset, out, Proto.DATA_HEADER, len)
        return out
    }

    fun ackOk(raw: ByteArray, sub: Int): Boolean =
        raw.size >= 3 && (raw[0].toInt() and 0xFF) == Proto.D1 &&
            (raw[1].toInt() and 0xFF) == sub && (raw[2].toInt() and 0xFF) == Proto.D1_STATUS_OK
}
