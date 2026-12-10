@file:Suppress("MissingPermission")

package com.lunamoo.wfsideload

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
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

        b.btnScan.setOnClickListener { ensurePermsThenScan() }
        b.btnPick.setOnClickListener { pickFile.launch(arrayOf("*/*")) }
        b.btnUpload.setOnClickListener { doUpload() }
    }

    // ---- permissions + scan ----
    private fun ensurePermsThenScan() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (perms.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED })
            startScan() else reqPerms.launch(perms)
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val d = result.device
            val name = try { d.name } catch (e: SecurityException) { null } ?: "unknown"
            val key = "$name  (${d.address})"
            if (found.put(key, d) == null) {
                runOnUiThread {
                    b.spDevices.adapter = ArrayAdapter(
                        this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                        found.keys.toList()
                    )
                }
            }
        }
    }

    private fun startScan() {
        val scanner = adapter?.bluetoothLeScanner ?: run { log("Bluetooth off?"); return }
        found.clear()
        log("Scanning 8s...")
        scanner.startScan(scanCb)
        Handler(Looper.getMainLooper()).postDelayed({
            scanner.stopScan(scanCb); log("Scan done: ${found.size} device(s).")
        }, 8000)
    }

    // ---- upload ----
    private fun doUpload() {
        val key = b.spDevices.selectedItem as? String ?: run { log("Pick a device."); return }
        val device = found[key] ?: return
        val uri = pickedUri ?: run { log("Pick a file."); return }
        val checksum = ChecksumKind.values()[b.spChecksum.selectedItemPosition]
        val base = if (pickedName.endsWith(".lz")) pickedName.dropLast(3) else pickedName
        b.btnUpload.isEnabled = false; b.progress.progress = 0
        log("--- Uploading $pickedName to $key ---")

        lifecycleScope.launch {
            val uploader = BleUploader(this@MainActivity, device,
                { m -> runOnUiThread { log(m) } },
                { p -> runOnUiThread { b.progress.progress = p } })
            try {
                val bytes = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)!!.use { it.readBytes() }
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
