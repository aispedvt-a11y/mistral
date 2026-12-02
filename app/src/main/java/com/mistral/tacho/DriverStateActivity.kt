package com.mistral.tacho

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.mistral.tacho.ble.TachographLink
import com.mistral.tacho.tacho.LiveReader
import com.mistral.tacho.tacho.Uds
import kotlinx.coroutines.launch

/**
 * Окрема сторінка аналізу поточного стану водія: режим, швидкість, безперервне
 * водіння, залишок до обов'язкової перерви, денні/тижневі ліміти (Рег. 561/2006).
 *
 * Сторінка самостійно підключається до каналу DIAGNOSTICS (LIVE) вибраного
 * тахографа, зчитує DIDs і одразу відключається — це швидка операція без
 * зчитування картки. Денні/тижневі DIDs цей тахограф може мовчки ігнорувати —
 * тоді показуємо ліміти без розрахунку залишку.
 */
class DriverStateActivity : AppCompatActivity() {

    private lateinit var link: TachographLink
    private var deviceAddress: String? = null

    private lateinit var statusText: TextView
    private lateinit var modeText: TextView
    private lateinit var speedText: TextView
    private lateinit var continuousText: TextView
    private lateinit var breakLeftText: TextView
    private lateinit var breakText: TextView
    private lateinit var dailyText: TextView
    private lateinit var dailyLeftText: TextView
    private lateinit var weeklyText: TextView
    private lateinit var weeklyLeftText: TextView
    private lateinit var logText: TextView
    private lateinit var refreshButton: Button

    private val logBuilder = StringBuilder()

    @SuppressLint("MissingPermission")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_driver_state)

        deviceAddress = intent.getStringExtra(EXTRA_DEVICE_ADDRESS)

        link = TachographLink(this)
        link.logger = TachographLink.Logger { msg -> runOnUiThread { logLine(msg) } }

        statusText = findViewById(R.id.dsStatusText)
        modeText = findViewById(R.id.dsModeText)
        speedText = findViewById(R.id.dsSpeedText)
        continuousText = findViewById(R.id.dsContinuousText)
        breakLeftText = findViewById(R.id.dsBreakLeftText)
        breakText = findViewById(R.id.dsBreakText)
        dailyText = findViewById(R.id.dsDailyText)
        dailyLeftText = findViewById(R.id.dsDailyLeftText)
        weeklyText = findViewById(R.id.dsWeeklyText)
        weeklyLeftText = findViewById(R.id.dsWeeklyLeftText)
        logText = findViewById(R.id.dsLogText)
        refreshButton = findViewById(R.id.refreshButton)

        findViewById<Button>(R.id.backButton).setOnClickListener { finish() }
        refreshButton.setOnClickListener { refresh() }

        if (deviceAddress == null) {
            statusText.text = "Тахограф не вибраний — поверніться і виберіть пристрій"
            refreshButton.isEnabled = false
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
            statusText.text = "Немає дозволу Bluetooth — відкрийте головний екран і надайте дозвіл"
            return
        }
        refreshButton.isEnabled = false
        statusText.text = "Підключення до тахографа…"
        lifecycleScope.launch {
            try {
                val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                val device = adapter.getRemoteDevice(address)
                link.connect(device, TachographLink.Channel.DIAGNOSTICS)
                statusText.text = "Підключено: ${link.connectedName ?: address}"

                val live = LiveReader(link).readLiveState { msg -> logLine(msg) }
                updateFields(live)

                // Канал відкрито і сесія активна — швидко запитуємо швидкість
                // (F902 відповідає стабільно; readLiveState використав той самий
                // DID під час перевірки нерухомості, тому відповідь очікувана).
                val speedResp = link.sendUds(Uds.readDid(Uds.Dids.TACHOGRAPH_VEHICLE_SPEED))
                if (speedResp != null) {
                    val check = Uds.classifySpeed(speedResp)
                    if (check.valid) {
                        speedText.text = String.format("Швидкість: %.1f км/год", Uds.speedKmh(check.payload))
                    }
                }

                // Коректне закриття LIVE-каналу (кредит 0xFF) перед відключенням.
                try {
                    link.closeFlowControl()
                } catch (_: Exception) {
                }
            } catch (e: Exception) {
                statusText.text = "Помилка: ${e.message}"
            } finally {
                try {
                    link.disconnectQuietly()
                } catch (_: Exception) {
                }
                refreshButton.isEnabled = true
            }
        }
    }

    private fun updateFields(live: LiveReader.LiveState) {
        modeText.text = "Режим: ${Uds.activityLabel(live.activity ?: "unknown")}"

        val cont = live.continuousMinutes
        if (cont != null) {
            continuousText.text = String.format("Безперервне водіння: %d год %02d хв", cont / 60, cont % 60)
            val left = CONTINUOUS_LIMIT_MIN - cont
            breakLeftText.text = if (left > 0) {
                String.format("До обов'язкової перерви (4,5 год): %d хв", left)
            } else {
                "4,5 год водіння вичерпано — ПОТРІБНА ПЕРЕРВА 45 хв"
            }
        } else {
            continuousText.text = "Безперервне водіння: недоступно"
            breakLeftText.text = "До обов'язкової перерви (4,5 год): недоступно"
        }

        val brk = live.breakMinutes
        breakText.text = if (brk != null) {
            String.format("Поточна перерва: %d год %02d хв (повний відпочинок = 45 хв)", brk / 60, brk % 60)
        } else {
            "Поточна перерва: недоступно"
        }

        val daily = live.dailyMinutes
        if (daily != null) {
            dailyText.text = String.format("Денне водіння: %d год %02d хв", daily / 60, daily % 60)
            val left = DAILY_LIMIT_MIN - daily
            dailyLeftText.text = if (left > 0) {
                String.format(
                    "Залишок денного водіння: %d год %02d хв (9 год; до 10 год — двічі на тиждень)",
                    left / 60, left % 60
                )
            } else {
                "ДЕННИЙ ЛІМІТ 9 год ВИЧЕРПАНО"
            }
        } else {
            dailyText.text = "Денне водіння: тахограф не віддає DID F99A"
            dailyLeftText.text = "Залишок денного водіння: недоступно"
        }

        val weekly = live.weeklyMinutes
        if (weekly != null) {
            weeklyText.text = String.format("Тижневе водіння: %d год %02d хв", weekly / 60, weekly % 60)
            val left = WEEKLY_LIMIT_MIN - weekly
            weeklyLeftText.text = if (left > 0) {
                String.format("Залишок тижневого водіння: %d год %02d хв (з 56 год)", left / 60, left % 60)
            } else {
                "ТИЖНЕВИЙ ЛІМІТ 56 год ВИЧЕРПАНО"
            }
        } else {
            weeklyText.text = "Тижневе водіння: тахограф не віддає DID F99B"
            weeklyLeftText.text = "Залишок тижневого водіння: недоступно"
        }
    }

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
