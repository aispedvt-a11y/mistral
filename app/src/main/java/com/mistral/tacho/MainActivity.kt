package com.mistral.tacho

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.mistral.tacho.ble.TachographLink
import com.mistral.tacho.export.DddExporter
import com.mistral.tacho.tacho.CardReader
import com.mistral.tacho.tacho.Ddp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var link: TachographLink
    private val devices = ArrayList<BluetoothDevice>()
    private val deviceLabels = ArrayList<String>()
    private lateinit var devicesAdapter: ArrayAdapter<String>
    private var selectedDevice: BluetoothDevice? = null

    private var cardPayload: ByteArray? = null

    private lateinit var statusText: TextView
    private lateinit var logText: TextView
    private lateinit var scanButton: Button
    private lateinit var connectButton: Button
    private lateinit var readCardButton: Button
    private lateinit var exportButton: Button
    private lateinit var disconnectButton: Button

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            if (granted.values.all { it }) {
                appendLog("Дозволи надано")
            } else {
                appendLog("Без дозволів Bluetooth робота неможлива")
            }
        }

    private val logBuilder = StringBuilder()

    @SuppressLint("MissingPermission")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        link = TachographLink(this)
        link.logger = TachographLink.Logger { msg -> runOnUiThread { appendLog(msg) } }

        statusText = findViewById(R.id.statusText)
        logText = findViewById(R.id.logText)
        scanButton = findViewById(R.id.scanButton)
        connectButton = findViewById(R.id.connectButton)
        readCardButton = findViewById(R.id.readCardButton)
        exportButton = findViewById(R.id.exportButton)
        disconnectButton = findViewById(R.id.disconnectButton)
        val devicesList = findViewById<ListView>(R.id.devicesList)

        devicesAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, deviceLabels)
        devicesList.adapter = devicesAdapter
        devicesList.setOnItemClickListener { _, _, position, _ ->
            selectedDevice = devices.getOrNull(position)
            connectButton.isEnabled = selectedDevice != null
            appendLog("Вибрано: ${selectedDevice?.name ?: selectedDevice?.address}")
        }

        scanButton.setOnClickListener { startScanWithPermissions() }
        connectButton.setOnClickListener { connectSelected() }
        readCardButton.setOnClickListener { readCard() }
        exportButton.setOnClickListener { exportDdd() }
        disconnectButton.setOnClickListener {
            link.disconnect()
            updateUiState()
        }

        requestPermissionsIfNeeded()
        appendLog("Mistral Tacho готовий. Виберіть тахограф у списку після пошуку.")
    }

    private fun requestPermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (!hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            if (!hasPermission(Manifest.permission.BLUETOOTH_SCAN)) needed.add(Manifest.permission.BLUETOOTH_SCAN)
        } else {
            if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) {
                needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun startScanWithPermissions() {
        if (!hasAllBlePermissions()) {
            requestPermissionsIfNeeded()
            return
        }
        devices.clear()
        deviceLabels.clear()
        devicesAdapter.notifyDataSetChanged()
        scanButton.isEnabled = false
        statusText.text = getString(R.string.status_idle)
        link.startScan(
            onFound = { device ->
                runOnUiThread {
                    val name = device.name ?: ""
                    if (isCompatibleTachograph(name, device.address)) {
                        devices.add(device)
                        deviceLabels.add("$name [${device.address}]")
                        devicesAdapter.notifyDataSetChanged()
                    }
                }
            },
            onDone = {
                runOnUiThread {
                    scanButton.isEnabled = true
                    if (devices.isEmpty()) appendLog("Тахографів не знайдено")
                }
            }
        )
    }

    /** Показуємо в списку лише ймовірно сумісні тахографи. */
    private fun isCompatibleTachograph(name: String, address: String): Boolean {
        if (name.isBlank()) return false
        val n = name.trim().uppercase()
        val keywords = listOf("DTCO", "STONERIDGE", "SMARTER", "TACHO", "VDO")
        return keywords.any { n.contains(it) }
    }

    private fun hasAllBlePermissions(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            hasPermission(Manifest.permission.BLUETOOTH_CONNECT) && hasPermission(Manifest.permission.BLUETOOTH_SCAN)
        } else {
            hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun connectSelected() {
        val device = selectedDevice ?: return
        connectButton.isEnabled = false
        lifecycleScope.launch {
            try {
                link.connect(device)
                statusText.text = "Підключено: ${link.connectedName}"
            } catch (e: Exception) {
                appendLog("Помилка підключення: ${e.message}")
                statusText.text = getString(R.string.status_idle)
            }
            updateUiState()
        }
    }

    private fun readCard() {
        connectButton.isEnabled = false
        readCardButton.isEnabled = false
        lifecycleScope.launch {
            try {
                val transfer = CardReader(link).downloadDriverCard { msg -> runOnUiThread { appendLog(msg) } }
                cardPayload = transfer.payload
                appendLog("Картку зчитано: ${transfer.payload.size} Б, блоків: ${transfer.submessages}, об'єктів: ${transfer.tlvObjects}")
                statusText.text = "Картку зчитано (${transfer.payload.size} Б)"
            } catch (e: Exception) {
                appendLog("Помилка зчитування: ${e.message}")
                statusText.text = "Помилка зчитування"
            }
            updateUiState()
        }
    }

    private fun exportDdd() {
        val payload = cardPayload
        if (payload == null) {
            Toast.makeText(this, "Немає зчитаних даних", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            try {
                val path = withContext(Dispatchers.IO) { DddExporter.save(applicationContext, payload) }
                appendLog("Експортовано: $path (${payload.size} Б)")
                Toast.makeText(this@MainActivity, "Файл збережено: $path", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                appendLog("Помилка експорту: ${e.message}")
            }
        }
    }

    private fun updateUiState() {
        val connected = link.isConnected
        connectButton.isEnabled = !connected && selectedDevice != null
        readCardButton.isEnabled = connected
        exportButton.isEnabled = cardPayload != null
        disconnectButton.isEnabled = connected
        scanButton.isEnabled = !connected
    }

    private fun appendLog(message: String) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())
        logBuilder.append("[").append(stamp).append("] ").append(message).append('\n')
        logText.text = logBuilder.toString()
    }
}
