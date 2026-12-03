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
import com.mistral.tacho.tacho.CardAnalytics
import com.mistral.tacho.tacho.CardParser
import com.mistral.tacho.tacho.LiveReader
import com.mistral.tacho.tacho.Uds
import com.mistral.tacho.tacho.Regulation
import com.mistral.tacho.ui.BarGaugeView
import com.mistral.tacho.ui.RingGaugeView
import kotlinx.coroutines.delay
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
    private val refreshInProgress = java.util.concurrent.atomic.AtomicBoolean(false)

    private lateinit var statusText: TextView
    private lateinit var speedText: TextView
    private lateinit var updatedAtText: TextView
    private lateinit var breakLeftText: TextView
    private lateinit var breakProgress: ProgressBar
    private lateinit var continuousText: TextView
    private lateinit var breakHintText: TextView
    private lateinit var breakHeaderText: TextView
    private lateinit var sourcesText: TextView
    private lateinit var logText: TextView
    private lateinit var refreshButton: Button
    private lateinit var weekDrivingText: TextView
    private lateinit var weekLeftText: TextView
    private lateinit var twoWeekText: TextView
    private lateinit var extendedText: TextView
    private lateinit var reducedRestText: TextView
    private lateinit var restNowText: TextView
    private lateinit var optionsText: TextView
    private lateinit var tasksStatusText: TextView
    private lateinit var heroCountdownText: TextView
    private lateinit var heroCountdownLabel: TextView
    private lateinit var heroHintText: TextView
    private lateinit var notesText: TextView
    private lateinit var ringContinuous: RingGaugeView
    private lateinit var ringDaily: RingGaugeView
    private lateinit var ringWeekly: RingGaugeView
    private lateinit var barTwoWeek: BarGaugeView
    private lateinit var shiftUntilText: TextView
    private lateinit var shiftUntilHintText: TextView
    private lateinit var reducedRestsLeftText: TextView
    private lateinit var extendedDaysLeftText: TextView

    /** Остання підтверджена швидкість (для контексту «відпочинок не почато»). */
    private var lastSpeedKmh: Double? = null

    /** Останній LIVE-стан — для панелі варіантів. */
    private var lastLive: LiveReader.LiveState? = null

    /** Час останнього успішного оновлення LIVE-даних. */
    private var lastRefreshTime: String? = null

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
                CardStore.save(applicationContext, bytes)
                logLine("EF-файлів: ${info.fileCount}, добових записів: ${info.dailyActivities.size}")
                if (info.fileCount == 0) {
                    logLine("Структура .ddd не розпізнана — прев'ю перших 32 Б:")
                    logLine(bytes.take(32).joinToString(" ") { "%02X".format(it) })
                    statusText.text = "Файл не схожий на .ddd"
                    statusText.setTextColor(colorOf(R.color.ds_red))
                    updatedAtText.text = "Імпорт: ${bytes.size} Б"
                    return@launch
                }
                info.fullName?.let { logLine("Водій: $it") }
                info.licenceAuthority?.takeIf { it.isNotBlank() }?.let { logLine("Орган видачі: $it") }
                info.dailyActivities.take(5).forEach { d ->
                    logLine(
                        String.format(
                            "День %02d.%02d.%04d: водіння %d хв, робота %d хв, доступний %d хв, відпочинок %d хв, пробіг %d км",
                            d.day, d.month, d.year, d.drivingMinutes, d.workMinutes,
                            d.availableMinutes, d.restMinutes, d.distanceKm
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

        link = TachographLink.getInstance(this)
        link.logger = TachographLink.Logger { msg -> runOnUiThread { mirrorLog(msg) } }

        statusText = findViewById(R.id.dsStatusText)
        speedText = findViewById(R.id.dsSpeedText)
        updatedAtText = findViewById(R.id.dsUpdatedAtText)
        breakLeftText = findViewById(R.id.dsBreakLeftText)
        breakProgress = findViewById(R.id.dsBreakProgress)
        continuousText = findViewById(R.id.dsContinuousText)
        breakHintText = findViewById(R.id.dsBreakHintText)
        breakHeaderText = findViewById(R.id.dsBreakCardHeader)
        sourcesText = findViewById(R.id.dsSourcesText)
        logText = findViewById(R.id.dsLogText)
        refreshButton = findViewById(R.id.refreshButton)
        weekDrivingText = findViewById(R.id.dsWeekDrivingText)
        weekLeftText = findViewById(R.id.dsWeekLeftText)
        twoWeekText = findViewById(R.id.dsTwoWeekText)
        extendedText = findViewById(R.id.dsExtendedText)
        reducedRestText = findViewById(R.id.dsReducedRestText)
        restNowText = findViewById(R.id.dsRestNowText)
        optionsText = findViewById(R.id.dsOptionsText)
        tasksStatusText = findViewById(R.id.dsTasksStatusText)
        heroCountdownText = findViewById(R.id.heroCountdownText)
        heroCountdownLabel = findViewById(R.id.heroCountdownLabel)
        heroHintText = findViewById(R.id.heroHintText)
        notesText = findViewById(R.id.dsNotesText)
        ringContinuous = findViewById(R.id.dsRingContinuous)
        ringDaily = findViewById(R.id.dsRingDaily)
        ringWeekly = findViewById(R.id.dsRingWeekly)
        barTwoWeek = findViewById(R.id.dsBarTwoWeek)
        shiftUntilText = findViewById(R.id.dsShiftUntilText)
        shiftUntilHintText = findViewById(R.id.dsShiftUntilHintText)
        reducedRestsLeftText = findViewById(R.id.dsReducedRestsLeftText)
        extendedDaysLeftText = findViewById(R.id.dsExtendedDaysLeftText)

        // Єдине середовище картки: відновлюємо останню збережену .ddd з диска,
        // щоб аналітика була доступна одразу при відкритті вкладки.
        CardStore.load(this)
        CardStore.info?.let { stored ->
            logLine(
                "Картку відновлено з пам'яті: EF-файлів ${stored.fileCount}, " +
                    "добових записів ${stored.dailyActivities.size}"
            )
            try {
                renderCard()
            } catch (e: Exception) {
                logLine("Помилка показу картки: ${e.message}")
            }
        }

        findViewById<Button>(R.id.backButton).setOnClickListener { finish() }
        findViewById<Button>(R.id.backButtonBottom).setOnClickListener { finish() }
        findViewById<Button>(R.id.importButton).setOnClickListener {
            importLauncher.launch(arrayOf("*/*"))
        }
        refreshButton.setOnClickListener { refresh() }

        if (deviceAddress == null) {
            statusText.text = "Немає пристрою"
            logLine("Тахограф не вибраний: запустіть пошук і виберіть пристрій на головному екрані")
            try {
                renderCard()
            } catch (_: Exception) {
            }
            renderDecisionPanel()
        } else {
            refresh()
        }
    }

    @SuppressLint("MissingPermission")
    private fun refresh() {
        val address = deviceAddress ?: return
        if (!refreshInProgress.compareAndSet(false, true)) {
            logLine("Оновлення вже триває (прослуховування push-каналу) — зачекайте")
            return
        }
        val hasPermission = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.BLUETOOTH_CONNECT
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            statusText.text = "Немає дозволу Bluetooth"
            refreshInProgress.set(false)
            return
        }
        refreshButton.isEnabled = false
        statusText.text = "Підключення…"
        statusText.setTextColor(colorOf(R.color.ds_text_dim))
        lifecycleScope.launch {
            var speedKmh: Double? = null
            var live: LiveReader.LiveState? = null
            val sid = link.currentSessionId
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

                // Показ даних ОДРАЗУ після читання (раніше render стояв після 3-хв паузи).
                live?.let {
                    try {
                        render(it, speedKmh)
                    } catch (e: Exception) {
                        logLine("Помилка показу даних: ${e.message}")
                    }
                }

                // Тихе прослуховування виробничого push-каналу: тримаємо GATT відкритим,
                // НЕ надсилаємо жодних запитів (щоб не виснажувати кредити) і логуємо все,
                // що тахограф шле сам. Саме так працює еталонний застосунок (дані "за 1 с").
                refreshButton.isEnabled = true
                logLine("\u0422\u0438\u0445\u0435 \u043F\u0440\u043E\u0441\u043B\u0443\u0445\u043E\u0432\u0443\u0432\u0430\u043D\u043D\u044F push-\u043A\u0430\u043D\u0430\u043B\u0443 3 \u0445\u0432: \u043F\u043E\u0457\u0434\u044C \u0430\u0431\u043E \u0437\u043C\u0456\u043D\u0438 \u0440\u0435\u0436\u0438\u043C \u2014 \u043B\u043E\u0433\u0443\u044E \u0432\u0441\u0435, \u0449\u043E \u0442\u0430\u0445\u043E\u0433\u0440\u0430\u0444 \u0448\u043B\u0435 \u0441\u0430\u043C (\u0437\u0430\u043F\u0438\u0442\u0456\u0432 \u043D\u0435 \u043D\u0430\u0434\u0441\u0438\u043B\u0430\u044E)")
                delay(180_000L)
                logLine("\u0422\u0438\u0445\u0435 \u043F\u0440\u043E\u0441\u043B\u0443\u0445\u043E\u0432\u0443\u0432\u0430\u043D\u043D\u044F \u0437\u0430\u0432\u0435\u0440\u0448\u0435\u043D\u043E")

                // Якщо з'єднання перехопив iнший екран (зчитування картки) — не втручаємось.
                if (sid == link.currentSessionId) {
                    try {
                        link.closeFlowControl()
                    } catch (_: Exception) {
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Користувач вийшов з екрана під час 3-хв очікування — це НЕ помилка зв'язку.
                throw e
            } catch (e: Exception) {
                statusText.text = "ПОМИЛКА ЗВ'ЯЗКУ"
                statusText.setTextColor(colorOf(R.color.ds_red))
                logLine("Помилка: ${e.message}")
                // Чесно показуємо: даних немає, а не застиглий старий стан.
                lastSpeedKmh = null
                lastLive = null
                try {
                    renderDecisionPanel()
                } catch (_: Exception) {
                }
            } finally {
                // Не розриваємо GATT, який вже використовується новою сесiєю (зчитування картки).
                if (sid == link.currentSessionId) {
                    try {
                        link.disconnectQuietly()
                    } catch (_: Exception) {
                    }
                }
                refreshButton.isEnabled = true
                refreshInProgress.set(false)
            }
        }
    }

    private fun render(live: LiveReader.LiveState, speedKmh: Double?) {
        val now = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        lastSpeedKmh = speedKmh
        lastLive = live
        lastRefreshTime = now

        val info = CardStore.info
        val dailies = info?.dailyActivities ?: emptyList()
        val latest = dailies.maxByOrNull { it.year * 10000 + it.month * 100 + it.day }
        val cardCurrent = latest != null &&
            (latest.year * 10000 + latest.month * 100 + latest.day) == todayKey()
        val stats = if (dailies.isNotEmpty()) CardAnalytics.analyze(dailies) else null

        val st = Regulation.compute(live, speedKmh, stats, cardCurrent, latest?.drivingMinutes)

        // --- HERO ---
        updatedAtText.text = "Оновлено о $now"
        statusText.text = st.modeTitle
        statusText.setTextColor(colorOf(when (st.mode) {
            Regulation.Mode.DRIVING -> R.color.ds_green
            Regulation.Mode.PAUSE -> R.color.ds_blue
            Regulation.Mode.REST -> R.color.ds_blue
            Regulation.Mode.UNKNOWN -> R.color.ds_red
        }))
        heroCountdownText.text = st.countdownText
        heroCountdownText.setTextColor(
            colorOf(if (st.countdownAlert) R.color.ds_red else R.color.ds_text)
        )
        heroCountdownLabel.text = when (st.mode) {
            Regulation.Mode.DRIVING -> "до обов'язкової перерви 45 хв"
            Regulation.Mode.PAUSE -> "пауза триває (перерва 15+30)"
            Regulation.Mode.REST -> "добовий відпочинок триває"
            Regulation.Mode.UNKNOWN -> ""
        }
        heroHintText.text = st.modeHint
        speedText.text = if (speedKmh != null) String.format("Швидкість: %.0f км/г", speedKmh)
                         else "Швидкість: недоступно"

        // --- КІЛЬЦЯ ---
        // 1. Безперервне водіння 4:30
        ringContinuous.max = Regulation.CONTINUOUS_LIMIT
        val contUsed = st.continuousUsedMin
        if (contUsed != null) {
            val cLeft = st.continuousLeftMin ?: 0
            val col = if (cLeft <= 15) R.color.ds_red
                      else if (cLeft <= 60) R.color.ds_orange
                      else R.color.ds_green
            ringContinuous.value = contUsed
            ringContinuous.arcColor = colorOf(col)
            ringContinuous.centerText = Regulation.hm(cLeft)
            ringContinuous.centerTextColor = colorOf(col)
            ringContinuous.subText = "подолано " + Regulation.hm(contUsed)
        } else {
            ringContinuous.value = 0
            ringContinuous.arcColor = colorOf(R.color.ds_track)
            ringContinuous.centerText = "—"
            ringContinuous.centerTextColor = colorOf(R.color.ds_text_dim)
            ringContinuous.subText = "F923 не відповів"
        }
        ringContinuous.label = "БЕЗ ПЕРЕРВИ"

        // 2. Денне водіння (9:00 або 10:00)
        ringDaily.max = st.dailyLimitMin
        val dayUsed = st.dailyUsedMin
        if (dayUsed != null) {
            val dLeft = st.dailyLeftMin ?: 0
            val col = if (dLeft <= 0) R.color.ds_red
                      else if (dLeft <= 60) R.color.ds_orange
                      else R.color.ds_green
            ringDaily.value = dayUsed
            ringDaily.arcColor = colorOf(col)
            ringDaily.centerText = Regulation.hm(dLeft)
            ringDaily.centerTextColor = colorOf(col)
            ringDaily.subText = "подолано " + Regulation.hm(dayUsed) +
                (if (st.dailyLimitMin == Regulation.DAILY_EXT) " (день 10:00)" else "")
        } else {
            ringDaily.value = 0
            ringDaily.arcColor = colorOf(R.color.ds_track)
            ringDaily.centerText = "—"
            ringDaily.centerTextColor = colorOf(R.color.ds_text_dim)
            ringDaily.subText = "F99A не відповів"
        }
        ringDaily.label = "ДЕНЬ " + Regulation.hm(st.dailyLimitMin)

        // 3. Тижневе водіння 56:00
        ringWeekly.max = Regulation.WEEKLY
        val weekUsed = st.weeklyUsedMin
        if (weekUsed != null) {
            val wLeft = st.weeklyLeftMin ?: 0
            val col = if (wLeft <= 0) R.color.ds_red
                      else if (wLeft <= 300) R.color.ds_orange
                      else R.color.ds_green
            ringWeekly.value = weekUsed
            ringWeekly.arcColor = colorOf(col)
            ringWeekly.centerText = Regulation.hm(wLeft)
            ringWeekly.centerTextColor = colorOf(col)
            ringWeekly.subText = "подолано " + Regulation.hm(weekUsed)
        } else {
            ringWeekly.value = 0
            ringWeekly.arcColor = colorOf(R.color.ds_track)
            ringWeekly.centerText = "—"
            ringWeekly.centerTextColor = colorOf(R.color.ds_text_dim)
            ringWeekly.subText = "F99B не відповів"
        }
        ringWeekly.label = "ТИЖДЕНЬ 56:00"

        // 4. Два тижні 90:00 (лінійний)
        val twUsed = st.twoWeekUsedMin
        if (twUsed != null) {
            val twLeft = st.twoWeekLeftMin ?: 0
            barTwoWeek.max = Regulation.TWO_WEEK
            barTwoWeek.value = twUsed
            barTwoWeek.fillColor = colorOf(if (twLeft <= 0) R.color.ds_red else R.color.ds_green)
        } else {
            barTwoWeek.max = Regulation.TWO_WEEK
            barTwoWeek.value = 0
            barTwoWeek.fillColor = colorOf(R.color.ds_track)
        }

        // --- ЗМІНА СЬОГОДНІ ТА ЗАПАСИ ТИЖНЯ ---
        val driveLeftCandidates = listOfNotNull(st.dailyLeftMin, st.weeklyLeftMin, st.twoWeekLeftMin)
        val shiftLeftMin = driveLeftCandidates.minOrNull()
        if (shiftLeftMin != null) {
            val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
            val endCal = java.util.Calendar.getInstance()
            endCal.add(java.util.Calendar.MINUTE, shiftLeftMin)
            shiftUntilText.text = "Максимум водіння — до " + fmt.format(endCal.time)
            shiftUntilText.setTextColor(colorOf(if (shiftLeftMin <= 30) R.color.ds_red else R.color.ds_text))
            val brk = st.continuousLeftMin
            shiftUntilHintText.text = when {
                brk != null && brk in 1 until shiftLeftMin -> {
                    val brkCal = java.util.Calendar.getInstance()
                    brkCal.add(java.util.Calendar.MINUTE, brk)
                    "Але перерва 45 хв буде потрібна о " + fmt.format(brkCal.time) +
                        " (через " + Regulation.hm(brk) + "). " +
                        "Обраховано від найменшого з лімітів: день/тиждень/два тижні."
                }
                else -> "Запас водіння: " + Regulation.hm(shiftLeftMin) +
                    " (найменший з лімітів: день/тиждень/два тижні)."
            }
        } else {
            shiftUntilText.text = "Зміна: невідомо"
            shiftUntilText.setTextColor(colorOf(R.color.ds_text_dim))
            shiftUntilHintText.text = "Потрібні дані: F99A/F99B (LIVE) або свіжа картка .ddd"
        }
        val rrLeft = stats?.reducedRestsUsed?.let { (REDUCED_RESTS_MAX - it).coerceAtLeast(0) }
        if (rrLeft != null) {
            reducedRestsLeftText.text = "Скорочені відпочинки (дев'ятки 9:00): лишилось $rrLeft з $REDUCED_RESTS_MAX між тижневими відпочинками"
            reducedRestsLeftText.setTextColor(colorOf(if (rrLeft == 0) R.color.ds_red else R.color.ds_text))
        } else {
            reducedRestsLeftText.text = "Скорочені відпочинки: невідомо — потрібні дані картки (.ddd)"
            reducedRestsLeftText.setTextColor(colorOf(R.color.ds_text_dim))
        }
        val extLeft = stats?.extendedDaysUsed?.let { (EXTENDED_DAYS_MAX - it).coerceAtLeast(0) }
        if (extLeft != null) {
            extendedDaysLeftText.text = "Десятки (дні по 10:00): лишилось $extLeft з $EXTENDED_DAYS_MAX цього тижня"
            extendedDaysLeftText.setTextColor(colorOf(if (extLeft == 0) R.color.ds_amber else R.color.ds_text))
        } else {
            extendedDaysLeftText.text = "Десятки: невідомо — потрібні дані картки (.ddd)"
            extendedDaysLeftText.setTextColor(colorOf(R.color.ds_text_dim))
        }

        // --- КАРТКА ПЕРЕРВИ/ПАУЗИ ---
        if (st.mode == Regulation.Mode.PAUSE || st.mode == Regulation.Mode.REST) {
            breakHeaderText.text = "ПАУЗА ТРИВАЄ — СХЕМА 15 + 30 ХВ"
            val p = st.pauseElapsedMin ?: 0
            breakLeftText.text = Regulation.hm(p)
            breakLeftText.setTextColor(colorOf(R.color.ds_blue))
            breakProgress.max = Regulation.BREAK_FULL
            breakProgress.progress = p.coerceIn(0, Regulation.BREAK_FULL)
            tintProgress(breakProgress, colorOf(R.color.ds_blue))
            continuousText.text = when {
                st.breakTier45Done -> "✓ Повна перерва 45 хв виконана — 4:30 доступні знову"
                st.breakTier15Done -> "✓ 15 хв зараховано — до повних 45 хв лишилось ${45 - p} хв"
                else -> "Стоїте — час іде в перерву"
            }
        } else if (st.continuousUsedMin != null) {
            breakHeaderText.text = "ДО ПЕРЕРВИ 45 ХВ (ЛІМІТ 4:30 ВОДІННЯ)"
            val cLeft = st.continuousLeftMin ?: 0
            breakLeftText.text = if (cLeft <= 0) "ЗАРАЗ" else Regulation.hm(cLeft)
            val col = if (cLeft <= 15) R.color.ds_red
                      else if (cLeft <= 60) R.color.ds_orange
                      else R.color.ds_green
            breakLeftText.setTextColor(colorOf(col))
            breakProgress.max = Regulation.CONTINUOUS_LIMIT
            breakProgress.progress = st.continuousUsedMin.coerceIn(0, Regulation.CONTINUOUS_LIMIT)
            tintProgress(breakProgress, colorOf(col))
            continuousText.text = "Безперервне водіння: " + Regulation.hm(st.continuousUsedMin) + " з 4:30"
        } else {
            breakHeaderText.text = "ПЕРЕРВА / ВОДІННЯ"
            breakLeftText.text = "—"
            breakLeftText.setTextColor(colorOf(R.color.ds_text_dim))
            breakProgress.progress = 0
            continuousText.text = "Безперервне водіння: невідоме (F923 не відповів)"
        }
        breakHintText.text = if (st.options.isEmpty()) "" else st.options.joinToString("\n") { "• $it" }

        // --- ВАРІАНТИ + ПРИМІТКИ ---
        optionsText.text = if (st.options.isEmpty()) ""
            else st.options.joinToString("\n") { "• $it" }
        notesText.text = if (st.notes.isEmpty()) "" else st.notes.joinToString("\n") { "⚠ $it" }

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
        val daysList = findViewById<TextView>(R.id.dsDaysListText)

        val info = CardStore.info
        if (info == null) {
            cardName.text = "Картку ще не зчитано"
            cardName.setTextColor(colorOf(R.color.ds_text_dim))
            dailyDriving.text = ""
            dailyLeft.text = ""
            dayLabel.text = ""
            strip.timeline = null
            strip.invalidate()
            weekDrivingText.text = ""
            weekLeftText.text = ""
            twoWeekText.text = ""
            extendedText.text = ""
            reducedRestText.text = ""
            restNowText.text = ""
            daysList.text = ""
            renderDecisionPanel()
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

        renderWeekStats(info)

        val daily = CardParser.latestDaily(info.dailyActivities)
        if (daily == null) {
            dailyDriving.text = ""
            dailyLeft.text = ""
            dayLabel.text = ""
            strip.timeline = null
            strip.invalidate()
            daysList.text = "Записів активності в картці не знайдено"
            renderDecisionPanel()
            return
        }
        dailyDriving.text = String.format(
            "Денне водіння: %d год %02d хв%s",
            daily.drivingMinutes / 60, daily.drivingMinutes % 60,
            if (daily.distanceKm > 0) " • пробіг ${daily.distanceKm} км" else ""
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
        daysList.text = buildDaysList(info)
        renderDecisionPanel()
    }

    private fun hm(min: Int): String = String.format("%d год %02d хв", min / 60, min % 60)

    /**
     * Тривалість поточної паузи (хв) з таймлайну картки — тільки якщо дані за сьогодні.
     * F923 тахографа рахунок безперервного водіння на стоянці НЕ скидає, тому для
     * коректних «4:30 доступні знову» паузу беремо з картки.
     */
    private fun currentPauseMinutes(): Int? {
        val info = CardStore.info ?: return null
        val dailies = info.dailyActivities
        if (dailies.isEmpty()) return null
        val latest = dailies.maxByOrNull { it.year * 10000 + it.month * 100 + it.day } ?: return null
        if ((latest.year * 10000 + latest.month * 100 + latest.day) != todayKey()) return null
        return CardAnalytics.analyze(dailies).restElapsedMin
    }

    private fun todayKey(): Int {
        val c = java.util.Calendar.getInstance()
        return c.get(java.util.Calendar.YEAR) * 10000 +
            (c.get(java.util.Calendar.MONTH) + 1) * 100 + c.get(java.util.Calendar.DAY_OF_MONTH)
    }

    /**
     * Панель «ВАРІАНТИ ЗАРАЗ»: чесний розрахунок сценаріїв з того, що реально відомо.
     * Нічого не придумуємо: немає даних — пишемо, чого саме не вистачає і як це отримати.
     */
    private fun renderDecisionPanel() {
        val live = lastLive
        val speed = lastSpeedKmh
        val info = CardStore.info
        val dailies = info?.dailyActivities ?: emptyList()
        val latest = dailies.maxByOrNull { it.year * 10000 + it.month * 100 + it.day }
        val stats = if (dailies.isNotEmpty()) CardAnalytics.analyze(dailies) else null
        val dataCurrent = latest != null &&
            (latest.year * 10000 + latest.month * 100 + latest.day) == todayKey()
        val latestDate = latest?.let { String.format("%02d.%02d.%04d", it.day, it.month, it.year) } ?: "—"

        val opt = StringBuilder()

        if (lastLive != null && lastSpeedKmh != null) {
            // Варіанти вже пораховані Regulation у render() — оновлюємо лише статус задач.
            renderTasksStatus()
            return
        }

        when {
            speed == null -> {
                opt.append("СТАН: НЕВИДОМИЙ — тахограф не відповів на запит швидкості (F902).\n\n")
                opt.append("• Натисніть «Оновити»: перший запит після підключення іноді втрачається.\n")
                opt.append("• Умови: Bluetooth увімкнено, тахограф у зоні досяжності.")
            }
            speed > 0.5 -> {
                opt.append(String.format("СТАН: ЇДЕТЕ (%.0f км/год)\n\n", speed))
                val cont = live?.continuousMinutes
                if (cont != null) {
                    val left = CONTINUOUS_LIMIT_MIN - cont
                    opt.append("• До обов'язкової перерви 45 хв: ")
                    opt.append(if (left <= 0) "ЛІМІТ 4:30 ВИЧЕРПАНО — зупинка" else "лишилось ${hm(left)}")
                    opt.append("  (безперервне водіння ${hm(cont)})\n")
                    opt.append("  Перерва: 45 хв поспіль, або 15 + 30 хв.\n")
                } else {
                    opt.append("• До перерви 45 хв: НЕВИДОМО — F923 не відповів. Натисніть «Оновити».\n")
                }
                if (dataCurrent && latest != null) {
                    val dayLeft = DAILY_LIMIT_MIN - latest.drivingMinutes
                    opt.append("• Денне водіння 9:00: ")
                    opt.append(if (dayLeft <= 0) "ВИЧЕРПАНО" else "лишилось ${hm(dayLeft)}")
                    opt.append("  (сьогодні водіння ${hm(latest.drivingMinutes)})\n")
                    if (stats != null) {
                        if (stats.extendedDaysUsed < EXTENDED_DAYS_MAX) {
                            val ext = 600 - latest.drivingMinutes
                            opt.append("  Варіант 10:00 (подовжений день): лишилось ${hm(ext)} — використано ")
                            opt.append("${stats.extendedDaysUsed}/2 цього тижня\n")
                        } else {
                            opt.append("  Подовжені дні 10:00: використано 2/2 — недоступні.\n")
                        }
                        val wl = WEEKLY_LIMIT_MIN - stats.weekDrivingMin
                        opt.append("• Тиждень 56:00: ")
                        opt.append(if (wl <= 0) "ВИЧЕРПАНО" else "лишилось ${hm(wl)}")
                        opt.append("\n• Два тижні 90:00: ")
                        val tw = TWO_WEEK_LIMIT_MIN - stats.twoWeekMin
                        opt.append(if (tw <= 0) "ВИЧЕРПАНО" else "лишилось ${hm(tw)}")
                        opt.append("\n")
                    }
                } else {
                    opt.append("• Денний/тижневий ліміт: НЕВІДОМІ — дані картки станом на ")
                    opt.append(latestDate).append(", не за сьогодні.\n")
                    opt.append("  Що потрібно: імпортувати свіжий .ddd або зчитати картку з тахографа.\n")
                }
            }
            else -> {
                opt.append("СТАН: СТОЇТЕ (пауза)\n\n")
                val rest = stats?.restElapsedMin
                if (rest != null && dataCurrent) {
                    opt.append("• Пауза триває: ${hm(rest)}\n")
                    opt.append(if (rest >= 15) "  ✓ 15 хв виконано (коротка перерва)\n"
                               else "  – до 15 хв (коротка, схема 15+30): ${15 - rest} хв\n")
                    opt.append(if (rest >= 45) "  ✓ 45 хв виконано — рахунок 4:30 обнулено\n"
                               else "  – до 45 хв (повна перерва): ${45 - rest} хв\n")
                    val r9 = REDUCED_REST_MIN - rest
                    val r11 = FULL_REST_MIN - rest
                    opt.append("  – до скороченого добового 9:00: ")
                    opt.append(if (r9 <= 0) "ВИКОНАНО ✓" else hm(r9))
                    opt.append("\n  – до повного добового 11:00: ")
                    opt.append(if (r11 <= 0) "ВИКОНАНО ✓" else hm(r11))
                    opt.append("\n")
                    if (stats != null && stats.reducedRestsUsed >= REDUCED_RESTS_MAX && r9 > 0) {
                        opt.append("  УВАГА: скорочені відпочинки вичерпано (3/3) — до 11:00.\n")
                    }
                } else {
                    opt.append("• Тривалість паузи: НЕВИДОМА.\n")
                    opt.append("  Причина: F925 цей тахограф не віддає, а дані картки станом на ")
                    opt.append(latestDate).append(", не за сьогодні.\n")
                    opt.append("  Що потрібно: свіже .ddd (імпорт або зчитування) — тоді паузу рахуємо по таймлайну.\n")
                }
                if (dataCurrent && latest != null) {
                    if (latest.drivingMinutes > 0) {
                        val dayLeft = DAILY_LIMIT_MIN - latest.drivingMinutes
                        opt.append("• Водіння сьогодні: ${hm(latest.drivingMinutes)} — після паузи лишилось ")
                        opt.append(if (dayLeft <= 0) "НІЧОГО (ліміт вичерпано)" else hm(dayLeft))
                        opt.append("\n")
                    }
                    if (stats != null) {
                        val wl = WEEKLY_LIMIT_MIN - stats.weekDrivingMin
                        opt.append("• Тиждень 56:00: ")
                        opt.append(if (wl <= 0) "ВИЧЕРПАНО" else "лишилось ${hm(wl)}")
                        opt.append("\n")
                    }
                }
            }
        }
        optionsText.text = opt.toString().trimEnd()

        // --- СТАТУС ЗАДАЧ: поточний стан і дані картки — окремі задачі з умовами ---
        renderTasksStatus()
    }


    /** Статус двох задач: поточний стан (LIVE) і дані картки (.ddd). */
    private fun renderTasksStatus() {
        val live = lastLive
        val speed = lastSpeedKmh
        val info = CardStore.info
        val dailies = info?.dailyActivities ?: emptyList()
        val latest = dailies.maxByOrNull { it.year * 10000 + it.month * 100 + it.day }
        val dataCurrent = latest != null &&
            (latest.year * 10000 + latest.month * 100 + latest.day) == todayKey()
        val latestDate = latest?.let { String.format("%02d.%02d.%04d", it.day, it.month, it.year) } ?: "—"
        val t = StringBuilder()
        t.append("1. ПОТОЧНИЙ СТАН (LIVE-канал)\n")
        t.append(mark(speed != null, " підключення + швидкість F902"))
        if (speed != null) t.append(" (оздово ${lastRefreshTime ?: "—"})\n") else t.append("\n")
        t.append(mark(live?.continuousMinutes != null, " безперервне водіння F923"))
        t.append("\n")
        t.append(if (live?.dailyMinutes != null) "✓ F99A/F99B/F925 — цей DTCO віддає денні/тижневі суми\n"
                  else "✗ F903/F925/F99A/F99B — частина DID не віддає (перевірено)\n")
        t.append("Умови: авто нерухоме, Bluetooth увімкнено. Кнопка «Оновити».\n\n")
        t.append("2. ДАНІ КАРТКИ (.ddd)\n")
        if (info != null && info.fileCount > 0) {
            t.append("✓ дані є: ${info.fullName ?: "без імені"}, добових записів ${info.dailyActivities.size}\n")
            t.append(if (dataCurrent) "✓ дані за сьогодні — аналітика точна\n"
                     else "⚠ дані станом на $latestDate — для точних лімітів потрібні свіжі\n")
            t.append("Джерело: імпорт файлу або зчитування з тахографа (карта в слоті, авто нерухоме).")
        } else {
            t.append("✗ даних немає\n")
            t.append("Варіанти: «Імпорт .ddd з файлу» без тахографа, або «Зчитати картку» на головному екрані (карта в слоті, авто нерухоме, автентифікація).")
        }
        tasksStatusText.text = t.toString()
    }

    private fun mark(ok: Boolean, label: String): String = if (ok) "✓$label" else "✗$label"

    /** Видимий список останніх 7 днів: дата, водіння, відпочинок, пробіг. */
    private fun buildDaysList(info: CardParser.CardInfo): String {
        val dailies = info.dailyActivities
        if (dailies.isEmpty()) return "Записів активності не знайдено"
        val sb = StringBuilder("ОСТАННІ ДНІ (З КАРТКИ)\n")
        dailies.sortedByDescending { it.year * 10000 + it.month * 100 + it.day }
            .take(7)
            .forEach { d ->
                sb.append(
                    String.format(
                        "%02d.%02d.%04d: водіння %d:%02d, відпочинок %d:%02d%s\n",
                        d.day, d.month, d.year,
                        d.drivingMinutes / 60, d.drivingMinutes % 60,
                        d.restMinutes / 60, d.restMinutes % 60,
                        if (d.distanceKm > 0) ", пробіг ${d.distanceKm} км" else ""
                    )
                )
            }
        return sb.toString().trimEnd()
    }

    /** Якщо дані картки не за сьогодні — позначаємо, на яку дату вони актуальні. */
    private fun referenceDateSuffix(info: CardParser.CardInfo): String {
        val last = info.dailyActivities.maxByOrNull { it.year * 10000 + it.month * 100 + it.day }
            ?: return ""
        val now = java.util.Calendar.getInstance()
        val today = now.get(java.util.Calendar.YEAR) * 10000 +
            (now.get(java.util.Calendar.MONTH) + 1) * 100 +
            now.get(java.util.Calendar.DAY_OF_MONTH)
        val key = last.year * 10000 + last.month * 100 + last.day
        return if (key == today) ""
        else String.format(" (дані станом на %02d.%02d.%04d)", last.day, last.month, last.year)
    }

    /** Тижнева аналітика та стан відпочинку — все з добових записів картки. */
    private fun renderWeekStats(info: CardParser.CardInfo) {
        try {
            val stats = CardAnalytics.analyze(info.dailyActivities)

            weekDrivingText.text = String.format(
                "Тижневе водіння: %d год %02d хв", stats.weekDrivingMin / 60, stats.weekDrivingMin % 60
            )
            val weekLeft = WEEKLY_LIMIT_MIN - stats.weekDrivingMin
            val periodSuffix = referenceDateSuffix(info)
            weekLeftText.text = when {
                weekLeft <= 0 -> "Тижневий ліміт 56 год ВИЧЕРПАНО$periodSuffix"
                else -> String.format(
                    "Залишок тижня: %d год %02d хв з 56:00%s", weekLeft / 60, weekLeft % 60, periodSuffix
                )
            }
            weekLeftText.setTextColor(
                if (weekLeft <= 0) colorOf(R.color.ds_red) else colorOf(R.color.ds_text_dim)
            )

            val twLeft = TWO_WEEK_LIMIT_MIN - stats.twoWeekMin
            twoWeekText.text = when {
                twLeft <= 0 -> "Два тижні (90 год): ЛІМІТ ВИЧЕРПАНО"
                else -> String.format(
                    "Два тижні: %d год %02d хв з 90:00 — лишилось %d год %02d хв",
                    stats.twoWeekMin / 60, stats.twoWeekMin % 60, twLeft / 60, twLeft % 60
                )
            }
            twoWeekText.setTextColor(
                if (twLeft <= 0) colorOf(R.color.ds_red) else colorOf(R.color.ds_text_dim)
            )

            val extLeft = (EXTENDED_DAYS_MAX - stats.extendedDaysUsed).coerceAtLeast(0)
            extendedText.text = "Подовжені дні (10 год водіння): використано " +
                "${stats.extendedDaysUsed} з 2 — лишилось $extLeft"
            extendedText.setTextColor(
                if (extLeft <= 0) colorOf(R.color.ds_amber) else colorOf(R.color.ds_text_dim)
            )

            val rrLeft = (REDUCED_RESTS_MAX - stats.reducedRestsUsed).coerceAtLeast(0)
            reducedRestText.text = "Скорочені відпочинки (9 год): використано " +
                "${stats.reducedRestsUsed} з 3 — лишилось $rrLeft"
            reducedRestText.setTextColor(
                if (rrLeft <= 0) colorOf(R.color.ds_amber) else colorOf(R.color.ds_text_dim)
            )

            restNowText.text = restNowDescription(stats)
        } catch (e: Exception) {
            logLine("Помилка аналітики тижня: ${e.message}")
        }
    }

    /** Чи триває зараз добовий відпочинок і скільки лишилось до 9/11 год. */
    private fun restNowDescription(stats: CardAnalytics.Stats): String {
        val moving = (lastSpeedKmh ?: 0.0) > 0.5
        if (moving) return "У русі — добовий відпочинок не почато"

        val elapsed = stats.restElapsedMin
        if (elapsed != null) {
            val to9 = REDUCED_REST_MIN - elapsed
            val to11 = FULL_REST_MIN - elapsed
            val sb = StringBuilder(String.format("Відпочинок триває %d год %02d хв", elapsed / 60, elapsed % 60))
            if (to11 > 0) sb.append(String.format("\n• до повного 11 год — %d хв", to11))
            else sb.append("\n• повний 11 год — ВИКОНАНО")
            if (to9 > 0) sb.append(String.format("\n• до скороченого 9 год — %d хв", to9))
            else sb.append("\n• скорочений 9 год — ВИКОНАНО")
            return sb.toString()
        }

        stats.lastRestMin?.let {
            return String.format(
                "Відпочинок зараз не триває.\nОстанній завершений добовий відпочинок: %d год %02d хв",
                it / 60, it % 60
            )
        }
        return "Даних про відпочинок у картці немає"
    }

    private fun sourceLine(label: String, ok: Boolean): String =
        if (ok) "✓ $label — віддає\n" else "✗ $label — не віддає\n"

    private fun tintProgress(bar: ProgressBar, color: Int) {
        bar.progressTintList = ColorStateList.valueOf(color)
    }

    private fun colorOf(id: Int): Int = ContextCompat.getColor(this, id)

    private fun logLine(message: String) {
        AppLog.log(message)
        mirrorLog(message)
    }

    /** Only mirrors the BLE-level line on the screen: the shared AppLog already contains it. */
    private fun mirrorLog(message: String) {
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

        /** Два тижні поспіл: 90 год. */
        const val TWO_WEEK_LIMIT_MIN = 5400

        /** Максимум подовжених днів (10 год водіння) на тиждень. */
        const val EXTENDED_DAYS_MAX = 2

        /** Максимум скорочених добових відпочинків (9 год) між тижневими. */
        const val REDUCED_RESTS_MAX = 3

        /** Скорочений добовий відпочинок: 9 год. */
        const val REDUCED_REST_MIN = 540

        /** Повний добовий відпочинок: 11 год. */
        const val FULL_REST_MIN = 660
    }
}
