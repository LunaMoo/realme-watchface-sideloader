@file:Suppress("MissingPermission")

package com.lunamoo.wfsideload

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.widget.ArrayAdapter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.lunamoo.wfsideload.ble.BleUploader
import com.lunamoo.wfsideload.ble.ChecksumKind
import com.lunamoo.wfsideload.ble.IwfPacker
import com.lunamoo.wfsideload.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private val found = LinkedHashMap<String, BluetoothDevice>()
    private var pickedUri: Uri? = null
    private var pickedName: String = ""

    private val adapter: BluetoothAdapter? by lazy {
        (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    }

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            pickedUri = uri
            pickedName = queryName(uri)
            b.tvFile.text = pickedName
            b.btnUpload.isEnabled = true
        }
    }

    private val reqPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res.values.all { it }) startScan() else log("Permissions denied — cannot scan.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.spChecksum.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            ChecksumKind.values().map { it.label }
        )

        showFaces(emptyList())
        b.btnScan.setOnClickListener { ensurePermsThenScan() }
        b.btnList.setOnClickListener { doList() }
        b.btnDelete.setOnClickListener { doDelete() }
        b.btnPick.setOnClickListener { pickFile.launch(arrayOf("*/*")) }
        b.btnUpload.setOnClickListener { doUpload() }
    }

    private var faceNames: List<String> = emptyList()

    private fun showFaces(names: List<String>) {
        faceNames = names
        b.spFaces.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            if (names.isEmpty()) listOf("(tap List to load)") else names
        )
    }

    private fun doDelete() {
        val key = b.spDevices.selectedItem as? String ?: run { log("Pick a device first."); return }
        val device = found[key] ?: return
        val name = (b.spFaces.selectedItem as? String)?.trim()
        if (name.isNullOrEmpty() || faceNames.isEmpty()) { log("Tap 'List faces' first, then pick one."); return }
        log("--- Deleting '$name' ---")
        lifecycleScope.launch {
            val up = BleUploader(this@MainActivity, device, { m -> runOnUiThread { log(m) } }, {})
            try {
                withContext(Dispatchers.IO) {
                    up.connect()
                    val r = up.deleteFace(name); runOnUiThread { log(r) }
                    val names = up.listFaceNames()
                    runOnUiThread { log("Faces now: slots used=${names.size}/10"); showFaces(names) }
                }
            } catch (e: Exception) {
                log("DELETE ERROR: ${e.message}")
            } finally {
                withContext(Dispatchers.IO) { up.close() }
            }
        }
    }

    private fun doList() {
        val key = b.spDevices.selectedItem as? String ?: run { log("Pick a device first."); return }
        val device = found[key] ?: return
        log("--- Listing faces on $key ---")
        lifecycleScope.launch {
            val up = BleUploader(this@MainActivity, device, { m -> runOnUiThread { log(m) } }, {})
            try {
                withContext(Dispatchers.IO) {
                    up.connect()
                    val names = up.listFaceNames()
                    runOnUiThread {
                        log("Faces on watch: slots used=${names.size}/10\n" +
                            (if (names.isEmpty()) "(no names parsed)" else names.joinToString("\n") { " • $it" }))
                        showFaces(names)
                    }
                }
            } catch (e: Exception) {
                log("LIST ERROR: ${e.message}")
            } finally {
                withContext(Dispatchers.IO) { up.close() }
            }
        }
    }

    // ---- permissions + scan ----
    private fun ensurePermsThenScan() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (perms.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED })
            startScan() else reqPerms.launch(perms)
    }

    private fun addDevice(d: BluetoothDevice, tag: String = "") {
        if (found.values.any { it.address == d.address }) return
        val name = try { d.name } catch (e: SecurityException) { null } ?: "unknown"
        found["$name  (${d.address})$tag"] = d
        runOnUiThread { refreshSpinner() }
    }

    private fun refreshSpinner() {
        b.spDevices.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, found.keys.toList()
        )
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) { addDevice(result.device) }
    }

    private fun startScan() {
        found.clear()
        // The watch is usually already paired + connected via realme Link, and a connected
        // BLE peripheral stops advertising — so it never shows up in a scan. List bonded and
        // currently-connected devices first; the watch is almost always among the bonded ones.
        try {
            adapter?.bondedDevices?.forEach { addDevice(it, "  [paired]") }
            val mgr = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            mgr.getConnectedDevices(BluetoothProfile.GATT).forEach { addDevice(it, "  [connected]") }
        } catch (e: SecurityException) {
            log("Grant Bluetooth permission to list paired devices.")
        }
        refreshSpinner()
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) { log("Bluetooth off? Showing paired devices only."); return }
        log("Paired/connected listed (${found.size}). Scanning 8s for more...")
        scanner.startScan(scanCb)
        Handler(Looper.getMainLooper()).postDelayed({
            try { scanner.stopScan(scanCb) } catch (_: Exception) {}
            log("Scan done: ${found.size} device(s). Pick the one tagged [paired].")
        }, 8000)
    }

    // ---- upload ----
    private fun doUpload() {
        val key = b.spDevices.selectedItem as? String ?: run { log("Pick a device."); return }
        val device = found[key] ?: return
        val uri = pickedUri ?: run { log("Pick a file."); return }
        val checksum = ChecksumKind.values()[b.spChecksum.selectedItemPosition]
        b.btnUpload.isEnabled = false; b.progress.progress = 0
        log("--- Uploading $pickedName to $key ---")

        lifecycleScope.launch {
            val uploader = BleUploader(this@MainActivity, device,
                { m -> runOnUiThread { log(m) } },
                { p -> runOnUiThread { b.progress.progress = p } })
            try {
                var bytes = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                }
                var base = if (pickedName.endsWith(".lz")) pickedName.dropLast(3) else pickedName
                if (pickedName.endsWith(".zip", ignoreCase = true)) {
                    log("Packing tree zip -> .iwf.lz ...")
                    val r = withContext(Dispatchers.IO) { IwfPacker.packZip(bytes) }
                    r.log.forEach { log(it) }
                    bytes = r.lz
                    base = pickedName.dropLast(4) + ".iwf"   // IceGrid.zip -> IceGrid.iwf
                }
                withContext(Dispatchers.IO) {
                    uploader.connect()
                    uploader.upload(bytes, base, checksum)
                }
                log("DONE ✅")
            } catch (e: Exception) {
                log("ERROR: ${e.message}")
            } finally {
                withContext(Dispatchers.IO) { uploader.close() }
                runOnUiThread { b.btnUpload.isEnabled = true }
            }
        }
    }

    private fun queryName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (i >= 0 && c.moveToFirst()) return c.getString(i)
        }
        return uri.lastPathSegment ?: "face.iwf"
    }

    private fun log(msg: String) {
        b.tvLog.append(msg + "\n")
    }
}
