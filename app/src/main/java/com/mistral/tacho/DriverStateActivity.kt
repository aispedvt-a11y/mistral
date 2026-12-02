package com.mistral.tacho

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.mistral.tacho.ble.TachographLink
import com.mistral.tacho.tacho.CardParser
import com.mistral.tacho.tacho.LiveReader
import com.mistral.tacho.tacho.Uds
import kotlinx.coroutines.launch

/**
 * Вкладка «Стан водія» — ЧЕСНИЙ інтерфейс: показуємо лише те, що цей тахограф
 * реально віддає по LIVE-каналу, і прямо позначаємо, чого він не віддає.
 *
 * Надійні джерела (DTCO-KN 7631K):
 *  - F902 швидкість → статус «ЇДЕТЕ / СТОЇТЕ»;
 *  - F923 безперервне водіння (хв) → залишок до обов'язкової перерви 45 хв.
 * Цей тахограф НЕ віддає F903 (режим роботи); F925/F99A/F99B — перевіряються
 * щосесії, і якщо відповідають, дані показуються.
 */
class DriverStateActivity : AppCompatActivity() {

    private lateinit var link: TachographLink
    private var deviceAddress: String? = null

    private lateinit var statusText: TextView
    private lateinit var speedText: TextView
    private lateinit var updatedAtText: TextView
    private lateinit var breakLeftText: TextView
    private lateinit var breakProgress: ProgressBar
    private lateinit var continuousText: TextView
    private lateinit var breakHintText: TextView
    private lateinit var sourcesText: TextView
    private lateinit var logText: TextView
    private lateinit var refreshButton: Button

    private val logBuilder = StringBuilder()

