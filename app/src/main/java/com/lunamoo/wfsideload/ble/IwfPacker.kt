@file:Suppress("DEPRECATION")

package com.lunamoo.wfsideload.ble

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/**
 * Builds a `.iwf.lz` from a zipped face tree (the iwf-tools vendor layout:
 * iwf.json, font.json, top-level PNGs and per-font folders of <key>_24bit.png).
 * Faithful port of iwf-tools' iwf.py (archive + order) and iwf_pic.py (picture
 * codec: RGB565+A8 LZ4 for _24bit/_lz4 members, big-endian 565 + nibble alpha
 * otherwise). EXPERIMENTAL — untested against watch firmware.
 */
object IwfPacker {
    private const val FMT = 0x85
    private const val ALPHA = 0x66

    data class Result(val lz: ByteArray, val log: List<String>)

    fun packZip(zipBytes: ByteArray): Result {
        val log = ArrayList<String>()
        val raw = HashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                if (!e.isDirectory) raw[e.name.replace('\\', '/')] = zis.readBytes()
                e = zis.nextEntry
            }
        }
        // strip the archive's top folder: locate iwf.json and make paths relative to it
        val iwfKey = raw.keys.firstOrNull { it == "iwf.json" || it.endsWith("/iwf.json") }
            ?: throw IllegalArgumentException("zip has no iwf.json")
        val root = iwfKey.removeSuffix("iwf.json")
        val tree = HashMap<String, ByteArray>()
        for ((k, v) in raw) if (k.startsWith(root)) tree[k.substring(root.length)] = v

        val iwf = JSONObject(String(tree["iwf.json"]!!, Charsets.UTF_8))
        val fontNames = ArrayList<String>()
        tree["font.json"]?.let {
            val arr = JSONObject(String(it, Charsets.UTF_8)).optJSONArray("item")
            if (arr != null) for (i in 0 until arr.length())
                arr.getJSONObject(i).optString("name").takeIf { n -> n.isNotEmpty() }?.let(fontNames::add)
        }

        val order = deriveOrder(tree, iwf, fontNames)
        val members = ArrayList<Pair<String, ByteArray>>()
        for (name in order) {
            val (png, blob) = memberFiles(name, fontNames, tree)
            val bytes = encodeMember(name, png, blob, tree, log) ?: continue
            members.add(name to bytes)
        }
        val archive = buildArchive(members)
        log.add("archive: ${members.size} members, ${archive.size} bytes")
        val lz = FastLz.packFile(archive)
        log.add("packed .iwf.lz: ${lz.size} bytes")
        return Result(lz, log)
    }

    private fun deriveOrder(tree: Map<String, ByteArray>, iwf: JSONObject, fonts: List<String>): List<String> {
        val names = ArrayList<String>()
        for (n in listOf("iwf.json", "iwf1.json", "font.json")) if (tree.containsKey(n)) names.add(n)
        for (field in listOf("preview", "bkground")) {
            val v = iwf.optString(field, "")
            if (v.isNotEmpty()) names.add(v)
        }
        for (font in fonts) {
            val prefix = "$font/"
            val files = tree.keys.filter { it.startsWith(prefix) && it.indexOf('/', prefix.length) < 0 }
                .sorted()   // lexicographic, matching Python sorted(listdir)
            for (f in files) {
                var stem = f.substring(prefix.length)
                if (stem.endsWith(".png")) stem = stem.dropLast(4)
                else if (stem.endsWith(".bmp")) stem = stem.dropLast(4)
                names.add("${font}_$stem")
            }
        }
        return names
    }

    private fun memberFiles(name: String, fonts: List<String>, tree: Map<String, ByteArray>): Pair<String, String> {
        // A member that exists as a top-level file (e.g. header-declared preview_24bit.png /
        // bkground) is taken as-is, even if a font name happens to be a prefix of it. Without
        // this, a stray font named "preview" would misroute preview_24bit.png into preview/.
        val pngTop = if (name.endsWith(".png")) name else "$name.png"
        if (tree.containsKey(name) || tree.containsKey(pngTop)) return pngTop to name
        var best: String? = null
        for (font in fonts) if (name.startsWith("$font" + "_") && (best == null || font.length > best!!.length)) best = font
        if (best != null) {
            val rest = name.substring(best!!.length + 1)
            return "$best/$rest.png" to "$best/$rest"
        }
        return pngTop to name
    }

    /** Returns member bytes, or null if the source file is missing (skipped). */
    private fun encodeMember(name: String, png: String, blob: String,
                             tree: Map<String, ByteArray>, log: MutableList<String>): ByteArray? {
        for (candidate in listOf(png, blob)) {
            val data = tree[candidate] ?: continue
            val isRawMember = data.size >= 4 && data[0].toInt() == 0x52 && data[1].toInt() == 0x41 &&
                data[2].toInt() == 0x57 && data[3].toInt() == 0x00   // "RAW\0"
            if (isRawMember || !candidate.endsWith(".png")) return data   // JSON / already-encoded
            val bmp = BitmapFactory.decodeByteArray(data, 0, data.size)
                ?: run { log.add("skip $name: not a decodable PNG"); return null }
            return encodePicture(name, bmp)
        }
        log.add("skip $name: file missing"); return null
    }

    private fun encodePicture(name: String, bmp: Bitmap): ByteArray {
        val w = bmp.width; val h = bmp.height
        val hasAlpha = bmp.hasAlpha()
        val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h)
        val lz4 = name.contains("_24bit") || name.contains("_lz4")
        return if (lz4) {
            val step = if (hasAlpha) 3 else 2
            val plane = ByteArray(w * h * step)
            for (i in 0 until w * h) {
                val c = px[i]
                val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                val v = ((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)
                val base = i * step
                plane[base] = (v and 0xFF).toByte(); plane[base + 1] = (v shr 8).toByte()
                if (hasAlpha) plane[base + 2] = ((c ushr 24) and 0xFF).toByte()
            }
            header(w, h, hasAlpha, 0) + Lz4.compress(plane)
        } else {
            val body = ByteArray(w * h * 2)
            for (i in 0 until w * h) {
                val c = px[i]
                val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                val v = ((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)
                body[i * 2] = (v shr 8).toByte(); body[i * 2 + 1] = (v and 0xFF).toByte()
            }
            if (!hasAlpha || w < 2) header(w, h, false, 0) + body
            else {
                val nib = ByteArray((w / 2) * h)
                for (y in 0 until h) for (x in 0 until (w / 2) * 2 step 2) {
                    val a0 = (px[y * w + x] ushr 24) and 0xFF
                    val a1 = (px[y * w + x + 1] ushr 24) and 0xFF
                    nib[y * (w / 2) + (x shr 1)] = ((a0 and 0xF0) or (a1 shr 4)).toByte()
                }
                header(w, h, true, w * h * 2) + body + nib
            }
        }
    }

    private fun header(w: Int, h: Int, alpha: Boolean, trailer: Int): ByteArray {
        val b = ByteArray(16)
        b[0] = 'R'.code.toByte(); b[1] = 'A'.code.toByte(); b[2] = 'W'.code.toByte(); b[3] = 0
        b[4] = (w and 0xFF).toByte(); b[5] = (w shr 8).toByte()
        b[6] = (h and 0xFF).toByte(); b[7] = (h shr 8).toByte()
        b[8] = FMT.toByte(); b[9] = if (alpha) ALPHA.toByte() else 0
        // bytes 10-11 zero, 12-15 = trailer (pixel_count for 565-with-alpha, else 0) LE
        b[12] = (trailer and 0xFF).toByte(); b[13] = ((trailer shr 8) and 0xFF).toByte()
        b[14] = ((trailer shr 16) and 0xFF).toByte(); b[15] = ((trailer shr 24) and 0xFF).toByte()
        return b
    }

    private fun buildArchive(members: List<Pair<String, ByteArray>>): ByteArray {
        val count = members.size
        var offset = 8 + count * 40
        val dir = ByteArray(count * 40)
        val body = java.io.ByteArrayOutputStream()
        for ((idx, m) in members.withIndex()) {
            val (name, contents) = m
            val nb = name.toByteArray(Charsets.US_ASCII)
            require(nb.size < 32) { "$name too long" }
            System.arraycopy(nb, 0, dir, idx * 40, nb.size)       // rest already zero
            val p = idx * 40 + 32
            dir[p] = (offset and 0xFF).toByte(); dir[p + 1] = ((offset shr 8) and 0xFF).toByte()
            dir[p + 2] = ((offset shr 16) and 0xFF).toByte(); dir[p + 3] = ((offset shr 24) and 0xFF).toByte()
            dir[p + 4] = (contents.size and 0xFF).toByte(); dir[p + 5] = ((contents.size shr 8) and 0xFF).toByte()
            dir[p + 6] = ((contents.size shr 16) and 0xFF).toByte(); dir[p + 7] = ((contents.size shr 24) and 0xFF).toByte()
            offset += contents.size; body.write(contents)
        }
        val head = ByteArray(8)
        head[0] = 'i'.code.toByte(); head[1] = 'w'.code.toByte(); head[2] = 'f'.code.toByte(); head[3] = 0
        head[4] = 1; head[5] = 0                                   // version 1
        head[6] = (count and 0xFF).toByte(); head[7] = (count shr 8).toByte()
        return head + dir + body.toByteArray()
    }
}

