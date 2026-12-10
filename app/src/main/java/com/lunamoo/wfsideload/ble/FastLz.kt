package com.lunamoo.wfsideload.ble

/**
 * FastLZ level-2 codec matching the watch's ".iwf.lz" transfer form.
 * Ported from the iwf-tools reference (pack_file/unpack_file): a run of blocks,
 * each a big-endian u32 length followed by a level-2 stream (first byte marked
 * 0x20) that expands to at most 4096 bytes.
 */
object FastLz {
    private const val BLOCK = 4096
    private const val MIN_MATCH = 3
    private const val MAX_MATCH = 263
    private const val MAX_LITERALS = 32
    private const val REVISION = 0x20
    private const val LENGTH_ESCAPE = 6

    fun isArchive(data: ByteArray): Boolean =
        data.size >= 4 && data[0].toInt() == 0x69 && data[1].toInt() == 0x77 &&
            data[2].toInt() == 0x66 && data[3].toInt() == 0x00  // "iwf\0"

    // ---- pack ----
    fun packFile(data: ByteArray): ByteArray {
        val out = ArrayList<Byte>(data.size)
        var off = 0
        while (off < data.size) {
            val end = minOf(off + BLOCK, data.size)
            val block = packBlock(data, off, end)
            val len = block.size
            out.add(((len shr 24) and 0xFF).toByte()); out.add(((len shr 16) and 0xFF).toByte())
            out.add(((len shr 8) and 0xFF).toByte()); out.add((len and 0xFF).toByte())
            for (b in block) out.add(b)
            off = end
        }
        return out.toByteArray()
    }

    private fun key3(d: ByteArray, i: Int): Int =
        ((d[i].toInt() and 0xFF) shl 16) or ((d[i + 1].toInt() and 0xFF) shl 8) or (d[i + 2].toInt() and 0xFF)

    private fun packBlock(data: ByteArray, from: Int, to: Int): ByteArray {
        val len = to - from
        val src = data.copyOfRange(from, to)
        val out = ArrayList<Byte>(len)
        val recent = HashMap<Int, Int>()
        var anchor = 0; var pos = 0

        fun emitLiterals(start: Int, count: Int) {
            var written = 0
            while (written < count) {
                val run = minOf(MAX_LITERALS, count - written)
                out.add((run - 1).toByte())
                for (k in 0 until run) out.add(src[start + written + k])
                written += run
            }
        }

        while (pos + MIN_MATCH <= len) {
            val k = key3(src, pos)
            val cand = recent[k] ?: -1
            recent[k] = pos
            var match = 0
            if (cand >= 0) {
                val limit = minOf(len - pos, MAX_MATCH)
                while (match < limit && src[cand + match] == src[pos + match]) match++
            }
            if (match < MIN_MATCH) { pos++; continue }
            emitLiterals(anchor, pos - anchor)
            val offset = pos - cand - 1
            val length = match - MIN_MATCH
            if (length < LENGTH_ESCAPE) {
                out.add((((length + 1) shl 5) or (offset shr 8)).toByte())
            } else {
                out.add(((7 shl 5) or (offset shr 8)).toByte())
                out.add((length - LENGTH_ESCAPE).toByte())
            }
            out.add((offset and 0xFF).toByte())
            var i = pos + 1
            while (i < pos + match) { if (i + MIN_MATCH <= len) recent[key3(src, i)] = i; i++ }
            pos += match; anchor = pos
        }
        emitLiterals(anchor, len - anchor)
        if (out.isNotEmpty()) out[0] = (out[0].toInt() or REVISION).toByte()
        return out.toByteArray()
    }

    // ---- unpack (to measure original size of an already-.lz input) ----
    fun unpackFile(packed: ByteArray): ByteArray {
        val out = ArrayList<Byte>(packed.size * 2)
        var off = 0
        while (off + 4 <= packed.size) {
            val l = ((packed[off].toInt() and 0xFF) shl 24) or ((packed[off + 1].toInt() and 0xFF) shl 16) or
                ((packed[off + 2].toInt() and 0xFF) shl 8) or (packed[off + 3].toInt() and 0xFF)
            off += 4
            if (l <= 0 || off + l > packed.size) throw IllegalArgumentException("truncated .lz block")
            unpackBlock(packed, off, off + l, out)
            off += l
        }
        return out.toByteArray()
    }

    private fun unpackBlock(src: ByteArray, from: Int, to: Int, out: ArrayList<Byte>) {
        var ip = from
        var control = src[ip].toInt() and 0x1F; ip++
        while (true) {
            if (control >= MAX_LITERALS) {
                var match = (control shr 5) - 1
                var distance = (control and 0x1F) shl 8
                if (match == LENGTH_ESCAPE) {
                    while (true) { val e = src[ip].toInt() and 0xFF; ip++; match += e; if (e != 0xFF) break }
                }
                distance += src[ip].toInt() and 0xFF; ip++
                var start = out.size - distance - 1
                repeat(match + MIN_MATCH) { out.add(out[start]); start++ }
            } else {
                val count = control + 1
                for (k in 0 until count) out.add(src[ip + k])
                ip += count
            }
            if (ip >= to) break
            control = src[ip].toInt() and 0xFF; ip++
        }
    }
}