    /** Імпорт .ddd з файлу (SAF) — перевірка аналітики на реальних файлах. */
    private val importLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) importDdd(uri)
    }

    private fun importDdd(uri: android.net.Uri) {
        lifecycleScope.launch {
            try {
                val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalStateException("Не вдалося відкрити файл")
                }
                logLine("Імпорт .ddd: ${bytes.size} Б")
                val info = CardParser.parse(bytes)
                CardStore.info = info
                logLine("EF-файлів: ${info.fileCount}, добових записів: ${info.dailyActivities.size}")
                info.fullName?.let { logLine("Водій: $it") }
                info.licenceAuthority?.takeIf { it.isNotBlank() }?.let { logLine("Орган видачі: $it") }
                info.dailyActivities.take(5).forEach { d ->
                    logLine(
                        String.format(
                            "День %02d.%02d.%04d: водіння %d хв, робота %d хв, доступний %d хв, відпочинок %d хв",
                            d.day, d.month, d.year, d.drivingMinutes, d.workMinutes,
                            d.availableMinutes, d.restMinutes
                        )
                    )
                }
                statusText.text = "Картка з файлу"
                statusText.setTextColor(colorOf(R.color.ds_blue))
                updatedAtText.text = "Імпорт: ${bytes.size} Б"
                try {
                    renderCard()
                } catch (e: Exception) {
                    logLine("Помилка показу картки: ${e.message}")
                }
            } catch (e: Exception) {
                logLine("Помилка імпорту: ${e.message}")
                statusText.text = "Помилка імпорту"
                statusText.setTextColor(colorOf(R.color.ds_red))
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_driver_state)

        deviceAddress = intent.getStringExtra(EXTRA_DEVICE_ADDRESS)
            ?: getSharedPreferences(MainActivity.PREFS_NAME, MODE_PRIVATE)
                .getString(MainActivity.KEY_LAST_DEVICE, null)

        link = TachographLink(this)
        link.logger = TachographLink.Logger { msg -> runOnUiThread { logLine(msg) } }

        statusText = findViewById(R.id.dsStatusText)
        speedText = findViewById(R.id.dsSpeedText)
        updatedAtText = findViewById(R.id.dsUpdatedAtText)
        breakLeftText = findViewById(R.id.dsBreakLeftText)
        breakProgress = findViewById(R.id.dsBreakProgress)
        continuousText = findViewById(R.id.dsContinuousText)
        breakHintText = findViewById(R.id.dsBreakHintText)
        sourcesText = findViewById(R.id.dsSourcesText)
        logText = findViewById(R.id.dsLogText)
        refreshButton = findViewById(R.id.refreshButton)

        findViewById<Button>(R.id.backButton).setOnClickListener { finish() }
        findViewById<Button>(R.id.importButton).setOnClickListener {
            importLauncher.launch(arrayOf("*/*"))
        }
        refreshButton.setOnClickListener { refresh() }

        if (deviceAddress == null) {
            statusText.text = "Немає пристрою"
            logLine("Тахограф не вибраний: запустіть пошук і виберіть пристрій на головному екрані")
        } else {
            refresh()
        }
    }

    @SuppressLint("MissingPermission")
    private fun refresh() {
        val address = deviceAddress ?: return
        val hasPermission = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.BLUETOOTH_CONNECT
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            statusText.text = "Немає дозволу Bluetooth"
            return
        }
        refreshButton.isEnabled = false
        statusText.text = "Підключення…"
        statusText.setTextColor(colorOf(R.color.ds_text_dim))
        lifecycleScope.launch {
            var speedKmh: Double? = null
            var live: LiveReader.LiveState? = null
            try {
                val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                    ?: throw IllegalStateException("Bluetooth недоступний на цьому пристрої")
                val device = adapter.getRemoteDevice(address)
                link.connect(device, TachographLink.Channel.DIAGNOSTICS)

                live = LiveReader(link).readLiveState { msg -> logLine(msg) }

                // Швидкість — найнадійніший DID, читаємо останньою (сесія активна).
                val speedResp = link.sendUds(Uds.readDid(Uds.Dids.TACHOGRAPH_VEHICLE_SPEED))
                if (speedResp != null) {
                    val check = Uds.classifySpeed(speedResp)
                    if (check.valid) speedKmh = Uds.speedKmh(check.payload)
                }

                try {
                    link.closeFlowControl()
                } catch (_: Exception) {
                }
            } catch (e: Exception) {
                statusText.text = "ПОМИЛКА ЗВ'ЯЗКУ"
                statusText.setTextColor(colorOf(R.color.ds_red))
                logLine("Помилка: ${e.message}")
            } finally {
                try {
                    link.disconnectQuietly()
                } catch (_: Exception) {
                }
                refreshButton.isEnabled = true
            }
            live?.let {
                try {
                    render(it, speedKmh)
                } catch (e: Exception) {
                    logLine("Помилка показу даних: ${e.message}")
                }
            }
        }
    }

    private fun render(live: LiveReader.LiveState, speedKmh: Double?) {
        val now = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())

        // --- Статус зараз: тільки з швидкості (режим F903 цей тахограф не віддає) ---
        val kmh = speedKmh ?: 0.0
        if (speedKmh != null) {
            if (kmh > 0.5) {
                statusText.text = "ЇДЕТЕ"
                statusText.setTextColor(colorOf(R.color.ds_green))
            } else {
                statusText.text = "СТОЇТЕ"
                statusText.setTextColor(colorOf(R.color.ds_blue))
            }
            speedText.text = String.format("Швидкість: %.0f км/г", kmh)
        } else {
            statusText.text = "НЕМАЄ ДАНИХ"
            statusText.setTextColor(colorOf(R.color.ds_red))
            speedText.text = "Швидкість: недоступно"
        }
        updatedAtText.text = "Оновлено о $now"

        // --- Головний розрахунок: залишок до перерви 45 хв (ліміт 270 хв водіння) ---
        val cont = live.continuousMinutes
        if (cont != null) {
            val left = (CONTINUOUS_LIMIT_MIN - cont)
            continuousText.text = String.format(
                "Безперервне водіння: %d год %02d хв з 4:30", cont / 60, cont % 60
            )
            breakProgress.progress = cont.coerceIn(0, CONTINUOUS_LIMIT_MIN)
            when {
                left <= 0 -> {
                    breakLeftText.text = "ЗАРАЗ"
                    breakLeftText.setTextColor(colorOf(R.color.ds_red))
                    tintProgress(breakProgress, colorOf(R.color.ds_red))
                    breakHintText.text = "4,5 год водіння вичерпано — потрібна перерва 45 хв. Рух далі — порушення."
                }
                left <= 15 -> {
                    breakLeftText.text = "$left хв"
                    breakLeftText.setTextColor(colorOf(R.color.ds_red))
                    tintProgress(breakProgress, colorOf(R.color.ds_red))
                    breakHintText.text = "Критично мало — плануйте зупинку."
                }
                left <= 60 -> {
                    breakLeftText.text = "$left хв"
                    breakLeftText.setTextColor(colorOf(R.color.ds_amber))
                    tintProgress(breakProgress, colorOf(R.color.ds_amber))
                    breakHintText.text = ""
                }
                else -> {
                    breakLeftText.text = String.format("%d год %02d хв", left / 60, left % 60)
                    breakLeftText.setTextColor(colorOf(R.color.ds_green))
                    tintProgress(breakProgress, colorOf(R.color.ds_green))
                    breakHintText.text = ""
                }
            }
        } else {
            breakLeftText.text = "—"
            breakLeftText.setTextColor(colorOf(R.color.ds_text_dim))
            breakProgress.progress = 0
            continuousText.text = "Безперервне водіння: тахограф не відповів (F923)"
            breakHintText.text = "Спробуйте «Оновити» ще раз — іноді перший запит після підключення втрачається."
        }

        // --- Картка водія (.ddd) ---
        try {
            renderCard()
        } catch (e: Exception) {
            logLine("Помилка показу картки: ${e.message}")
        }

        // --- Чесний блок джерел ---
        sourcesText.text = buildString {
            append(sourceLine("F902 швидкість", speedKmh != null))
            append(sourceLine("F923 безперервне водіння", live.continuousMinutes != null))
            append(sourceLine("F925 поточна перерва", live.breakMinutes != null))
            append(sourceLine("F99A денне водіння", live.dailyMinutes != null))
            append(sourceLine("F99B тижневе водіння", live.weeklyMinutes != null))
            append(sourceLine("F903 режим роботи", live.activity != null))
        }
    }

    private fun renderCard() {
        val cardName = findViewById<TextView>(R.id.dsCardNameText)
        val cardMeta = findViewById<TextView>(R.id.dsCardMetaText)
        val dailyDriving = findViewById<TextView>(R.id.dsDailyDrivingText)
        val dailyLeft = findViewById<TextView>(R.id.dsDailyLeftText)
        val dayLabel = findViewById<TextView>(R.id.dsDayLabelText)
        val strip = findViewById<ActivityStripView>(R.id.dsActivityStrip)

        val info = CardStore.info
        if (info == null) {
            cardName.text = "Картку ще не зчитано"
            cardName.setTextColor(colorOf(R.color.ds_text_dim))
            dailyDriving.text = ""
            dailyLeft.text = ""
            dayLabel.text = ""
            strip.timeline = null
            strip.invalidate()
            return
        }
        cardName.setTextColor(colorOf(R.color.ds_text))
        cardName.text = info.fullName ?: "Дані картки отримано"
        val lastDl = info.lastDownloadEpochSec
        val dlText = if (lastDl != null && lastDl > 0) {
            " картку зчитано " + java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US)
                .format(java.util.Date(lastDl * 1000))
        } else ""
        cardMeta.text = "Записів-файлів: ${info.fileCount},$dlText" +
            (info.licenceAuthority?.takeIf { it.isNotBlank() }?.let { " • $it" } ?: "")

        val daily = CardParser.latestDaily(info.dailyActivities)
        if (daily == null) {
            dailyDriving.text = ""
            dailyLeft.text = "Записів активності в картці не знайдено"
            dayLabel.text = ""
            strip.timeline = null
            strip.invalidate()
            return
        }
        dailyDriving.text = String.format(
            "Денне водіння: %d год %02d хв", daily.drivingMinutes / 60, daily.drivingMinutes % 60
        )
        val left = (DAILY_LIMIT_MIN - daily.drivingMinutes)
        dailyLeft.text = when {
            left <= 0 -> "ДЕННИЙ ЛІМІТ 9 год ВИЧЕРПАНО"
            else -> String.format(
                "Залишок: %d год %02d хв з 9:00 (10 год — двічі на тиждень) • відпочинок за день: %d год %02d хв",
                left / 60, left % 60, daily.restMinutes / 60, daily.restMinutes % 60
            )
        }
        dailyLeft.setTextColor(
            if (left <= 0) colorOf(R.color.ds_red) else colorOf(R.color.ds_text_dim)
        )
        dayLabel.text = String.format("Хронологія %02d.%02d.%04d", daily.day, daily.month, daily.year)
        strip.timeline = daily.timeline
        strip.invalidate()
    }

    private fun sourceLine(label: String, ok: Boolean): String =
        if (ok) "✓ $label — віддає\n" else "✗ $label — не віддає\n"

    private fun tintProgress(bar: ProgressBar, color: Int) {
        bar.progressTintList = ColorStateList.valueOf(color)
    }

    private fun colorOf(id: Int): Int = ContextCompat.getColor(this, id)

    private fun logLine(message: String) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())
        logBuilder.append("[").append(stamp).append("] ").append(message).append('\n')
        logText.text = logBuilder.toString()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            link.disconnectQuietly()
        } catch (_: Exception) {
        }
    }

    companion object {
        const val EXTRA_DEVICE_ADDRESS = "device_address"

        /** Ліміт безперервного водіння до обов'язкової перерви: 4,5 год. */
        const val CONTINUOUS_LIMIT_MIN = 270

        /** Стандартний денний ліміт водіння: 9 год. */
        const val DAILY_LIMIT_MIN = 540

        /** Тижневий ліміт водіння: 56 год. */
        const val WEEKLY_LIMIT_MIN = 3360
    }
}