/** Standard LZ4 block compressor (port of iwf_pic.py lz4_compress, canonical end rules). */
object Lz4 {
    fun compress(data: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val n = data.size
        var anchor = 0; var position = 0
        val seen = HashMap<Int, Int>()
        val lastLiterals = 5; val matchLimit = 12

        fun key4(i: Int): Int = ((data[i].toInt() and 0xFF) shl 24) or ((data[i + 1].toInt() and 0xFF) shl 16) or
            ((data[i + 2].toInt() and 0xFF) shl 8) or (data[i + 3].toInt() and 0xFF)
        fun emitExt(count: Int) {
            var remain = count - 15
            while (remain >= 0xFF) { out.write(0xFF); remain -= 0xFF }
            out.write(remain)
        }

        while (position + 4 <= n && position <= n - matchLimit) {
            val k = key4(position)
            val candidate = seen[k] ?: -1
            seen[k] = position
            var match = 0
            if (candidate >= 0 && position - candidate <= 0xFFFF) {
                val limit = minOf(n - lastLiterals - position, 0xFFFF)
                while (match < limit && data[candidate + match] == data[position + match]) match++
            }
            if (match < 4) { position++; continue }
            val literals = position - anchor
            val litCode = minOf(literals, 15)
            val matchCode = minOf(match - 4, 15)
            out.write((litCode shl 4) or matchCode)
            if (litCode == 15) emitExt(literals)
            out.write(data, anchor, position - anchor)
            val off = position - candidate
            out.write(off and 0xFF); out.write((off shr 8) and 0xFF)
            if (matchCode == 15) emitExt(match - 4)
            position += match; anchor = position
        }
        val literals = n - anchor
        if (literals > 0) {
            val litCode = minOf(literals, 15)
            out.write(litCode shl 4)
            if (litCode == 15) emitExt(literals)
            out.write(data, anchor, n - anchor)
        }
        return out.toByteArray()
    }
}
