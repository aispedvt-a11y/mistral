package com.mistral.tacho

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.content.ClipData
import android.content.ClipboardManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import com.mistral.tacho.ble.TachographLink
import com.mistral.tacho.export.DddExporter
import com.mistral.tacho.export.GitHubLogSender
import com.mistral.tacho.tacho.CardParser
import com.mistral.tacho.tacho.CardReader
import com.mistral.tacho.tacho.LiveReader
import com.mistral.tacho.tacho.Uds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var link: TachographLink
    private val devices = ArrayList<BluetoothDevice>()
    private val deviceLabels = ArrayList<String>()
    private lateinit var devicesAdapter: ArrayAdapter<String>
    private var selectedDevice: BluetoothDevice? = null

    private var cardPayload: ByteArray? = null

    /** Wake lock на час зчитування: без нього Android засинає і довга передача обривається. */
    private var readWakeLock: PowerManager.WakeLock? = null

    private lateinit var statusText: TextView
    private lateinit var modeText: TextView
    private lateinit var timeText: TextView
    private lateinit var logText: TextView
    private lateinit var logScroll: NestedScrollView
    private lateinit var readProgress: android.widget.ProgressBar
    private lateinit var progressText: TextView
    private lateinit var copyLogButton: Button
    private lateinit var tokenInput: EditText
    private lateinit var autoSendCheck: CheckBox
    private lateinit var sendLogButton: Button
    private lateinit var scanButton: Button
    private lateinit var connectButton: Button
    private lateinit var readCardButton: Button
    private lateinit var exportButton: Button
    private lateinit var disconnectButton: Button
    private lateinit var driverStateButton: Button
    private lateinit var mainImportButton: Button

    /** Вибір .ddd-файлу з пам'яті телефону — працює без з'єднання з тахографом. */
    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importDddFile(uri)
        }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            if (granted.values.all { it }) {
                appendLog("Дозволи надано")
            } else {
                appendLog("Без дозволів Bluetooth робота неможлива")
            }
        }

    /** Екран показує лише останні N рядків; повний лог живе в AppLog (GitHub-відправка). */
    private val UI_LOG_MAX_LINES = 120
    private val LOG_FLUSH_MS = 300L
    private val logBuilder = StringBuilder()

    companion object {
        private const val LIVE_TO_DOWNLOAD_SETTLE_MS = 5_000L
        const val PREFS_NAME = "mistral_settings"
        private const val KEY_TOKEN = "github_token"
        private const val KEY_AUTO_SEND = "auto_send_logs"

        /** Адреса останнього вибраного тахографа — для сторінки «Стан водія». */
        const val KEY_LAST_DEVICE = "last_device_address"
    }

    /** Повертаємо дзеркалення BLE/протокольних логів на головний екран після
     *  повернення зі "Стану водія" (там logger перевизначається на власний). */
    override fun onResume() {
        super.onResume()
        attachLogger()
    }

    private fun attachLogger() {
        link.logger = TachographLink.Logger { msg -> runOnUiThread { mirrorLog(msg) } }
    }

    @SuppressLint("MissingPermission")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        link = TachographLink.getInstance(this)
        attachLogger()

        statusText = findViewById(R.id.statusText)
        modeText = findViewById(R.id.modeText)
        timeText = findViewById(R.id.timeText)
        logText = findViewById(R.id.logText)
        logScroll = findViewById(R.id.logScroll)
        readProgress = findViewById(R.id.readProgress)
        progressText = findViewById(R.id.progressText)
        copyLogButton = findViewById(R.id.copyLogButton)
        copyLogButton.setOnClickListener {
            val cb = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("MistralTacho log", AppLog.dump()))
            Toast.makeText(this, "Лог скопійовано (${AppLog.dump().length} символів)", Toast.LENGTH_SHORT).show()
        }
        tokenInput = findViewById(R.id.tokenInput)
        autoSendCheck = findViewById(R.id.autoSendCheck)
        sendLogButton = findViewById(R.id.sendLogButton)
        scanButton = findViewById(R.id.scanButton)
        connectButton = findViewById(R.id.connectButton)
        readCardButton = findViewById(R.id.readCardButton)
        exportButton = findViewById(R.id.exportButton)
        disconnectButton = findViewById(R.id.disconnectButton)
        driverStateButton = findViewById(R.id.driverStateButton)
        val devicesList = findViewById<ListView>(R.id.devicesList)

        devicesAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, deviceLabels)
        devicesList.adapter = devicesAdapter
        devicesList.setOnItemClickListener { _, _, position, _ ->
            selectedDevice = devices.getOrNull(position)
            connectButton.isEnabled = selectedDevice != null
            appendLog("Вибрано: ${selectedDevice?.name ?: selectedDevice?.address}")
            selectedDevice?.address?.let { addr ->
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                    .putString(KEY_LAST_DEVICE, addr).apply()
            }
        }

        scanButton.setOnClickListener { startScanWithPermissions() }
        connectButton.setOnClickListener { connectSelected() }
        readCardButton.setOnClickListener { readCard() }
        exportButton.setOnClickListener { exportDdd() }
        disconnectButton.setOnClickListener {
            link.disconnect()
            updateUiState()
        }
        driverStateButton.setOnClickListener {
            val addr = selectedDevice?.address
                ?: getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(KEY_LAST_DEVICE, null)
            val intent = android.content.Intent(this, DriverStateActivity::class.java)
            addr?.let { intent.putExtra(DriverStateActivity.EXTRA_DEVICE_ADDRESS, it) }
            startActivity(intent)
        }

        mainImportButton = findViewById(R.id.mainImportButton)
        mainImportButton.setOnClickListener {
            importLauncher.launch(arrayOf("*/*"))
        }

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        tokenInput.setText(prefs.getString(KEY_TOKEN, ""))
        autoSendCheck.isChecked = prefs.getBoolean(KEY_AUTO_SEND, false)
        tokenInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) saveLogSettings()
        }
        autoSendCheck.setOnCheckedChangeListener { _, _ -> saveLogSettings() }
        sendLogButton.setOnClickListener { sendLog(auto = false) }

        requestPermissionsIfNeeded()
        appendLog("Mistral Tacho готовий. Виберіть тахограф у списку після пошуку.")
    }

    /** Імпорт .ddd з файлу: парсинг, збереження в CardStore, видимий результат, авто-перехід до аналітики. */
    private fun importDddFile(uri: android.net.Uri) {
        lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openInputStream(uri)?.use { it.readBytes() }
                } catch (e: Exception) {
                    appendLog("Імпорт: не вдалося прочитати файл: ${e.message}")
                    null
                }
            }
            if (bytes == null || bytes.isEmpty()) {
                statusText.text = "Файл порожній або недоступний"
                return@launch
            }
            val info = CardParser.parse(bytes)
            if (info.fileCount == 0) {
                statusText.text = "Файл не схожий на .ddd"
                appendLog("Імпорт: файл не розпізнано (${bytes.size} Байт)")
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Файл не схожий на .ddd")
                    .setMessage(
                        "Розмір: ${bytes.size} Байт\nПерші байти:\n" +
                            bytes.take(32).joinToString(" ") { "%02X".format(it) }
                    )
                    .setPositiveButton("Зрозуміло", null)
                    .show()
                return@launch
            }
            CardStore.info = info
            withContext(Dispatchers.IO) { CardStore.save(applicationContext, bytes) }
            val last = CardParser.latestDaily(info.dailyActivities)
            appendLog(
                "Картку імпортовано: ${info.fullName ?: "без імені"}, EF-файлів ${info.fileCount}, " +
                    "добових записів ${info.dailyActivities.size}" +
                    (last?.let { ", останній день ${String.format("%02d.%02d.%04d", it.day, it.month, it.year)}" } ?: "")
            )
            statusText.text = "Картку імпортовано: ${info.fullName ?: "дані отримано"}"
            // Одразу показуємо повну аналітику — користувач не має нічого додумувати.
            val addr = selectedDevice?.address
                ?: getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(KEY_LAST_DEVICE, null)
            val intent = android.content.Intent(this@MainActivity, DriverStateActivity::class.java)
            addr?.let { intent.putExtra(DriverStateActivity.EXTRA_DEVICE_ADDRESS, it) }
            startActivity(intent)
        }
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
                // Крок 1 (обов'язковий за польовим еталоном): LIVE-сесія через
                // сервіс Diagnostics — TesterPresent, нерухомість, стан водія.
                link.connect(device, TachographLink.Channel.DIAGNOSTICS)
                statusText.text = "Підключено: ${link.connectedName}"
                val live = LiveReader(link).readLiveState { msg -> runOnUiThread { appendLog(msg) } }
                modeText.text = "Режим: ${Uds.activityLabel(live.activity ?: "unknown")}"
                timeText.text = buildString {
                    live.continuousMinutes?.let { append("безперервне водіння: ").append(it).append(" хв  ") }
                    live.breakMinutes?.let { append("перерва: ").append(it).append(" хв\n") }
                    live.dailyMinutes?.let { append("денне водіння: ").append(it).append(" хв  ") }
                    live.weeklyMinutes?.let { append("тижневе: ").append(it).append(" хв") }
                }.ifBlank { "Дані стану недоступні" }
                appendLog("LIVE: режим ${Uds.activityLabel(live.activity ?: "unknown")}, " +
                    "безперервне=${live.continuousMinutes ?: "?"} хв, перерва=${live.breakMinutes ?: "?"} хв, " +
                    "день=${live.dailyMinutes ?: "?"} хв, тиждень=${live.weeklyMinutes ?: "?"} хв")
            } catch (e: Exception) {
                appendLog("Помилка підключення: ${e.message}")
                statusText.text = getString(R.string.status_idle)
                link.disconnectQuietly()
            }
            updateUiState()
            maybeAutoSendLog()
        }
    }

    private fun readCard() {
        val device = selectedDevice
        if (device == null) {
            appendLog("Немає вибраного тахографа")
            return
        }
        connectButton.isEnabled = false
        readCardButton.isEnabled = false
        exportButton.isEnabled = false
        readProgress.visibility = android.view.View.VISIBLE
        readProgress.isIndeterminate = true
        progressText.visibility = android.view.View.VISIBLE
        progressText.text = "Підготовка…"
        // Довга передача картки: тримаємо CPU активним (до 30 хв), інакше пристрій засинає.
        try {
            readWakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MistralTacho:CardRead")
                .apply { setReferenceCounted(false); acquire(30L * 60L * 1000L) }
        } catch (_: Exception) {
        }
        lifecycleScope.launch {
            try {
                // Крок 2а: розбудження сесії (TesterPresent) + перевірка нерухомості.
                appendLog("Розбудження сесії (TesterPresent)…")
                // З'єднання могло бути вже закрите (після вкладки «Стан водія», яка
                // розриває GATT у finally) — обов'язково відновлюємо канал перед пробудженням.
                if (!link.isConnected) {
                    appendLog("Відновлення з'єднання (канал: діагностика (LIVE))…")
                    link.connect(device, TachographLink.Channel.DIAGNOSTICS)
                }
                // Пробудження сесії з повторами: перший TesterPresent після підключення
                // іноді втрачається, а старе GATT-з'єднання може бути мертвим.
                for (attempt in 1..3) {
                    try {
                        LiveReader(link).wakeAndAssertStationary(assertStationarity = false)
                        break
                    } catch (e: IllegalStateException) {
                        val transient = e.message?.let {
                            it.contains("ТАЙМАУТ") || it.contains("не відповів")
                        } == true
                        appendLog("Пробудження: спроба $attempt з 3 не вдалася (${e.message})")
                        if (!transient || attempt == 3) throw e
                        // Мертве з'єднання — перевідкриваємо канал заново.
                        try {
                            link.disconnectQuietly()
                        } catch (_: Exception) {
                        }
                        // DTCO вимагає паузу, інакше не видає нові кредити на новому з'єднанні.
                        delay(TachographLink.RECONNECT_PAUSE_MS)
                        appendLog("Повторне підключення (канал: діагностика (LIVE))…")
                        link.connect(device, TachographLink.Channel.DIAGNOSTICS)
                    }
                }

                // Крок 2б: коректне закриття LIVE-каналу (кредит 0xFF).
                if (CardStore.hasSavedCard(applicationContext)) {
                    appendLog("Перевірку швидкості пропущено — попереднє зчитування картки вже завершене")
                } else if (!LiveReader(link).gateCardRead { msg -> runOnUiThread { appendLog(msg) } }) {
                    statusText.text = "Транспорт рухається — зчитування відкладено"
                    updateUiState()
                    return@launch
                }

                appendLog("Закриття LIVE-каналу…")
                link.closeFlowControl()

                // Крок 2в: пауза 5 с — обов'язковий settle між каналами.
                delay(LIVE_TO_DOWNLOAD_SETTLE_MS)

                // Крок 3: свіже підключення до сервісу завантаження.
                link.connect(device, TachographLink.Channel.DOWNLOAD)

                // Крок 4: DDP-сесія зчитування картки.
                // ВАЖЛИВО: цикл TREP 06 (збірка фреймів, ACK) — поза Main-потоком.
                // Раніше він жив на Dispatchers.Main і разом із перемальовкою логу
                // затримував ACK за P2-таймер тахографа.
                val transfer = withContext(Dispatchers.Default) {
                    CardReader(link).downloadDriverCard(
                        onProgress = { msg ->
                            runOnUiThread {
                                appendLog(msg)
                                updateTransferProgress(msg)
                            }
                        },
                        onFile = { cumulative, fileNo ->
                            CardStore.save(applicationContext, cumulative)
                            runOnUiThread { appendLog("Сирі дані збережено (файл $fileNo, ${cumulative.size} Б)") }
                        },
                        onPartial = { bytes, fileNo ->
                            CardStore.savePartial(applicationContext, bytes)
                            runOnUiThread { appendLog("Часткові дані збережено (last_card.ddd.partial, файл $fileNo, ${bytes.size} Б)") }
                        }
                    )
                }
                cardPayload = transfer.payload
                // Єдине середовище картки: сирі байти .ddd зберігаємо на диску одразу,
                // щоб вкладка «Стан водія» брала дані звідти навіть після перезапуску.
                withContext(Dispatchers.IO) { CardStore.save(applicationContext, transfer.payload) }
                appendLog("Картку зчитано: ${transfer.payload.size} Б, блоків: ${transfer.submessages}, об'єктів: ${transfer.tlvObjects}")
                statusText.text = "Картку зчитано (${transfer.payload.size} Б)"
                readProgress.isIndeterminate = false
                readProgress.progress = readProgress.max
                progressText.text = "Готово: ${transfer.submessages} блоків, ${"%.1f".format(transfer.payload.size / 1024.0)} КБ"

                // Розбір .ddd і збереження для вкладки «Стан водія».
                try {
                    val info = CardParser.parse(transfer.payload)
                    CardStore.info = info
                    appendLog(
                        "Картка: ${info.fullName ?: "?"}, файлів: ${info.fileCount}, " +
                            "добових записів: ${info.dailyActivities.size}"
                    )
                    CardParser.latestDaily(info.dailyActivities)?.let { d ->
                        appendLog(
                            String.format(
                                "День %02d.%02d: водіння %d хв, відпочинок %d хв",
                                d.day, d.month, d.drivingMinutes, d.restMinutes
                            )
                        )
                    }
                } catch (e: Exception) {
                    appendLog("Розбір .ddd не вдався: ${e.message}")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                appendLog("Зчитування перервано (почато нове підключення)")
                statusText.text = "Зчитування перервано"
            } catch (e: Exception) {
                appendLog("Помилка зчитування: ${e.message}")
                statusText.text = "Помилка зчитування"
            } finally {
                try {
                    readWakeLock?.let { if (it.isHeld) it.release() }
                    readProgress.visibility = android.view.View.GONE
                    progressText.visibility = if (progressText.text.startsWith("Готово")) android.view.View.VISIBLE else android.view.View.GONE
                    exportButton.isEnabled = cardPayload != null
                } catch (_: Exception) {
                }
                readWakeLock = null
                try {
                    link.disconnectQuietly()
                } catch (_: Exception) {
                }
            }
            updateUiState()
            maybeAutoSendLog()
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

    /** Парсить прогрес CardReader ("Отримано 20 блоків, 5020 Б…") в індикатор. */
    private fun updateTransferProgress(msg: String) {
        val m = Regex("(\\d+) блоків, (\\d+) Б").find(msg)
        if (m != null) {
            val blocks = m.groupValues[1].toInt()
            val bytes = m.groupValues[2].toLong()
            progressText.text = String.format("Блок %d • %.1f КБ", blocks, bytes / 1024.0)
        } else if (msg.startsWith("Крок") || msg.contains("запит")) {
            progressText.text = msg
        }
    }

    private fun updateUiState() {
        val connected = link.isConnected
        connectButton.isEnabled = !connected && selectedDevice != null
        readCardButton.isEnabled = connected && selectedDevice != null
        exportButton.isEnabled = cardPayload != null
        disconnectButton.isEnabled = connected
        scanButton.isEnabled = !connected
    }

    private fun saveLogSettings() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putString(KEY_TOKEN, tokenInput.text.toString().trim())
            .putBoolean(KEY_AUTO_SEND, autoSendCheck.isChecked)
            .apply()
    }

    /** Повний текст логу з шапкою про пристрій і версію застосунку. */
    private fun fullLog(): String {
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (_: Exception) {
            "?"
        }
        val header = "Mistral Tacho v$version | ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} | " +
            "Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})\n" +
            "========================================\n"
        return header + AppLog.dump()
    }

    /** Надсилає лог у репозиторій (logs/latest.log). */
    private fun sendLog(auto: Boolean) {
        val token = tokenInput.text.toString().trim()
        if (token.isBlank()) {
            if (!auto) appendLog("Лог не надіслано: введіть GitHub PAT у полі вище")
            return
        }
        lifecycleScope.launch {
            try {
                val text = fullLog()
                val where = withContext(Dispatchers.IO) { GitHubLogSender.send(token, text) }
                if (auto) appendLog("Лог автоматично надіслано: $where")
                else appendLog("Лог надіслано: $where")
            } catch (e: Exception) {
                appendLog("Помилка надсилання логу: ${e.message}")
            }
        }
    }

    private fun maybeAutoSendLog() {
        if (autoSendCheck.isChecked) sendLog(auto = true)
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val pendingLogLines = StringBuilder()
    private var logFlushScheduled = false

    private fun appendLog(message: String) {
        AppLog.log(message)
        scheduleLogLine("[" + stamp() + "] " + message)
    }

    /** Only mirrors the BLE-level line on the screen: the shared AppLog already contains it. */
    private fun mirrorLog(message: String) {
        scheduleLogLine("[" + stamp() + "] " + message)
    }

    /** Батчинг оновлень екранного логу (раз на 300 мс) — раніше кожен BLE-пакет
     *  перемальовував ~1300-рядковий TextView прямо на Main-потоці (до секунд на апдейт),
     *  через що ACK спізнювався за P2-таймер тахографа і передача обривалась. */
    private fun scheduleLogLine(line: String) {
        synchronized(pendingLogLines) { pendingLogLines.append(line).append('\n') }
        if (logFlushScheduled) return
        logFlushScheduled = true
        uiHandler.postDelayed({ flushLog() }, LOG_FLUSH_MS)
    }

    private fun flushLog() {
        logFlushScheduled = false
        val chunk: String
        synchronized(pendingLogLines) {
            if (pendingLogLines.isEmpty()) return
            chunk = pendingLogLines.toString()
            pendingLogLines.setLength(0)
        }
        logBuilder.append(chunk)
        // Тримаємо на екрані лише останні UI_LOG_MAX_LINES рядків.
        var drop = countLines(logBuilder) - UI_LOG_MAX_LINES
        while (drop > 0) {
            val nl = logBuilder.indexOf('\n')
            if (nl < 0) break
            logBuilder.delete(0, nl + 1)
            drop--
        }
        logText.text = logBuilder.toString()
        logScroll.fullScroll(android.view.View.FOCUS_DOWN)
    }

    private fun countLines(sb: StringBuilder): Int {
        var n = 0
        for (i in 0 until sb.length) if (sb[i] == '\n') n++
        return n
    }

    private fun stamp(): String =
        java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
}
