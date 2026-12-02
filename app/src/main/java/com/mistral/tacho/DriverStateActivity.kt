package com.mistral.tacho

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.widget.Button
import android.widget.ProgressBar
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
 * тахографа, зчитує DIDs і одразу відключається — швидка операція без
 * зчитування картки. Якщо тахограф не вибрано явно — використовуємо адресу
 * останнього вибраного (SharedPreferences), щоб сторінка працювала з одного дотику.
 */
class DriverStateActivity : AppCompatActivity() {

    private lateinit var link: TachographLink
    private var deviceAddress: String? = null

    private lateinit var statusText: TextView
    private lateinit var modeText: TextView
    private lateinit var modeDot: android.view.View
    private lateinit var speedText: TextView
    private lateinit var continuousText: TextView
    private lateinit var breakLeftText: TextView
    private lateinit var breakProgress: ProgressBar
    private lateinit var breakText: TextView
    private lateinit var dailyText: TextView
    private lateinit var dailyLeftText: TextView
    private lateinit var dailyProgress: ProgressBar
    private lateinit var weeklyText: TextView
    private lateinit var weeklyLeftText: TextView
    private lateinit var weeklyProgress: ProgressBar
    private lateinit var logText: TextView
    private lateinit var refreshButton: Button

    private val logBuilder = StringBuilder()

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
        modeText = findViewById(R.id.dsModeText)
        modeDot = findViewById(R.id.dsModeDot)
        speedText = findViewById(R.id.dsSpeedText)
        continuousText = findViewById(R.id.dsContinuousText)
        breakLeftText = findViewById(R.id.dsBreakLeftText)
        breakProgress = findViewById(R.id.dsBreakProgress)
        breakText = findViewById(R.id.dsBreakText)
        dailyText = findViewById(R.id.dsDailyText)
        dailyLeftText = findViewById(R.id.dsDailyLeftText)
        dailyProgress = findViewById(R.id.dsDailyProgress)
        weeklyText = findViewById(R.id.dsWeeklyText)
        weeklyLeftText = findViewById(R.id.dsWeeklyLeftText)
        weeklyProgress = findViewById(R.id.dsWeeklyProgress)
        logText = findViewById(R.id.dsLogText)
        refreshButton = findViewById(R.id.refreshButton)

        findViewById<Button>(R.id.backButton).setOnClickListener { finish() }
        refreshButton.setOnClickListener { refresh() }

