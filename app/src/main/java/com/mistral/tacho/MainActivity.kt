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
import com.mistral.tacho.tacho.CardDataParser
import com.mistral.tacho.tacho.CardReader
import com.mistral.tacho.tacho.DrivingTimeCalculator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var link: TachographLink
    private val devices = ArrayList<BluetoothDevice>()
    private val deviceLabels = ArrayList<String>()
    private lateinit var devicesAdapter: ArrayAdapter<String>
    private var selectedDevice: BluetoothDevice? = null

    private var cardFiles: Map<Int, ByteArray> = emptyMap()
    private var lastParsed: CardDataParser.Parsed? = null
    private var sessionStartMs: Long = 0

    private lateinit var statusText: TextView
    private lateinit var modeText: TextView
    private lateinit var timeText: TextView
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
        modeText = findViewById(R.id.modeText)
        timeText = findViewById(R.id.timeText)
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
                    devices.add(device)
                    deviceLabels.add("${device.name ?: "(без назви)"} [${device.address}]")
                    devicesAdapter.notifyDataSetChanged()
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
                // Діагностична проба: надсилаємо нульовий кадр і логуємо "сирий" hex-відповідь,
                // щоб за журналом звірити реальний протокол обміну з тахографом.
                appendLog("Діагностична проба обміну (0x00)…")
                val probe = link.sendReceive(byteArrayOf(0x00), 6_000L)
                appendLog("Проба: відповідь ${probe.size} Б — " +
                    probe.joinToString(" ") { String.format("%02X", it) }.take(64))
                val dump = CardReader(link).readDriverCard { msg -> runOnUiThread { appendLog(msg) } }
                cardFiles = dump.files
                val parsed = CardDataParser.parse(dump.files)
                lastParsed = parsed
                sessionStartMs = System.currentTimeMillis()
                showState(parsed)
            } catch (e: Exception) {
                appendLog("Помилка зчитування: ${e.message}")
            }
            updateUiState()
        }
    }

    private fun showState(parsed: CardDataParser.Parsed) {
        modeText.text = "Режим роботи: ${parsed.currentActivity.label}"
        val remaining = DrivingTimeCalculator.remaining(
            dailyDrivingSoFarMinutes = parsed.dailyDrivingMinutes,
            weeklyDrivingSoFarMinutes = parsed.dailyDrivingMinutes,
            minutesSinceLastBreak = 0,
            spanMinutes = DrivingTimeCalculator.minutesOf(System.currentTimeMillis() - sessionStartMs)
        )
        timeText.text = buildString {
            append("Залишок часу:\n")
            append("• добове керування (9 год): ${DrivingTimeCalculator.formatMinutes(remaining.dailyDrivingLeftMinutes)}\n")
            append("• тижневе керування (56 год): ${DrivingTimeCalculator.formatMinutes(remaining.weeklyDrivingLeftMinutes)}\n")
            append("• до перерви (4:30): ${DrivingTimeCalculator.formatMinutes(remaining.untilBreakMinutes)}\n")
            append("• до добового відпочинку (13 год): ${DrivingTimeCalculator.formatMinutes(remaining.untilDailyRestMinutes)}")
        }
        appendLog("Картка: ${parsed.holderName}, № ${parsed.cardNumber}, дійсна до ${parsed.cardValidUntil}")
    }

    private fun exportDdd() {
        if (cardFiles.isEmpty()) {
            Toast.makeText(this, "Немає зчитаних даних", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) { DddExporter.build(cardFiles) }
                val path = withContext(Dispatchers.IO) { DddExporter.save(applicationContext, bytes) }
                appendLog("Експортовано: $path (${bytes.size} Б)")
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
        exportButton.isEnabled = cardFiles.isNotEmpty()
        disconnectButton.isEnabled = connected
        if (!connected) statusText.text = getString(R.string.status_idle)
    }

    private fun appendLog(message: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        logBuilder.append('[').append(stamp).append("] ").append(message).append('\n')
        if (logBuilder.length > 16_000) {
            logBuilder.delete(0, logBuilder.length - 8_000)
        }
        logText.text = logBuilder.toString()
    }

    override fun onDestroy() {
        super.onDestroy()
        link.disconnect()
    }
}
