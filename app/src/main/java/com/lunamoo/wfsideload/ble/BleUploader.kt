@file:Suppress("DEPRECATION", "MissingPermission")

package com.lunamoo.wfsideload.ble

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.bluetooth.BluetoothDevice.TRANSPORT_LE
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Minimal VeryFit V3 watch-face uploader.
 * Sequence: SET_FILE_INFO -> START_TRANSFER -> SET_BATCH_SIZE -> stream D1 02
 * data packets -> END_TRANSFER(checksum) -> V3 APPLY_WATCHFACE.
 */
class BleUploader(
    private val context: Context,
    private val device: BluetoothDevice,
    private val log: (String) -> Unit,
    private val onProgress: (Int) -> Unit,
) {
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var mtu = 23
    private var nseq = 0x01

    private var connectD: CompletableDeferred<Unit>? = null
    private var mtuD: CompletableDeferred<Unit>? = null
    private var discoverD: CompletableDeferred<Unit>? = null
    private var writeD: CompletableDeferred<Unit>? = null
    private var descD: CompletableDeferred<Unit>? = null
    private val notifications = Channel<ByteArray>(Channel.UNLIMITED)

    private val cb = object : android.bluetooth.BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothGatt.STATE_CONNECTED) connectD?.complete(Unit)
            else if (newState == BluetoothGatt.STATE_DISCONNECTED)
                connectD?.completeExceptionally(RuntimeException("Disconnected (status=$status)"))
        }
        override fun onMtuChanged(g: BluetoothGatt, m: Int, status: Int) { mtu = m; mtuD?.complete(Unit) }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { discoverD?.complete(Unit) }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) writeD?.complete(Unit)
            else writeD?.completeExceptionally(RuntimeException("write failed status=$status"))
        }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { descD?.complete(Unit) }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            notifications.trySend(c.value?.copyOf() ?: ByteArray(0))
        }
    }

    suspend fun connect() {
        // status=133 is a generic Android GATT failure. Mitigations: connect on the
        // main thread, force TRANSPORT_LE, retry, and fall back to autoConnect=true.
        var attempt = 0
        while (true) {
            attempt++
            connectD = CompletableDeferred()
            val auto = attempt >= 3
            withContext(Dispatchers.Main) {
                gatt = device.connectGatt(context, auto, cb, TRANSPORT_LE)
            }
            try {
                withTimeout(if (auto) 25000 else 12000) { connectD!!.await() }
                break
            } catch (e: Exception) {
                log("Connect attempt $attempt failed (${e.message}); retrying...")
                try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) {}
                gatt = null
                if (attempt >= 4) throw RuntimeException("Could not connect (status 133). Toggle Bluetooth off/on, make sure realme Link is force-stopped, then retry.")
                delay(800)
            }
        }
        log("Connected. Requesting MTU...")
        delay(600)   // some devices 133 if GATT ops start too soon after connect
        mtuD = CompletableDeferred(); gatt!!.requestMtu(517)
        try { withTimeout(5000) { mtuD!!.await() } } catch (e: Exception) { log("MTU negotiation skipped") }
        log("MTU = $mtu")
        discoverD = CompletableDeferred(); gatt!!.discoverServices()
        withTimeout(10000) { discoverD!!.await() }
        locateChars()
        enableNotify()
    }

    private fun locateChars() {
        val g = gatt!!
        val svc = g.getService(Proto.SERVICE)
        if (svc != null) {
            writeChar = svc.getCharacteristic(Proto.WRITE)
            notifyChar = svc.getCharacteristic(Proto.NOTIFY)
        }
        if (writeChar == null || notifyChar == null) {
            // fallback: first write + notify pair in the same non-standard service
            for (s in g.services) {
                if (s.uuid.toString().startsWith("00001800") || s.uuid.toString().startsWith("00001801") ||
                    s.uuid.toString().startsWith("0000180a") || s.uuid.toString().startsWith("0000180f")) continue
                var w: BluetoothGattCharacteristic? = null; var n: BluetoothGattCharacteristic? = null
                for (c in s.characteristics) {
                    val p = c.properties
                    if (p and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) w = w ?: c
                    if (p and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                                BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) n = n ?: c
                }
                if (w != null && n != null) { writeChar = w; notifyChar = n; break }
            }
        }
        checkNotNull(writeChar) { "No write characteristic found" }
        checkNotNull(notifyChar) { "No notify characteristic found" }
        log("write=${writeChar!!.uuid}  notify=${notifyChar!!.uuid}")
    }

    private suspend fun enableNotify() {
        val g = gatt!!
        g.setCharacteristicNotification(notifyChar, true)
        val cccd = notifyChar!!.getDescriptor(Proto.CCCD)
        descD = CompletableDeferred()
        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        g.writeDescriptor(cccd)
        withTimeout(5000) { descD!!.await() }
        log("Notifications enabled.")
    }

    private suspend fun write(bytes: ByteArray, noResponse: Boolean = false) {
        val c = writeChar!!
        c.writeType = if (noResponse) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        c.value = bytes
        writeD = CompletableDeferred()
        if (!gatt!!.writeCharacteristic(c)) throw RuntimeException("writeCharacteristic rejected")
        withTimeout(8000) { writeD!!.await() }
    }

    private suspend fun waitAck(prefix: ByteArray, timeoutMs: Long): ByteArray =
        withTimeout(timeoutMs) {
            while (true) {
                val data = notifications.receive()
                if (data.size >= prefix.size && prefix.indices.all { data[it] == prefix[it] }) return@withTimeout data
            }
            @Suppress("UNREACHABLE_CODE") ByteArray(0)
        }

    /** Upload a face. Pass the ORIGINAL (uncompressed) archive bytes OR already-.lz bytes. */
    suspend fun upload(fileBytes: ByteArray, baseName: String, checksum: ChecksumKind) {
        val archive: ByteArray; val lz: ByteArray
        if (FastLz.isArchive(fileBytes)) { archive = fileBytes; lz = FastLz.packFile(fileBytes) }
        else { lz = fileBytes; archive = try { FastLz.unpackFile(fileBytes) } catch (e: Exception) { ByteArray(0) } }
        val originalSize = if (archive.isNotEmpty()) archive.size else lz.size
        val wireName = "$baseName.lz"          // e.g. Noir.iwf.lz
        val applyName = baseName                // e.g. Noir.iwf
        log("original=$originalSize  compressed=${lz.size}  name=$wireName")

        write(D1.setFileInfo(originalSize, Proto.COMPRESSION_FASTLZ, wireName))
        if (!D1.ackOk(waitAck(byteArrayOf(Proto.D1.toByte(), Proto.D1_SET_FILE_INFO.toByte()), 5000), Proto.D1_SET_FILE_INFO))
            throw RuntimeException("SET_FILE_INFO rejected")
        log("SET_FILE_INFO ok")

        write(D1.startTransfer(lz.size, Proto.COMPRESSION_FASTLZ, wireName))
        if (!D1.ackOk(waitAck(byteArrayOf(Proto.D1.toByte(), Proto.D1_START_TRANSFER.toByte()), 5000), Proto.D1_START_TRANSFER))
            throw RuntimeException("START_TRANSFER rejected")
        log("START_TRANSFER ok")

        val batch = 30
        write(D1.setBatchSize(batch))
        if (!D1.ackOk(waitAck(byteArrayOf(Proto.D1.toByte(), Proto.D1_SET_BATCH_SIZE.toByte()), 5000), Proto.D1_SET_BATCH_SIZE))
            throw RuntimeException("SET_BATCH_SIZE rejected")
        log("SET_BATCH_SIZE=$batch ok. Streaming...")

        val chunk = maxOf(20, mtu - 6)          // ATT(3) + D1 header(3)
        var off = 0; var inBatch = 0
        while (off < lz.size) {
            val n = minOf(chunk, lz.size - off)
            write(D1.dataPacket(lz, off, n), noResponse = true)  // local-flush paced = fast
            off += n; inBatch++
            onProgress((off * 100 / lz.size))
            if (inBatch >= batch) {               // flow control: let the watch drain its RX buffer
                inBatch = 0
                try { waitAck(ByteArray(0), 700) } catch (_: Exception) {}  // batch progress; continue if absent
            }
        }
        log("All ${lz.size} bytes sent.")

        val cks = checksum.compute(lz)
        log("END_TRANSFER checksum (${checksum.label}) = 0x%X".format(cks))
        write(D1.endTransfer(cks))
        if (!D1.ackOk(waitAck(byteArrayOf(Proto.D1.toByte(), Proto.D1_END_TRANSFER.toByte()), 30000), Proto.D1_END_TRANSFER))
            throw RuntimeException("END_TRANSFER rejected (wrong checksum? try another method)")
        log("Transfer verified by watch.")

        nseq += 1
        val nameField = applyName.toByteArray(Charsets.US_ASCII).copyOf(Proto.APPLY_NAME_FIELD)
        val payload = byteArrayOf(0x01) + nameField
        write(V3Frame.encode(Proto.CMD_APPLY_WATCHFACE, nseq, payload))
        val reply = waitAck(byteArrayOf(Proto.V3_PREFIX.toByte()), 8000)
        if (!V3Frame.ackOk(reply, Proto.CMD_APPLY_WATCHFACE))
            throw RuntimeException("APPLY_WATCHFACE rejected")
        log("Applied: $applyName  ✅")
    }

    /** v3 0x06 GET_DIAL_LIST — returns the parsed face filenames currently on the watch. */
    suspend fun listFaceNames(): List<String> {
        nseq += 1
        write(V3Frame.encode(0x0006, nseq, ByteArray(0)))
        val reply = waitAck(byteArrayOf(Proto.V3_PREFIX.toByte()), 8000)
        if (reply.size < 14) return emptyList()
        val payload = reply.copyOfRange(12, reply.size - 2)
        val names = ArrayList<String>()
        val sb = StringBuilder()
        for (b in payload) {
            val c = b.toInt() and 0xFF
            if (c in 0x20..0x7E) sb.append(c.toChar())
            else { if (sb.length >= 3) names.add(sb.toString()); sb.setLength(0) }
        }
        if (sb.length >= 3) names.add(sb.toString())
        return names
    }

    /** v3 0x06 GET_DIAL_LIST — human-readable summary of the watch's face slots. */
    suspend fun listFaces(): String {
        val names = listFaceNames()
        return "Faces on watch: slots used=${names.size}/10\n" +
            (if (names.isEmpty()) "(no names parsed)" else names.joinToString("\n") { " • $it" })
    }

    /**
     * Delete a face by filename — v3 0x08 with operate=2 (confirmed from a realme
     * Link capture: operate 0=query, 1=switch, 2=delete). Watch replies
     * err_code=0 + operate echo 2 + the filename. Pass the exact name from listFaces().
     */
    suspend fun deleteFace(name: String): String {
        nseq += 1
        val nameField = name.toByteArray(Charsets.US_ASCII).copyOf(Proto.APPLY_NAME_FIELD)
        val payload = byteArrayOf(0x02) + nameField       // operate = 2 (delete)
        write(V3Frame.encode(Proto.CMD_APPLY_WATCHFACE, nseq, payload))
        val reply = try { waitAck(byteArrayOf(Proto.V3_PREFIX.toByte()), 6000) }
            catch (e: Exception) { return "No reply to delete (watch may not support it / wrong name)" }
        val body = if (reply.size >= 14) reply.copyOfRange(12, reply.size - 2) else ByteArray(0)
        val errCode = if (body.isNotEmpty()) body[0].toInt() and 0xFF else -1   // 0 = success
        return "Delete '$name' reply: ${body.joinToString(" ") { "%02x".format(it) }}" +
            (if (errCode == 0) "  (err_code 0 — OK, re-listing)" else "  (err_code $errCode)")
    }

    fun close() { try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) {} }
}