        if (deviceAddress == null) {
            statusText.text = "Тахограф не вибраний: поверніться, запустіть пошук і виберіть пристрій"
            logLine("Немає адреси пристрою — оновіть список і виберіть тахограф")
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
            statusText.text = "Немає дозволу Bluetooth: відкрийте головний екран і надайте дозвіл"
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

                // Швидкість (F902 відповідає стабільно; сесія ще активна).
                var speedKmh = 0.0
                val speedResp = link.sendUds(Uds.readDid(Uds.Dids.TACHOGRAPH_VEHICLE_SPEED))
                if (speedResp != null) {
                    val check = Uds.classifySpeed(speedResp)
                    if (check.valid) speedKmh = Uds.speedKmh(check.payload)
                }
                updateFields(live, speedKmh)

                // Коректне закриття LIVE-каналу (кредит 0xFF) перед відключенням.
                try {
                    link.closeFlowControl()
                } catch (_: Exception) {
                }
            } catch (e: Exception) {
                statusText.text = "ПОМИЛКА: ${e.message}"
                logLine("Помилка: ${e.message}")
            } finally {
                try {
                    link.disconnectQuietly()
                } catch (_: Exception) {
                }
                refreshButton.isEnabled = true
            }
        }
    }

    private fun updateFields(live: LiveReader.LiveState, speedKmh: Double) {
        // Режим + кольорова крапка. Цей DTCO не віддає DID F903 (режим), тому
        // якщо швидкість > 0 — водіння очевидне з фізики, показуємо його.
        var activity = live.activity ?: "unknown"
        var inferred = false
        if (activity == "unknown" && speedKmh > 0.5) {
            activity = "drive"
            inferred = true
        }
        modeText.text = Uds.activityLabel(activity).uppercase() + if (inferred) " (за швидкістю)" else ""
        val dotColor = when (activity) {
            "rest" -> colorOf(R.color.ds_blue)
            "available" -> colorOf(R.color.ds_amber)
            "work" -> colorOf(R.color.ds_orange)
            "drive" -> colorOf(R.color.ds_green)
            else -> colorOf(R.color.ds_text_dim)
        }
        modeDot.backgroundTintList = ColorStateList.valueOf(dotColor)
        modeText.setTextColor(
            if (activity == "unknown" && !inferred) colorOf(R.color.ds_text_dim)
            else colorOf(R.color.ds_text)
        )
        // Швидкість у картці режиму.
        speedText.text = String.format("%.0f км/г", speedKmh)

        // Безперервне водіння + залишок до перерви.
        val cont = live.continuousMinutes
        if (cont != null) {
            val left = (CONTINUOUS_LIMIT_MIN - cont).coerceAtLeast(0)
            continuousText.text = String.format("Безперервне водіння: %d год %02d хв", cont / 60, cont % 60)
            breakLeftText.text = formatRemaining(left, "перерва ЗАРАЗ")
            breakLeftText.setTextColor(colorForUrgency(left, 15, 60))
            breakProgress.progress = cont.coerceAtMost(CONTINUOUS_LIMIT_MIN)
            tintProgress(breakProgress, colorForUrgency(left, 15, 60))
        } else {
            continuousText.text = "Безперервне водіння: недоступно"
            breakLeftText.text = "—"
            breakLeftText.setTextColor(colorOf(R.color.ds_text_dim))
        }

        val brk = live.breakMinutes
        breakText.text = if (brk != null) {
            String.format("Поточна перерва: %d год %02d хв (повна = 45 хв)", brk / 60, brk % 60)
        } else {
            "Поточна перерва: недоступно"
        }

        // Денне водіння.
        val daily = live.dailyMinutes
        if (daily != null) {
            val left = (DAILY_LIMIT_MIN - daily).coerceAtLeast(0)
            dailyLeftText.text = formatRemaining(left, "ліміт 9 год вичерпано")
            dailyLeftText.setTextColor(colorForUrgency(left, 30, 90))
            dailyProgress.progress = daily.coerceAtMost(DAILY_LIMIT_MIN)
            tintProgress(dailyProgress, colorForUrgency(left, 30, 90))
            dailyText.text = String.format(
                "Використано: %d год %02d хв (до 10 год — двічі на тиждень)", daily / 60, daily % 60
            )
        } else {
            dailyLeftText.text = "—"
            dailyLeftText.setTextColor(colorOf(R.color.ds_text_dim))
            dailyText.text = "Тахограф не віддає денні дані (DID F99A) — точний облік після зчитування картки"
        }

        // Тижневе водіння.
        val weekly = live.weeklyMinutes
        if (weekly != null) {
            val left = (WEEKLY_LIMIT_MIN - weekly).coerceAtLeast(0)
            weeklyLeftText.text = formatRemaining(left, "ліміт 56 год вичерпано")
            weeklyLeftText.setTextColor(colorForUrgency(left, 60, 180))
            weeklyProgress.progress = weekly.coerceAtMost(WEEKLY_LIMIT_MIN)
            tintProgress(weeklyProgress, colorForUrgency(left, 60, 180))
            weeklyText.text = String.format(
                "Використано: %d год %02d хв (два тижні: 90 год)", weekly / 60, weekly % 60
            )
        } else {
            weeklyLeftText.text = "—"
            weeklyLeftText.setTextColor(colorOf(R.color.ds_text_dim))
            weeklyText.text = "Тахограф не віддає тижневі дані (DID F99B) — точний облік після зчитування картки"
        }
    }

    /** «X год Y хв» або «X хв», якщо менше години. */
    private fun formatRemaining(minutes: Int, exhaustedLabel: String): String = when {
        minutes <= 0 -> exhaustedLabel
        minutes >= 60 -> String.format("%d год %02d хв", minutes / 60, minutes % 60)
        else -> String.format("%d хв", minutes)
    }

    /** Колір за терміновістю: багато часу — зелений, мало — жовтий, критично — червоний. */
    private fun colorForUrgency(leftMinutes: Int, warnMin: Int, dangerMin: Int): Int = when {
        leftMinutes <= warnMin -> colorOf(R.color.ds_red)
        leftMinutes <= dangerMin -> colorOf(R.color.ds_amber)
        else -> colorOf(R.color.ds_green)
    }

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
