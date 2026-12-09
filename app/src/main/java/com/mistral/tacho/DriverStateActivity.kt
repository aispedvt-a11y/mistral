// dsUiFix144: ФІНАЛЬНИЙ ПАКЕТ ПРОЄКТУ 144/144 — версія 1.1 (versionCode 144).
// dsUiFix141-144: останній пакет; актуальний маркер CI — dsUiFix141 (ІСНУЄ в app/src/main).
package com.mistral.tacho

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.os.PowerManager
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.mistral.tacho.ble.TachographLink
import com.mistral.tacho.tacho.CardAnalytics
import com.mistral.tacho.tacho.CardDownload
import com.mistral.tacho.tacho.CardParser
import com.mistral.tacho.tacho.LiveReader
import com.mistral.tacho.tacho.Uds
import com.mistral.tacho.tacho.Regulation
import com.mistral.tacho.export.DddExporter
import com.mistral.tacho.ui.BarGaugeView
import com.mistral.tacho.ui.CalendarGridView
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
    private val readInProgress = java.util.concurrent.atomic.AtomicBoolean(false)
    private var readWakeLock: PowerManager.WakeLock? = null

    private lateinit var cardDataText: TextView
    private lateinit var readCardButton: Button
    private lateinit var updateButton: Button
    private lateinit var readProgress: ProgressBar
    private lateinit var readProgressText: TextView

    private val blePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                refresh()
            } else {
                statusText.text = "Немає дозволу Bluetooth"
                logLine("Дозвіл Bluetooth не надано \u2014 підключення до тахографа неможливе")
            }
        }

    private lateinit var statusText: TextView
    private lateinit var speedText: TextView
    private lateinit var updatedAtText: TextView
    private lateinit var breakLeftText: TextView
    private lateinit var breakProgress: ProgressBar
    private lateinit var continuousText: TextView
    private lateinit var breakHeaderText: TextView
    private lateinit var sourcesText: TextView
    private lateinit var logText: TextView
    private lateinit var refreshButton: Button
    private lateinit var diagHeader: TextView
    private lateinit var diagContainer: android.view.View
    private lateinit var restNowText: TextView
    private lateinit var optionsText: TextView
    private lateinit var tasksStatusText: TextView
    private lateinit var heroCard: LinearLayout
    private lateinit var heroCountdownText: TextView
    private lateinit var heroCountdownLabel: TextView
    private lateinit var heroClockNote: TextView
    private lateinit var heroClockNote2: TextView
    private lateinit var heroHintText: TextView
    private lateinit var notesText: TextView
    private lateinit var ringContinuous: RingGaugeView
    private lateinit var ringDaily: RingGaugeView
    private lateinit var ringWeekly: RingGaugeView
    private lateinit var ringTwoWeek: RingGaugeView
    private lateinit var shiftElapsedText: TextView
    private lateinit var shiftSinceText: TextView
    private lateinit var week144LeftText: TextView
    private lateinit var week144StopText: TextView
    private lateinit var bar144: BarGaugeView
    private lateinit var splitNoteText: TextView
    private lateinit var workNoPauseValue: TextView
    private lateinit var weekWorkValue: TextView
    private lateinit var nightWorkValue: TextView
    private lateinit var shiftUntilText: TextView
    private lateinit var shiftUntilHintText: TextView
    private lateinit var reducedRestsLeftText: TextView
    private lateinit var extendedDaysLeftText: TextView
    private lateinit var dutyText: TextView
    private lateinit var dutyHintText: TextView
    private lateinit var alertText: TextView
    private lateinit var dayScheduleText: TextView
    private lateinit var glanceArea: android.view.View
    private lateinit var detailsScroll: android.view.View
    private lateinit var weeklyScroll: android.view.View
    private lateinit var weeklyList: LinearLayout
    private lateinit var analysisScroll: android.view.View
    private lateinit var bordersScroll: android.view.View
    private lateinit var settingsScroll: android.view.View
    private val baseTextSizes = HashMap<TextView, Float>()
    private lateinit var bordersList: LinearLayout
    private lateinit var analysisList: LinearLayout
    private lateinit var analysisCalendar: CalendarGridView
    private lateinit var analysisDayCard: android.view.View
    private lateinit var dsMonthTitle: TextView
    private lateinit var dsMonthSummary: LinearLayout
    private lateinit var dsDayTitle: TextView
    private lateinit var dsDaySubTitle: TextView
    private lateinit var dsDayZoomOut: Button
    private lateinit var dsDayZoomIn: Button
    private lateinit var dsDayZoomLabel: TextView
    private var dayZoom: Int = 1
    private var lastSegs: List<DaySeg> = emptyList()
    private var lastMarksRaw: List<Pair<Int, Int>> = emptyList()
    private lateinit var dsDayStrip: ActivityStripView
    private lateinit var dsDayLegendRow: LinearLayout
    private lateinit var dsDayStatsRow: LinearLayout
    private lateinit var dsDayIssues: LinearLayout
    private lateinit var dsDayEvents: LinearLayout
    private var analysisYear: Int = 0
    private var analysisMonth0: Int = 0
    private var selectedDayKey: Int = 0
    private var filterMode: Int = 0
    // dsUiFix51: лічильники днів для підписів фільтрів (усі / ✖ / ⚠ / ✓)
    private var filterCounts: IntArray = IntArray(4)
    private var controlEventsExpanded: Boolean = false
    private var weekSummaryExpanded: Boolean = false
    private var connectState: Int = 0
    private var autoConnectPending: Boolean = false
    private lateinit var connectButton: Button
    private var bordersTab: Int = 0
    // dsUiFix61: активний фільтр по країні на вкладці «Кордони» (null = показати все)
    private var bordersCountry: String? = null
    private lateinit var glDailyLeftText: TextView
    private lateinit var glWeeklyLeftText: TextView
    private lateinit var glActionText: TextView
    private lateinit var restEndText: TextView
    private lateinit var workText: TextView
    private lateinit var glDailySubText: TextView
    private lateinit var glWeeklySubText: TextView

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
                // dsUiFix48: момент імпорту = момент зчитування
                val info = CardParser.parse(bytes, System.currentTimeMillis() / 1000L)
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

    /** Експорт сирої .ddd у Downloads з офіційним іменем C_YYYYMMDD_HHMM_SURNAME_CARDNUM.DDD. */
    private fun exportDdd() {
        lifecycleScope.launch {
            try {
                val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    CardStore.rawBytes(applicationContext)
                }
                if (bytes == null) {
                    logLine("Немає збереженої .ddd — спершу зчитай або імпортуй картку")
                    return@launch
                }
                val cardNo = CardParser.extractCardNumber(bytes)
                val surname = CardStore.info?.holderSurname
                val path = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    DddExporter.save(applicationContext, bytes, cardNo, surname)
                }
                logLine("Збережено: $path (${bytes.size} Б)")
            } catch (e: Exception) {
                logLine("Помилка збереження .ddd: ${e.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun onCreate(savedInstanceState: Bundle?) {
        applySavedNightMode()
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
        breakHeaderText = findViewById(R.id.dsBreakCardHeader)
        sourcesText = findViewById(R.id.dsSourcesText)
        logText = findViewById(R.id.dsLogText)
        refreshButton = findViewById(R.id.refreshButton)
        restNowText = findViewById(R.id.dsRestNowText)
        optionsText = findViewById(R.id.dsOptionsText)
        tasksStatusText = findViewById(R.id.dsTasksStatusText)
        heroCard = findViewById(R.id.heroCard)
        heroCountdownText = findViewById(R.id.heroCountdownText)
        heroCountdownLabel = findViewById(R.id.heroCountdownLabel)
        heroClockNote = findViewById(R.id.heroClockNote)
        heroClockNote2 = findViewById(R.id.heroClockNote2)
        heroHintText = findViewById(R.id.heroHintText)
        notesText = findViewById(R.id.dsNotesText)
        ringContinuous = findViewById(R.id.dsRingContinuous)
        ringDaily = findViewById(R.id.dsRingDaily)
        ringWeekly = findViewById(R.id.dsRingWeekly)
        ringTwoWeek = findViewById(R.id.dsRingTwoWeek)
        shiftElapsedText = findViewById(R.id.dsShiftElapsedText)
        shiftSinceText = findViewById(R.id.dsShiftSinceText)
        week144LeftText = findViewById(R.id.dsWeek144LeftText)
        week144StopText = findViewById(R.id.dsWeek144StopText)
        bar144 = findViewById(R.id.dsBar144)
        splitNoteText = findViewById(R.id.dsSplitNoteText)
        workNoPauseValue = findViewById(R.id.dsWorkNoPauseValue)
        weekWorkValue = findViewById(R.id.dsWeekWorkValue)
        nightWorkValue = findViewById(R.id.dsNightWorkValue)
        shiftUntilText = findViewById(R.id.dsShiftUntilText)
        shiftUntilHintText = findViewById(R.id.dsShiftUntilHintText)
        reducedRestsLeftText = findViewById(R.id.dsReducedRestsLeftText)
        extendedDaysLeftText = findViewById(R.id.dsExtendedDaysLeftText)
        diagHeader = findViewById(R.id.dsDiagHeader)
        diagContainer = findViewById(R.id.dsDiagContainer)
        dutyText = findViewById(R.id.dsDutyText)
        dutyHintText = findViewById(R.id.dsDutyHintText)
        alertText = findViewById(R.id.dsAlertText)
        dayScheduleText = findViewById(R.id.dsDayScheduleText)
        cardDataText = findViewById(R.id.dsCardDataText)
        readCardButton = findViewById(R.id.dsReadCardButton)
        updateButton = findViewById(R.id.dsUpdateButton)
        updateButton.setOnClickListener { onUpdateClicked() }
        checkForUpdate()
        readProgress = findViewById(R.id.dsReadProgress)
        readProgressText = findViewById(R.id.dsReadProgressText)
        glanceArea = findViewById(R.id.glanceArea)
        detailsScroll = findViewById(R.id.detailsScroll)
        weeklyScroll = findViewById(R.id.weeklyScroll)
        weeklyList = findViewById(R.id.weeklyList)
        analysisScroll = findViewById(R.id.analysisScroll)
        analysisList = findViewById(R.id.analysisList)
        analysisCalendar = findViewById(R.id.analysisCalendar)
        analysisDayCard = findViewById(R.id.analysisDayCard)
        dsMonthTitle = findViewById(R.id.dsMonthTitle)
        dsMonthSummary = findViewById(R.id.dsMonthSummary)
        dsDayTitle = findViewById(R.id.dsDayTitle)
        dsDaySubTitle = findViewById(R.id.dsDaySubTitle)
        dsDayZoomOut = findViewById(R.id.dsDayZoomOut)
        dsDayZoomIn = findViewById(R.id.dsDayZoomIn)
        dsDayZoomLabel = findViewById(R.id.dsDayZoomLabel)
        dsDayZoomOut.setOnClickListener { setDayZoom(dayZoom - 1) }
        dsDayZoomIn.setOnClickListener { setDayZoom(dayZoom + 1) }
        // dsUiFix58: початковий стан — мінус тьмяний на 1×
        dsDayZoomOut.alpha = 0.35f
        dsDayStrip = findViewById(R.id.dsDayStrip)
        dsDayLegendRow = findViewById(R.id.dsDayLegendRow)
        dsDayStatsRow = findViewById(R.id.dsDayStatsRow)
        dsDayIssues = findViewById(R.id.dsDayIssues)
        dsDayEvents = findViewById(R.id.dsDayEvents)
        bordersScroll = findViewById(R.id.bordersScroll)
        bordersList = findViewById(R.id.bordersList)
        settingsScroll = findViewById(R.id.settingsScroll)
        findViewById<Button>(R.id.dsMonthPrev).setOnClickListener { shiftMonth(-1) }
        findViewById<Button>(R.id.dsMonthNext).setOnClickListener { shiftMonth(1) }
        findViewById<Button>(R.id.dsFilterAll).setOnClickListener { setAnalysisFilter(0) }
        findViewById<Button>(R.id.dsFilterViol).setOnClickListener { setAnalysisFilter(1) }
        findViewById<Button>(R.id.dsFilterWarn).setOnClickListener { setAnalysisFilter(2) }
        findViewById<Button>(R.id.dsFilterOk).setOnClickListener { setAnalysisFilter(3) }
        updateFilterChips()
        glDailyLeftText = findViewById(R.id.glDailyLeftText)
        glWeeklyLeftText = findViewById(R.id.glWeeklyLeftText)
        restEndText = findViewById(R.id.dsRestEndText)
        workText = findViewById(R.id.dsWorkText)
        glDailySubText = findViewById(R.id.glDailySubText)
        glWeeklySubText = findViewById(R.id.glWeeklySubText)
        glActionText = findViewById(R.id.glActionText)
        findViewById<android.view.View>(R.id.glActionRow).setOnClickListener { showDetails(true) }
        findViewById<android.view.View>(R.id.glColDaily).setOnClickListener { showDetails(true) }
        findViewById<android.view.View>(R.id.glColWeekly).setOnClickListener { showWeekly(true) }
        findViewById<android.view.View>(R.id.glColExtended).setOnClickListener { showWeekly(true) }
        findViewById<android.view.View>(R.id.glColReduced).setOnClickListener { showWeekly(true) }
        alertText.setOnClickListener { showDetails(true) }
        findViewById<Button>(R.id.dsBackToGlanceButton).setOnClickListener { showDetails(false) }
        findViewById<Button>(R.id.dsBackFromWeeklyButton).setOnClickListener { showWeekly(false) }
        findViewById<Button>(R.id.dsBackFromAnalysisButton).setOnClickListener { showAnalysis(false) }
        findViewById<Button>(R.id.dsBackFromBordersButton).setOnClickListener { showBorders(false) }
        setupBottomNav()
        setupSettings()
        applyUiScale(findViewById(android.R.id.content))
        restoreLastTab()

        // Єдине середовище картки: відновлюємо останню збережену .ddd з диска,
        // щоб аналітика була доступна одразу при відкритті вкладки.
        ContextCompat.registerReceiver(
            this,
            usbPermissionReceiver,
            android.content.IntentFilter(ACTION_USB_PERMISSION),
            ContextCompat.RECEIVER_EXPORTED
        )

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
        updateCardDataStrip()

        connectButton = findViewById(R.id.dsConnectButton)
        setConnectState(0, "📞 З'єднання")
        connectButton.setOnClickListener {
            openConnectionMenu()
        }
        if (deviceAddress != null) {
            autoConnectPending = true
            refresh()
        }
        readCardButton.setOnClickListener { readCardCompact() }
        diagHeader.setOnClickListener {
            val open = diagContainer.visibility == android.view.View.VISIBLE
            diagContainer.visibility = if (open) android.view.View.GONE else android.view.View.VISIBLE
            diagHeader.text = if (open) "ДІАГНОСТИКА І ДОВІДКА ▸" else "ДІАГНОСТИКА І ДОВІДКА ▾"
        }
        findViewById<Button>(R.id.importButton).setOnClickListener {
            importLauncher.launch(arrayOf("*/*"))
        }
        findViewById<Button>(R.id.exportButton).setOnClickListener { exportDdd() }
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
            val hasPermission = ContextCompat.checkSelfPermission(
                this, Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
            if (hasPermission) {
                refresh()
            } else {
                statusText.text = "Потрібен дозвіл Bluetooth"
                blePermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            }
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
        val auto = autoConnectPending
        autoConnectPending = false
        refreshButton.isEnabled = false
        setConnectState(1, "⏳ З'єднання…")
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
                setConnectState(2, "📞 Тахограф ✓")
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
                setConnectState(3, "📞 Помилка зв'язку")
                if (auto) openConnectionMenu()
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

    /** Перевірка нової версії: якщо ETag APK на гілці змінився — показуємо кнопку завантаження. */
    private fun checkForUpdate() {
        lifecycleScope.launch {
            try {
                // dsUiFix43: релізи приватні — перевірка йде з токеном користувача (як для діагностики).
                val latest = AppUpdater.latestETag(githubToken())
                if (latest == null) {
                    findViewById<TextView>(R.id.dsUpdateStatusText)?.text =
                        if (githubToken() == null)
                            "Релізи приватні — задайте токен GitHub у налаштуваннях (dsUiFix43)"
                        else
                            "Немає зв'язку з GitHub (${AppUpdater.lastCheckError ?: "невідома помилка"})"
                    return@launch
                }
                // dsUiFix42: перша перевірка звіряє реліз з часом ВСТАНОВЛЕННЯ APK,
                // інакше реліз, опублікований між встановленням і першим запуском,
                // «поглинається» як вже-бачений без пропозиції оновлення.
                val firstRun = AppUpdater.knownETag(this@DriverStateActivity) == null
                val installed = AppUpdater.installedAt(this@DriverStateActivity)
                val fresherThanInstall = firstRun && installed != null &&
                    (AppUpdater.releaseEpochMs(latest) ?: 0L) > installed
                if (firstRun && !fresherThanInstall) {
                    AppUpdater.saveKnownETag(this@DriverStateActivity, latest)
                    findViewById<TextView>(R.id.dsUpdateStatusText)?.text = "Версія актуальна ✓"
                    return@launch
                }
                if (fresherThanInstall || AppUpdater.updateAvailable(this@DriverStateActivity, latest)) {
                    updateButton.visibility = android.view.View.VISIBLE
                    findViewById<TextView>(R.id.dsUpdateStatusText)?.text =
                        "Доступне оновлення — завантажую…"
                    // dsUiFix42: автоматичне завантаження — один раз на реліз.
                    if (AppUpdater.offeredETag(this@DriverStateActivity) != latest) {
                        AppUpdater.saveOfferedETag(this@DriverStateActivity, latest)
                        startUpdateDownload()
                    }
                } else {
                    findViewById<TextView>(R.id.dsUpdateStatusText)?.text = "Версія актуальна ✓"
                }
            } catch (_: Exception) {
                findViewById<TextView>(R.id.dsUpdateStatusText)?.text = "Помилка перевірки оновлень"
            } finally {
                findViewById<Button>(R.id.dsCheckUpdateButton)?.isEnabled = true
            }
        }
    }

    private fun onUpdateClicked() {
        updateButton.isEnabled = false
        updateButton.text = "Завантаження оновлення…"
        startUpdateDownload()
    }

    /** dsUiFix42: спільний шлях завантаження APK для кнопки й для автооновлення. */
    private fun startUpdateDownload() {
        lifecycleScope.launch {
            // dsUiFix43: завантаження APK також автентифіковане, інакше DownloadManager отримає 404.
            val id = AppUpdater.enqueueDownload(this@DriverStateActivity, githubToken())
            val uri = AppUpdater.awaitDownload(this@DriverStateActivity, id)
            if (uri == null) {
                updateButton.isEnabled = true
                updateButton.text = "⬇ Помилка завантаження — спробувати ще"
                findViewById<TextView>(R.id.dsUpdateStatusText)?.text =
                    "Помилка завантаження оновлення — спробуємо пізніше"
                return@launch
            }
            val pm = packageManager
            if (pm.canRequestPackageInstalls()) {
                // dsUiFix42: knownETag фіксуємо лише коли встановлення реально стартує —
                // інакше оновлення «поглинається», хоч APK ще старий.
                AppUpdater.latestETag(githubToken())?.let { AppUpdater.saveKnownETag(this@DriverStateActivity, it) }
                startActivity(AppUpdater.installIntent(uri))
            } else {
                val intent = Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                    .setData(Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
            }
            updateButton.isEnabled = true
            updateButton.text = "⬇ Встановити нову версію"
        }
    }

    /** Фіксована нижня навігація: 5 вкладок, як на еталоні ai.studio. */
    private fun setupBottomNav() {
        val nav = findViewById<android.view.View>(R.id.bottomNav)
        nav.setOnApplyWindowInsetsListener { v, insets ->
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, insets.systemWindowInsetBottom)
            insets
        }
        val actions = mapOf<Int, () -> Unit>(
            R.id.dsTabGlance to { backToGlance() },
            R.id.dsTabDetails to { showDetails(true) },
            R.id.dsTabWeekly to { showWeekly(true) },
            R.id.dsTabAnalysis to { showAnalysis(true) },
            R.id.dsTabBorders to { showBorders(true) },
            R.id.dsTabSettings to { showSettings(true) }
        )
        actions.forEach { (id, action) ->
            val tab = findViewById<android.view.View>(id)
            tab.setOnClickListener { action() }
            tab.setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN ->
                        v.animate().scaleX(0.93f).scaleY(0.93f).setDuration(80).start()
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                        v.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
                }
                false
            }
        }
        updateBottomNav()
    }

    /** Підсвітка активної вкладки навігації. */
    private fun updateBottomNav() {
        val active = when {
            detailsScroll.visibility == android.view.View.VISIBLE -> R.id.dsTabDetails
            weeklyScroll.visibility == android.view.View.VISIBLE -> R.id.dsTabWeekly
            analysisScroll.visibility == android.view.View.VISIBLE -> R.id.dsTabAnalysis
            bordersScroll.visibility == android.view.View.VISIBLE -> R.id.dsTabBorders
            settingsScroll.visibility == android.view.View.VISIBLE -> R.id.dsTabSettings
            else -> R.id.dsTabGlance
        }
        listOf(
            R.id.dsTabGlance, R.id.dsTabDetails, R.id.dsTabWeekly,
            R.id.dsTabAnalysis, R.id.dsTabBorders, R.id.dsTabSettings
        ).forEach { id ->
            val color = getColor(if (id == active) R.color.ds_accent else R.color.ds_text_dim)
            val tab = findViewById<android.view.View>(id)
            tab.findViewById<android.widget.ImageView>(R.id.tabIcon)?.setColorFilter(color)
            tab.findViewById<TextView>(R.id.tabLabel)?.setTextColor(color)
        }
        findViewById<TextView>(R.id.dsTitleText).text = when (active) {
            R.id.dsTabDetails -> "Деталі та ліміти"
            R.id.dsTabWeekly -> "Тижні та цикл"
            R.id.dsTabAnalysis -> "Аналіз і графік"
            R.id.dsTabBorders -> "Кордони і ТЗ"
            R.id.dsTabSettings -> "Налаштування"
            else -> CardStore.info?.fullName?.uppercase()?.takeIf { it.isNotBlank() } ?: "Mistral Tacho"
        }
        uiPrefs().edit().putInt(
            "tab",
            when (active) {
                R.id.dsTabDetails -> 1
                R.id.dsTabWeekly -> 2
                R.id.dsTabAnalysis -> 3
                R.id.dsTabBorders -> 4
                R.id.dsTabSettings -> 5
                else -> 0
            }
        ).apply()
    }

    /** Головний екран «за кермом» без скролу; деталі — окремим шаром. */
    private fun showDetails(show: Boolean) {
        glanceArea.visibility = if (show) android.view.View.GONE else android.view.View.VISIBLE
        weeklyScroll.visibility = android.view.View.GONE
        analysisScroll.visibility = android.view.View.GONE
        bordersScroll.visibility = android.view.View.GONE
        settingsScroll.visibility = android.view.View.GONE
        if (show) fadeIn(detailsScroll) else detailsScroll.visibility = android.view.View.GONE
        updateBottomNav()
    }

    /** М'який перехід між екранами ≤200 мс (еталон ai.studio). */
    private fun fadeIn(v: android.view.View) {
        v.alpha = 0f
        v.visibility = android.view.View.VISIBLE
        v.animate().alpha(1f).setDuration(160).start()
    }

    /** Окрема вкладка «Тижні»: цикл, тижневі відпочинки, дев'ятки, десятки, борги. */
    private fun showWeekly(show: Boolean) {
        glanceArea.visibility = if (show) android.view.View.GONE else android.view.View.VISIBLE
        detailsScroll.visibility = android.view.View.GONE
        analysisScroll.visibility = android.view.View.GONE
        bordersScroll.visibility = android.view.View.GONE
        settingsScroll.visibility = android.view.View.GONE
        if (show) fadeIn(weeklyScroll) else weeklyScroll.visibility = android.view.View.GONE
        if (show) renderWeekly()
        updateBottomNav()
    }

    /** Вкладка «Аналіз»: перевірка всіх даних картки проти нормативів. */
    private fun showAnalysis(show: Boolean) {
        glanceArea.visibility = if (show) android.view.View.GONE else android.view.View.VISIBLE
        detailsScroll.visibility = android.view.View.GONE
        weeklyScroll.visibility = android.view.View.GONE
        bordersScroll.visibility = android.view.View.GONE
        settingsScroll.visibility = android.view.View.GONE
        if (show) fadeIn(analysisScroll) else analysisScroll.visibility = android.view.View.GONE
        if (show) renderAnalysis()
        updateBottomNav()
    }

    // dsUiFix47: перевірка оновлень при кожному поверненні активності на передній план —
    // користувач не мусить відкривати налаштування, щоб побачити новий реліз.
    // Перший resume пропускаємо: onCreate вже запустив перевірку.
    private var updateCheckedOnce = false
    override fun onResume() {
        super.onResume()
        if (updateCheckedOnce) checkForUpdate()
        updateCheckedOnce = true
    }

    override fun onBackPressed() {
        val inSection = detailsScroll.visibility == android.view.View.VISIBLE ||
            weeklyScroll.visibility == android.view.View.VISIBLE ||
            analysisScroll.visibility == android.view.View.VISIBLE ||
            bordersScroll.visibility == android.view.View.VISIBLE ||
            settingsScroll.visibility == android.view.View.VISIBLE
        if (inSection) {
            backToGlance()
        } else {
            super.onBackPressed()
        }
    }

    /** Повернення на головний екран «за кермом» з будь-якого розділу (системна кнопка «Назад»). */
    private fun backToGlance() {
        detailsScroll.visibility = android.view.View.GONE
        weeklyScroll.visibility = android.view.View.GONE
        analysisScroll.visibility = android.view.View.GONE
        bordersScroll.visibility = android.view.View.GONE
        settingsScroll.visibility = android.view.View.GONE
        fadeIn(glanceArea)
        updateBottomNav()
    }

    /** Вкладка «Кордони»: маршрут з EF Places — країни, операції, одометр. */
    private fun showBorders(show: Boolean) {
        glanceArea.visibility = if (show) android.view.View.GONE else android.view.View.VISIBLE
        detailsScroll.visibility = android.view.View.GONE
        weeklyScroll.visibility = android.view.View.GONE
        analysisScroll.visibility = android.view.View.GONE
        settingsScroll.visibility = android.view.View.GONE
        if (show) fadeIn(bordersScroll) else bordersScroll.visibility = android.view.View.GONE
        if (show) renderBorders()
        updateBottomNav()
    }

    /** Вкладка «Налаштування»: тема, масштаб інтерфейсу, оновлення. */
    private fun showSettings(show: Boolean) {
        glanceArea.visibility = if (show) android.view.View.GONE else android.view.View.VISIBLE
        detailsScroll.visibility = android.view.View.GONE
        weeklyScroll.visibility = android.view.View.GONE
        analysisScroll.visibility = android.view.View.GONE
        bordersScroll.visibility = android.view.View.GONE
        if (show) {
            renderSettings()
            fadeIn(settingsScroll)
        } else settingsScroll.visibility = android.view.View.GONE
        updateBottomNav()
    }

    /** Улюблене середовище: збережена тема + масштаб + остання вкладка. */
    private fun uiPrefs() = getSharedPreferences("ui", MODE_PRIVATE)

    private fun applySavedNightMode() {
        AppCompatDelegate.setDefaultNightMode(
            when (uiPrefs().getInt("theme", 0)) {
                1 -> AppCompatDelegate.MODE_NIGHT_YES
                2 -> AppCompatDelegate.MODE_NIGHT_NO
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }

    private fun restoreLastTab() {
        when (uiPrefs().getInt("tab", 0)) {
            1 -> showDetails(true)
            2 -> showWeekly(true)
            3 -> showAnalysis(true)
            4 -> showBorders(true)
            5 -> showSettings(true)
        }
    }

    private fun setupSettings() {
        findViewById<Button>(R.id.dsThemeSystem).setOnClickListener { setThemeMode(0) }
        findViewById<Button>(R.id.dsThemeDark).setOnClickListener { setThemeMode(1) }
        findViewById<Button>(R.id.dsThemeLight).setOnClickListener { setThemeMode(2) }
        findViewById<Button>(R.id.dsScaleMinus).setOnClickListener { setUiScale(uiScale() - 0.05f) }
        findViewById<Button>(R.id.dsScalePlus).setOnClickListener { setUiScale(uiScale() + 0.05f) }
        findViewById<Button>(R.id.dsCheckUpdateButton).setOnClickListener {
            it.isEnabled = false
            checkForUpdate()
        }
        // dsUiFix49: окремі кнопки для .ddd і лога — вивантажуємо тільки те, що треба.
        findViewById<Button>(R.id.dsUploadDddButton).setOnClickListener { uploadDiagnostics("ddd") }
        findViewById<Button>(R.id.dsUploadLogButton).setOnClickListener { uploadDiagnostics("log") }
        findViewById<Button>(R.id.dsGithubTokenButton).setOnClickListener { promptGithubToken() }
        updateGithubStatus()
        val ver = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) {
            "?"
        }
        // dsUiFix46: на екрані видно і версію, і маркер зміни — без плутанини, який реліз встановлено.
        // dsUiFix49: у полі видно і версію, і точний час збірки APK.
        findViewById<TextView>(R.id.dsVersionText).text =
            "Версія $ver · dsUiFix49 · збірка ${com.mistral.tacho.BuildConfig.BUILD_TIME}"
    }

    // dsUiFix41: вигрузка діагностики (.ddd + лог) у приватний репозиторій mistral, гілка diag
    // (main лишається чистим для сирців; старі файли на main не чіпаємо).
    private fun githubToken(): String? {
        // dsUiFix72: ЛИШЕ токен користувача з налаштувань. Вбудований DIAG_TOKEN вилучено —
        // він дошивався в публічний APK і витікав admin-токеном усім, хто завантажив APK.
        return uiPrefs().getString("github_token", null)?.takeIf { it.isNotBlank() }
    }

    private fun updateGithubStatus() {
        val v = findViewById<TextView>(R.id.dsGithubStatusText) ?: return
        val manual = uiPrefs().getString("github_token", null)?.takeIf { it.isNotBlank() } != null
        v.text = when {
            manual ->
                "Токен збережено лише на цьому пристрої. Ціль: приватний репозиторій ${GithubUploader.OWNER}/${GithubUploader.REPO}, гілка ${GithubUploader.BRANCH} (dsUiFix41)."
            else ->
                "Токен не задано. Натисни «Токен GitHub…» — потрібен токен із правом запису в приватний репозиторій. Вигрузка НЕ у публічну теку."
        }
        // dsUiFix70: коли була остання вигрузка
        val lastUp = uiPrefs().getString("last_upload", null)
        if (lastUp != null) v.append("\nОстання вигрузка: $lastUp")
        // dsUiFix141: версія застосунку + час збірки
        v.append("\nВерсія: ${com.mistral.tacho.BuildConfig.VERSION_NAME} (${com.mistral.tacho.BuildConfig.BUILD_TIME})")
    }

    private fun promptGithubToken() {
        val edit = android.widget.EditText(this)
        edit.hint = "github_pat_… / ghp_…"
        edit.setText(githubToken() ?: "")
        android.app.AlertDialog.Builder(this)
            .setTitle("Токен GitHub для вигрузки")
            .setMessage("Потрібен токен із правом Contents: Read and Write на приватний репозиторій. Токен зберігається тільки на цьому пристрої.")
            .setView(edit)
            .setPositiveButton("Зберегти") { _, _ ->
                uiPrefs().edit().putString("github_token", edit.text.toString().trim()).apply()
                updateGithubStatus()
            }
            .setNegativeButton("Скасувати", null)
            .show()
    }

    // dsUiFix49: розділене вивантаження діагностики — kind = "ddd" | "log".
    private fun uploadDiagnostics(kind: String) {
        val token = githubToken()
        if (token == null) {
            promptGithubToken()
            return
        }
        val btn = findViewById<Button>(if (kind == "ddd") R.id.dsUploadDddButton else R.id.dsUploadLogButton)
        val status = findViewById<TextView>(R.id.dsGithubStatusText)
        btn.isEnabled = false
        status.text = "Вивантаження…"
        lifecycleScope.launch {
            val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                        .format(java.util.Date())
                    val out = ArrayList<String>()
                    if (kind == "ddd") {
                        val bytes = CardStore.rawBytes(applicationContext)
                        if (bytes != null) {
                            val cardNo = CardParser.extractCardNumber(bytes) ?: "card"
                            val name = "uploads/ddd/${cardNo}_$stamp.ddd"
                            val r = GithubUploader.upload(token, name, bytes, "діагностика: .ddd $stamp (dsUiFix49)")
                            out.add("ddd ${if (r == "OK") "✓" else "✗ $r"} → $name")
                        } else {
                            out.add("ddd: немає збереженої картки — спершу зчитай або імпортуй")
                        }
                    } else {
                        val log = AppLog.dump().toByteArray(Charsets.UTF_8)
                        if (log.isNotEmpty()) {
                            val name = "uploads/logs/log_$stamp.log"
                            val r = GithubUploader.upload(token, name, log, "діагностика: лог $stamp (dsUiFix49)")
                            out.add("лог ${if (r == "OK") "✓" else "✗ $r"} → $name")
                        } else {
                            out.add("лог: порожній")
                        }
                    }
                    out.joinToString(";  ")
                } catch (e: Exception) {
                    "помилка: ${e.message}"
                }
            }
            status.text = res
            btn.isEnabled = true
            // dsUiFix70: запам'ятовуємо час останньої вигрузки — показуємо у статусі
            if (res.contains("\u2713")) {
                uiPrefs().edit().putString("last_upload",
                    java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US).format(java.util.Date())
                ).apply()
                updateGithubStatus()
            }
        }
    }

    private fun renderSettings() {
        val mode = uiPrefs().getInt("theme", 0)
        listOf(R.id.dsThemeSystem to 0, R.id.dsThemeDark to 1, R.id.dsThemeLight to 2).forEach { (id, m) ->
            findViewById<Button>(id).setTextColor(getColor(if (m == mode) R.color.ds_accent else R.color.ds_text))
            // dsUiFix109: активна тема ще й жирним
            findViewById<Button>(id).setTypeface(
                if (m == mode) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT)
        }
        findViewById<TextView>(R.id.dsScaleValue).text = Math.round(uiScale() * 100).toString() + "%"
    }

    private fun setThemeMode(mode: Int) {
        uiPrefs().edit().putInt("theme", mode).apply()
        AppCompatDelegate.setDefaultNightMode(
            when (mode) {
                1 -> AppCompatDelegate.MODE_NIGHT_YES
                2 -> AppCompatDelegate.MODE_NIGHT_NO
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }

    private fun uiScale(): Float = uiPrefs().getFloat("scale", 1f)

    private fun setUiScale(v: Float) {
        val s = (Math.round(v * 20) / 20.0).coerceIn(0.8, 1.4).toFloat()
        uiPrefs().edit().putFloat("scale", s).apply()
        applyUiScale(findViewById(android.R.id.content))
        findViewById<TextView>(R.id.dsScaleValue)?.text = Math.round(s * 100).toString() + "%"
    }

    /** Масштаб тексту: базові розміри запам'ятовуємо один раз, далі множимо на коефіцієнт. */
    private fun applyUiScale(root: android.view.View) {
        if (root is TextView) {
            val base = baseTextSizes.getOrPut(root) { root.textSize }
            root.textSize = base * uiScale() / resources.displayMetrics.scaledDensity
        }
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) applyUiScale(root.getChildAt(i))
        }
    }

    /** Короткі назви країн тахографа → українські назви + ISO-код для прапора. */
    private val nationUa: Map<String, Pair<String, String>> = mapOf(
        "A" to ("Австрія" to "AT"),
        "AL" to ("Албанія" to "AL"),
        "ARM" to ("Вірменія" to "AM"),
        "AND" to ("Андорра" to "AD"),
        "AZ" to ("Азербайджан" to "AZ"),
        "B" to ("Бельгія" to "BE"),
        "BG" to ("Болгарія" to "BG"),
        "BIH" to ("Боснія і Герцеговина" to "BA"),
        "BY" to ("Білорусь" to "BY"),
        "CH" to ("Швейцарія" to "CH"),
        "CY" to ("Кіпр" to "CY"),
        "CZ" to ("Чехія" to "CZ"),
        "D" to ("Німеччина" to "DE"),
        "DK" to ("Данія" to "DK"),
        "E" to ("Іспанія" to "ES"),
        "EST" to ("Естонія" to "EE"),
        "F" to ("Франція" to "FR"),
        "FIN" to ("Фінляндія" to "FI"),
        "FL" to ("Ліхтенштейн" to "LI"),
        "UK" to ("Велика Британія" to "GB"),
        "GE" to ("Грузія" to "GE"),
        "GR" to ("Греція" to "GR"),
        "H" to ("Угорщина" to "HU"),
        "HR" to ("Хорватія" to "HR"),
        "I" to ("Італія" to "IT"),
        "IRL" to ("Ірландія" to "IE"),
        "IS" to ("Ісландія" to "IS"),
        "KZ" to ("Казахстан" to "KZ"),
        "L" to ("Люксембург" to "LU"),
        "LT" to ("Литва" to "LT"),
        "LV" to ("Латвія" to "LV"),
        "M" to ("Мальта" to "MT"),
        "MC" to ("Монако" to "MC"),
        "MD" to ("Молдова" to "MD"),
        "MK" to ("Північна Македонія" to "MK"),
        "N" to ("Норвегія" to "NO"),
        "NL" to ("Нідерланди" to "NL"),
        "P" to ("Португалія" to "PT"),
        "PL" to ("Польща" to "PL"),
        "RO" to ("Румунія" to "RO"),
        "RSM" to ("Сан-Марино" to "SM"),
        "RUS" to ("Росія" to "RU"),
        "S" to ("Швеція" to "SE"),
        "SK" to ("Словаччина" to "SK"),
        "SLO" to ("Словенія" to "SI"),
        "TM" to ("Туркменістан" to "TM"),
        "TR" to ("Туреччина" to "TR"),
        "UA" to ("Україна" to "UA")
    )

    private fun flagOf(iso: String): String {
        val s = iso.trim().uppercase(java.util.Locale.US)
        if (s.length != 2 || s.any { it !in 'A'..'Z' }) return ""
        return s.map { Character.toChars(0x1F1E6 + (it - 'A'))[0] }.joinToString("")
    }

    private fun entryLabel(et: Int): String = when (et) {
        0 -> "\u25B6 початок роботи"
        1 -> "\uD83C\uDFC1 кінець роботи"
        2 -> "\uD83D\uDDC0 завантаження"
        3 -> "\uD83D\uDDC1 розвантаження"
        else -> "\uD83D\uDCCD точка маршруту"
    }

    private fun entryShort(et: Int, cal: java.util.Calendar, fmt: java.text.SimpleDateFormat): String {
        val t = fmt.format(cal.time)
        return when (et) {
            0 -> "\u25B6 відкрив зміну $t"
            1 -> "\uD83C\uDFC1 закрив зміну $t"
            2 -> "\uD83D\uDDC0 завантаження $t"
            3 -> "\uD83D\uDDC1 розвантаження $t"
            else -> "\uD83D\uDCCD $t"
        }
    }

    private fun renderBorders() {
        bordersList.removeAllViews()
        val places = CardStore.info?.places.orEmpty()

        // Перемикач Маршрут / ТЗ: щоб не гортати весь маршрут заради списку автівок.
        fun tabChip(label: String, idx: Int): android.view.View {
            val t = TextView(this)
            t.text = label
            t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            t.typeface = if (bordersTab == idx) android.graphics.Typeface.DEFAULT_BOLD
            else android.graphics.Typeface.DEFAULT
            t.setTextColor(colorOf(if (bordersTab == idx) R.color.ds_text else R.color.ds_text_dim))
            val bg = android.graphics.drawable.GradientDrawable()
            bg.setColor(colorOf(R.color.ds_card_inner))
            bg.cornerRadius = dp(14).toFloat()
            if (bordersTab == idx) {
                bg.setStroke(dp(1), colorOf(R.color.ds_accent))
            }
            t.background = bg
            t.setPadding(dp(14), dp(6), dp(14), dp(6))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, dp(2), dp(8), dp(4))
            t.layoutParams = lp
            t.setOnClickListener {
                if (bordersTab != idx) {
                    bordersTab = idx
                    renderBorders()
                }
            }
            return t
        }
        val tabRow = LinearLayout(this)
        tabRow.orientation = LinearLayout.HORIZONTAL
        tabRow.addView(tabChip("\uD83D\uDEE3 Маршрут", 0))
        tabRow.addView(tabChip("\uD83D\uDE9B Транспортні засоби", 1))
        bordersList.addView(tabRow)

        if (bordersTab == 1) {
            renderVehicles()
            return
        }

        if (places.isEmpty()) {
            addRow(bordersList, "Немає записів місць у зчитаній картці.\n\n" +
                "Записи з'являються після зчитування картки на тахографі " +
                "2-го покоління (завантаження/розвантаження, кордони).",
                R.color.ds_text_dim)
            return
        }
        val sorted = places.sortedBy { it.entryEpochSec }
        val fmt = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US)

        // dsUiFix68: у заголовку одразу період маршруту (з ... по ...)
        val perFmt = java.text.SimpleDateFormat("dd.MM.yyyy", java.util.Locale.US)
        val period = if (sorted.isEmpty()) ""
        else " (з ${perFmt.format(java.util.Date(sorted.first().entryEpochSec * 1000))} по ${perFmt.format(java.util.Date(sorted.last().entryEpochSec * 1000))})"
        addHeader(bordersList, "\uD83D\uDEE3 МАРШРУТ ЗА КАРТКОЮ$period")
        val countries = sorted.map { it.nation }.filter { it.isNotEmpty() }.distinct()
        // dsUiFix62: візити рахуємо ДО чіпів — у чіпах видно кількість візитів по країні
        val allVisits = ArrayList<MutableList<com.mistral.tacho.tacho.CardParser.PlaceRecord>>()
        for (rec in sorted) {
            val last = allVisits.lastOrNull()
            if (last != null && last.last().odometerKm == rec.odometerKm &&
                last.last().nation == rec.nation
            ) {
                last.add(rec)
            } else {
                allVisits.add(mutableListOf(rec))
            }
        }
        val visits = if (bordersCountry == null) allVisits
        else allVisits.filter { it.first().nation == bordersCountry }
        val chipRow = LinearLayout(this)
        chipRow.orientation = LinearLayout.HORIZONTAL
        chipRow.setPadding(0, dp(2), 0, dp(2))
        for (c in countries) {
            val ua = nationUa[c]
            val nVisits = allVisits.count { it.first().nation == c }
            val active = bordersCountry == c
            val chip = TextView(this)
            // dsUiFix62: кількість візитів у чіпі
            chip.text = "${flagOf(ua?.second ?: "")} ${ua?.first ?: c} $nVisits"
            chip.setTextColor(colorOf(R.color.ds_text))
            chip.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            val bg = android.graphics.drawable.GradientDrawable()
            bg.setColor(colorOf(R.color.ds_card_inner))
            bg.cornerRadius = dp(12).toFloat()
            // dsUiFix61: активна країна виділяється рамкою
            if (active) bg.setStroke(dp(1), colorOf(R.color.ds_accent))
            chip.background = bg
            chip.setPadding(dp(8), dp(3), dp(8), dp(3))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 0, dp(6), dp(2))
            chip.layoutParams = lp
            // dsUiFix61: клік по чіпі = фільтр; повторний клік знімає
            chip.setOnClickListener {
                bordersCountry = if (bordersCountry == c) null else c
                renderBorders()
            }
            chipRow.addView(chip)
        }
        val chipScroll = android.widget.HorizontalScrollView(this)
        chipScroll.isHorizontalScrollBarEnabled = false
        chipScroll.addView(chipRow)
        bordersList.addView(chipScroll)
        // dsUiFix63: розширена статистика + підказка про фільтр
        if (bordersCountry == null) {
            addRow(bordersList,
                "Країн: ${countries.size} • Записів: ${sorted.size} • Візитів: ${allVisits.size} — натисни країну, щоб фільтрувати",
                R.color.ds_text_dim, false, 12f)
        } else {
            val uaF = nationUa[bordersCountry]
            addRow(bordersList,
                "Фільтр: ${flagOf(uaF?.second ?: "")} ${uaF?.first ?: bordersCountry} — ${visits.size} з ${allVisits.size} візитів (клік по країні знімає фільтр)",
                R.color.ds_accent, false, 12f)
        }

        // dsUiFix61/62: візити (однаковий одометр = одне місце) рахуються вище — до чіпів країн,
        // щоб фільтр по країні застосовувався і до чіпів, і до хронології.

        // dsUiFix64: у заголовку видно скільки візитів показано (при фільтрі — менше)
        // dsUiFix108: скільки країн у хронології
        val chronNations = visits.map { it.first().nation }.distinct().size
        // dsUiFix134: підказка напрямку сортування
        addHeader(bordersList, if (bordersCountry == null) "ХРОНОЛОГІЯ (свіжіші зверху ⏷) • країн: $chronNations"
        else "ХРОНОЛОГІЯ — ${visits.size} з ${allVisits.size} візитів • країн: $chronNations (свіжіші зверху)")
        // Прямий прохід: prevVisit — попередній у часі запис (інакше одометр виходить від'ємним).
        val chronology = ArrayList<View>(visits.size)
        for (i in visits.indices) {
            chronology.add(placeCard(visits[i], if (i > 0) visits[i - 1] else null, fmt))
        }
        for (v in chronology.asReversed()) bordersList.addView(v)

        val crossings = CardStore.info?.borderCrossings.orEmpty()
        if (crossings.isNotEmpty()) {
            addHeader(bordersList, "\uD83D\uDEA7 АВТОМАТИЧНІ КОРДОНИ (G2v2, EF 0523) — тап → мапа")
            val cfmt = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US)
            val ccal = java.util.Calendar.getInstance()
            for (c in crossings.asReversed()) {
                val card = LinearLayout(this)
                card.orientation = LinearLayout.VERTICAL
                card.setPadding(dp(10), dp(8), dp(10), dp(8))
                val cbg = android.graphics.drawable.GradientDrawable()
                cbg.setColor(colorOf(R.color.ds_card))
                cbg.cornerRadius = dp(10).toFloat()
                cbg.setStroke(dp(1), colorOf(R.color.ds_track))
                card.background = cbg
                card.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(4), 0, dp(4)) }

                val uaL = nationUa[c.nationLeft]
                val uaR = nationUa[c.nationRight]
                val title = TextView(this)
                title.text = "${flagOf(uaL?.second ?: "")} ${uaL?.first ?: c.nationLeft} → " +
                    "${flagOf(uaR?.second ?: "")} ${uaR?.first ?: c.nationRight}"
                title.setTextColor(colorOf(R.color.ds_blue))
                title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                title.typeface = android.graphics.Typeface.DEFAULT_BOLD
                card.addView(title)

                val sub = TextView(this)
                ccal.timeInMillis = c.epochSec * 1000
                sub.text = "${cfmt.format(ccal.time)} • одометр ${String.format("%,d", c.odometerKm).replace(',', ' ')} км"
                sub.setTextColor(colorOf(R.color.ds_text))
                sub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
                sub.fontFeatureSettings = "tnum"
                card.addView(sub)

                if (c.gnssLat != null && c.gnssLon != null) {
                    val coords = TextView(this)
                    coords.text = "\uD83D\uDCCD ${String.format("%.4f", c.gnssLat)}, ${String.format("%.4f", c.gnssLon)}"
                    coords.setTextColor(colorOf(R.color.ds_text_dim))
                    coords.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                    coords.fontFeatureSettings = "tnum"
                    card.addView(coords)
                }

                val lat = c.gnssLat
                val lon = c.gnssLon
                card.setOnClickListener {
                    if (lat != null && lon != null) {
                        try {
                            startActivity(
                                android.content.Intent(
                                    android.content.Intent.ACTION_VIEW,
                                    android.net.Uri.parse("geo:$lat,$lon?q=$lat,$lon")
                                )
                            )
                        } catch (_: Exception) {
                        }
                    }
                }
                bordersList.addView(card)
            }
            addRow(bordersList, "Джерело: EF 0523 картки (Smart Tacho G2v2). Координати — GNSS тахографа.",
                R.color.ds_text_dim, false, 11f)
        }

        addRow(bordersList, "Джерело: EF Places картки водія. Тап на місце → лог того дня.",
            R.color.ds_text_dim, false, 11f)
        applyUiScale(bordersList)
    }

    /** Транспортні засоби з EF 0505: бортномер, країна, період використання, пробіг, VIN. */
    private fun renderVehicles() {
        addHeader(bordersList, "\uD83D\uDE9B ТРАНСПОРТНІ ЗАСОБИ (EF 0505)")
        val vehicles = CardStore.info?.vehicles.orEmpty()
        if (vehicles.isEmpty()) {
            // dsUiFix131: пояснення, звідки беруться дані ТЗ
            addRow(bordersList, "Немає записів про транспортні засоби (EF 0505). Зчитай карту.", R.color.ds_text_dim, false, 12f)
            return
        }
        val df = java.text.SimpleDateFormat("dd.MM.yyyy", java.util.Locale.US)
        // dsUiFix106: останнє використання — з точністю до хвилини
        val tf = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US)
        // dsUiFix65: підсумок по ТЗ — скільки засобів, скільки поїздок у курсі, сумарний пробіг
        val inProg = vehicles.count { it.inProgress }
        val totalKm = vehicles.filter { !it.inProgress && it.odoEndKm >= it.odoBeginKm }
            .sumOf { (it.odoEndKm - it.odoBeginKm).toLong() }
        addRow(bordersList,
            // dsUiFix104: скільки країн у списку ТЗ
            "Засобів: ${vehicles.size} • у курсі: $inProg • країн: ${vehicles.map { it.nation }.distinct().size}" +
                (if (totalKm > 0) " • сумарний пробіг: ${String.format("%,d", totalKm).replace(',', ' ')} км" else ""),
            R.color.ds_text_dim, false, 12f)
        for (v in vehicles.asReversed()) {
            val ua = nationUa[v.nation]
            val card = LinearLayout(this)
            card.orientation = LinearLayout.VERTICAL
            card.setPadding(dp(10), dp(8), dp(10), dp(8))
            val bg = android.graphics.drawable.GradientDrawable()
            bg.setColor(colorOf(R.color.ds_card))
            bg.cornerRadius = dp(10).toFloat()
            card.background = bg
            card.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(4), 0, dp(4)) }
            // dsUiFix105: синя рамка = поїздка триває
            bg.setStroke(dp(1), colorOf(if (v.inProgress) R.color.ds_blue else R.color.ds_track))

            val title = TextView(this)
            title.text = "${flagOf(ua?.second ?: "")} ${v.plate.ifEmpty { "?" }}" +
                (if (v.inProgress) "  \uD83D\uDD35 поїздка триває" else "")
            title.setTextColor(colorOf(R.color.ds_text))
            title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
            title.typeface = android.graphics.Typeface.DEFAULT_BOLD
            card.addView(title)

            val odo = if (!v.inProgress && v.odoEndKm >= v.odoBeginKm && v.odoEndKm > 0)
                " • ${String.format("%,d", v.odoBeginKm).replace(',', ' ')} → " +
                String.format("%,d", v.odoEndKm).replace(',', ' ') + " км"
            else ""
            val sub = TextView(this)
            sub.text = "${df.format(java.util.Date(v.firstUseEpochSec * 1000))} — " +
                "${tf.format(java.util.Date(v.lastUseEpochSec * 1000))}$odo"
            sub.setTextColor(colorOf(R.color.ds_text_dim))
            sub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            sub.fontFeatureSettings = "tnum"
            card.addView(sub)

            if (v.vin.isNotEmpty()) {
                val vin = TextView(this)
                vin.text = "VIN: ${v.vin}"
                vin.setTextColor(colorOf(R.color.ds_text_dim))
                vin.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                vin.fontFeatureSettings = "tnum"
                card.addView(vin)
            }

            val cal = java.util.Calendar.getInstance()
            cal.timeInMillis = v.lastUseEpochSec * 1000
            val dayKey = cal.get(java.util.Calendar.YEAR) * 10000 +
                (cal.get(java.util.Calendar.MONTH) + 1) * 100 + cal.get(java.util.Calendar.DAY_OF_MONTH)
            card.setOnClickListener { openAnalysisDay(dayKey) }
            bordersList.addView(card)
        }
        // dsUiFix80: підказка взаємодії внизу списку ТЗ
        // dsUiFix132: точніше, куди веде тап
        addRow(bordersList, "Тап на засіб → день в Аналізі.", R.color.ds_text_dim, false, 11f)
        applyUiScale(bordersList)
    }

    /** Графічна картка одного місця: країна, операції (відкриття/закриття зміни, вантажні), одометр. */
    private fun placeCard(
        visit: List<com.mistral.tacho.tacho.CardParser.PlaceRecord>,
        prevVisit: List<com.mistral.tacho.tacho.CardParser.PlaceRecord>?,
        fmt: java.text.SimpleDateFormat
    ): View {
        val rec = visit.first()
        val lastRec = visit.last()
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.setPadding(dp(10), dp(8), dp(10), dp(8))
        val bg = android.graphics.drawable.GradientDrawable()
        bg.setColor(colorOf(R.color.ds_card))
        bg.cornerRadius = dp(10).toFloat()
        bg.setStroke(dp(1), colorOf(R.color.ds_track))
        card.background = bg
        card.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(4), 0, dp(4)) }

        val ua = nationUa[rec.nation]
        val border = prevVisit != null && prevVisit.first().nation != rec.nation
        val hasCargo = visit.any { it.entryType == 2 || it.entryType == 3 }
        val col = when {
            border -> R.color.ds_blue
            hasCargo -> R.color.ds_green
            else -> R.color.ds_text
        }

        val title = TextView(this)
        // dsUiFix107: одометр місця в заголовку
        title.text = "${flagOf(ua?.second ?: "")} ${ua?.first ?: (rec.nation.ifEmpty { "?" })}" +
            (if (rec.odometerKm > 0) " • ${rec.odometerKm} км" else "") +
            // dsUiFix133: багато операцій = довга стоянка
            (if (visit.size > 2) " • ${visit.size} операцій" else "") +
            (if (border) "  \uD83D\uDEC2 перетин кордону" else "")
        title.setTextColor(colorOf(col))
        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
        title.typeface = android.graphics.Typeface.DEFAULT_BOLD
        card.addView(title)

        val cal = java.util.Calendar.getInstance()
        val ops = visit.joinToString(" • ") {
            cal.timeInMillis = it.entryEpochSec * 1000
            entryShort(it.entryType, cal, fmt)
        }
        val opsTv = TextView(this)
        opsTv.text = ops
        opsTv.setTextColor(colorOf(R.color.ds_text))
        opsTv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
        opsTv.fontFeatureSettings = "tnum"
        card.addView(opsTv)

        val calStart = java.util.Calendar.getInstance()
        calStart.timeInMillis = rec.entryEpochSec * 1000
        val calEnd = java.util.Calendar.getInstance()
        calEnd.timeInMillis = lastRec.entryEpochSec * 1000
        val range = if (visit.size > 1 && rec.entryEpochSec != lastRec.entryEpochSec) {
            "${fmt.format(calStart.time)} → ${fmt.format(calEnd.time)}"
        } else {
            fmt.format(calStart.time)
        }
        val time = TextView(this)
        time.text = "$range • одометр ${String.format("%,d", rec.odometerKm).replace(',', ' ')} км"
        time.setTextColor(colorOf(R.color.ds_text_dim))
        time.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
        time.fontFeatureSettings = "tnum"
        card.addView(time)

        if (prevVisit != null) {
            var delta = rec.odometerKm - prevVisit.first().odometerKm
            if (delta < -500000) delta += 1000000
            else if (delta > 500000) delta -= 1000000
            if (delta > 0) {
                val sub = TextView(this)
                sub.text = "+$delta км від попереднього місця"
                sub.setTextColor(colorOf(R.color.ds_text_dim))
                sub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                sub.fontFeatureSettings = "tnum"
                card.addView(sub)
            }
        }

        val lastWithGnss = visit.lastOrNull { it.gnssLat != null && it.gnssLon != null }
        if (lastWithGnss != null) {
            val gnss = TextView(this)
            gnss.text = "\uD83D\uDCCD ${String.format("%.4f", lastWithGnss.gnssLat)}, ${String.format("%.4f", lastWithGnss.gnssLon)}"
            gnss.setTextColor(colorOf(R.color.ds_text_dim))
            gnss.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            gnss.fontFeatureSettings = "tnum"
            card.addView(gnss)
        }

        val dayKey = calStart.get(java.util.Calendar.YEAR) * 10000 +
            (calStart.get(java.util.Calendar.MONTH) + 1) * 100 + calStart.get(java.util.Calendar.DAY_OF_MONTH)
        card.setOnClickListener { openAnalysisDay(dayKey) }
        return card
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun addRow(
        container: LinearLayout,
        text: String,
        colorRes: Int = R.color.ds_text,
        bold: Boolean = false,
        sizeSp: Float = 14f,
        indent: Boolean = false
    ) {
        val tv = TextView(this)
        tv.text = text
        tv.setTextColor(colorOf(colorRes))
        tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sizeSp)
        if (bold) tv.typeface = android.graphics.Typeface.DEFAULT_BOLD
        tv.setLineSpacing(0f, 1.15f)
        tv.setPadding(dp(if (indent) 14 else 0), dp(2), 0, dp(2))
        container.addView(tv)
    }

    private fun addHeader(container: LinearLayout, text: String) {
        val tv = TextView(this)
        tv.text = text
        tv.setTextColor(colorOf(R.color.ds_text_dim))
        tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
        tv.typeface = android.graphics.Typeface.DEFAULT_BOLD
        tv.setPadding(0, dp(10), 0, dp(2))
        container.addView(tv)
    }

    private fun weeklyDate(key: Int): String =
        String.format("%02d.%02d", key % 100, key / 100 % 100)

    private fun weeklyDeadlineKey(key: Int): Int {
        val c = java.util.Calendar.getInstance()
        c.clear()
        c.set(key / 10000, (key / 100) % 100 - 1, key % 100)
        val dow = c.get(java.util.Calendar.DAY_OF_WEEK)
        val toMonday = if (dow == java.util.Calendar.SUNDAY) -6 else java.util.Calendar.MONDAY - dow
        c.add(java.util.Calendar.DAY_OF_MONTH, toMonday + 27)
        return c.get(java.util.Calendar.YEAR) * 10000 +
            (c.get(java.util.Calendar.MONTH) + 1) * 100 + c.get(java.util.Calendar.DAY_OF_MONTH)
    }

    private fun renderWeekly() {
        weeklyList.removeAllViews()
        val dailies = CardStore.info?.dailyActivities
        if (dailies.isNullOrEmpty()) {
            addRow(weeklyList, "Немає даних картки.\n\nЗчитай картку (або імпортуй .ddd) — тут з'являться тижневі відпочинки, дев'ятки і десятки.")
            applyUiScale(weeklyList)
            return
        }
        val entries = CardAnalytics.restEntries(dailies)
        val locals = CardAnalytics.localDays(dailies)
        val stats = CardAnalytics.analyze(dailies)
        val weeklies = entries.filter { it.finished && !it.longPause && it.restLikeMinutes >= 1440 }
        val lastWeeklyKey = weeklies.lastOrNull()?.key ?: 0
        // dsUiFix38: та сама формула дев'ятки, що й у CardAnalytics.analyze —
        // rest+«невідомо» в межах 9:00..10:59, щонайменше 7:30 реального rest, мінус спліт 3+9.
        // Інакше лічильник на «Тижні» розходиться з головним екраном.
        val split9Keys = HashSet<Int>()
        for (i in 1 until entries.size) {
            val r = entries[i]
            val p = entries[i - 1]
            if (r.finished && r.restLikeMinutes >= 540 && r.restLikeMinutes < 660 &&
                p.finished && p.restLikeMinutes >= 180 && p.restLikeMinutes < 540 &&
                (r.endStreamAbs - p.startStreamAbs) <= 1440L + 60L
            ) {
                split9Keys.add(r.key)
            }
        }
        val nines = entries.filter {
            it.finished && it.key > lastWeeklyKey && it.key !in split9Keys &&
                it.restLikeMinutes >= 540 && it.restLikeMinutes < 660 && it.minutes >= 450
        }
        val tens = CardAnalytics.shifts(dailies).filter { it.drivingMinutes > 540 && it.endDayKey > lastWeeklyKey }

        // --- 144h: картка з заголовком-рядком (еталон WeeklyScreen) ---
        val c144 = borderedCard()
        val l144 = stats.weekly144LeftMin
        if (l144 == null) {
            addRow(c144, "Тижневий відпочинок не знайдено в даних картки", R.color.ds_text_dim, false, 13f)
        } else {
            val col144 = if (l144 < 0) R.color.ds_red else if (l144 <= 480) R.color.ds_amber else R.color.ds_text
            val headRow = LinearLayout(this)
            headRow.orientation = LinearLayout.HORIZONTAL
            headRow.gravity = android.view.Gravity.CENTER_VERTICAL
            val headL = TextView(this)
            headL.text = "Ліміт 6 × 24 год (144 год)"
            headL.setTextColor(colorOf(R.color.ds_text_dim))
            headL.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            headL.typeface = android.graphics.Typeface.DEFAULT_BOLD
            headL.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            headRow.addView(headL)
            val headR = TextView(this)
            headR.text = when {
                l144 < 0 -> "прострочено ${Regulation.hm(-l144)}"
                else -> "ще ${Regulation.hm(l144)}"
            }
            headR.setTextColor(colorOf(col144))
            headR.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
            headR.typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
            headR.fontFeatureSettings = "tnum"
            headRow.addView(headR)
            c144.addView(headRow)
            if (l144 < 0) {
                addRow(c144, "⚠ тижневий відпочинок мав початися!", R.color.ds_red, true, 13f)
            }
            val bar144 = BarGaugeView(this)
            bar144.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(8)
            ).apply { setMargins(0, dp(8), 0, 0) }
            bar144.max = 8640
            bar144.value = (8640 - l144).coerceIn(0, 8640)
            bar144.fillColor = colorOf(
                if (l144 < 0) R.color.ds_red else if (l144 <= 480) R.color.ds_amber else R.color.ds_accent
            )
            c144.addView(bar144)
            stats.weekly144DeadlineEpochMin?.let { dl ->
                val c = java.util.Calendar.getInstance()
                c.timeInMillis = dl * 60000L
                val t = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US).format(c.time)
                // dsUiFix97: дедлайн підсвічується, коли часу мало
                addRow(c144, "Почати тижневий відпочинок не пізніше $t",
                    if (l144 < 0) R.color.ds_red else if (l144 <= 480) R.color.ds_amber else R.color.ds_text_dim,
                    l144 <= 480, 11f)
            }
        }
        weeklyList.addView(c144)

        // --- Дев'ятки + десятки: одна картка з роздільником (еталон) ---
        val cPips = borderedCard()
        addHeader(cPips, "Дев'ятки циклу (відпочинки 9:00–10:59)")
        // dsUiFix139: скільки ще можна використати
        cPips.addView(pipsRow(nines.size, 3, R.color.ds_amber,
            "${nines.size} з 3 використано" + (if (nines.size < 3) " • залишилось ${3 - nines.size}" else "")))
        // dsUiFix94: як скидається лічильник дев'яток
        if (nines.isNotEmpty()) {
            addRow(cPips, "ⓘ Лічильник скидає тижневий відпочинок 45:00 (або схема 3+9).", R.color.ds_text_dim, false, 11f)
        }
        if (nines.size >= 3) {
            addRow(cPips, "⚠ Ліміт 3/3 вичерпано — до тижневого лише повні 11:00 (або 3+9)", R.color.ds_red, true, 11f)
        }
        if (stats.twoReducedWeekliesInRow) {
            addRow(cPips, "⚠ два скорочені тижневі підряд — заборонено (ст. 8.7): потрібен повний 45:00", R.color.ds_red, true, 11f)
        }
        if ((stats.weeklyDebtMin ?: 0) > 0 && !stats.weeklyDebtRepaid) {
            val dlKey = stats.weeklyDebtDeadlineKey
            addRow(cPips, "Борг за останнім скороченим тижневим: ${Regulation.hm(stats.weeklyDebtMin!!)}" +
                (if (dlKey != null) " — віддати до ~${weeklyDate(dlKey)}" else ""),
                R.color.ds_amber, false, 12f)
        }
        val div = View(this)
        div.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
        ).apply { setMargins(0, dp(10), 0, dp(10)) }
        div.setBackgroundColor(colorOf(R.color.ds_track))
        cPips.addView(div)
        addHeader(cPips, "Десятки тижня (їзд понад 9:00)")
        cPips.addView(pipsRow(tens.size, 2, R.color.ds_orange,
            "${tens.size} з 2 цього тижня" + (if (tens.size < 2) " • залишилось ${2 - tens.size}" else "")))
        weeklyList.addView(cPips)

        // --- Тижневі відпочинки ---
        addHeader(weeklyList, "\uD83D\uDECF ТИЖНЕВІ ВІДПОЧИНКИ — ціль 45:00")
        if (weeklies.isEmpty()) {
            val empty = borderedCard()
            addRow(empty, "Завершених тижневих відпочинків ≥ 24:00 не знайдено.", R.color.ds_text_dim, false, 12f)
            weeklyList.addView(empty)
        }
        for (w in weeklies.takeLast(6).asReversed()) {
            weeklyList.addView(weeklyRestCard(w, entries))
        }

        // --- Дні-посилання: одна картка з розділювачами (еталон) ---
        val links = nines.map { Pair(it.key, Triple("\uD83D\uDECF ${weeklyDate(it.key)} · дев'ятка ${Regulation.hm(it.minutes)}", R.color.ds_amber, it.key)) } +
            tens.map { Pair(it.endDayKey, Triple("\u23F1 ${weeklyDate(it.endDayKey)} · десятка їзда ${Regulation.hm(it.drivingMinutes)}", R.color.ds_orange, it.endDayKey)) }
        if (links.isNotEmpty()) {
            // dsUiFix69: ясний заголовок над днями-посиланнями
            // dsUiFix123: кількість днів-посилань
            addHeader(weeklyList, "ДНІ-ПОСИЛАННЯ — натисни, щоб відкрити день • останні 7")
            val linksCard = borderedCard()
            links.forEachIndexed { idx, (_, meta) ->
                val (text, colRes, dayKey) = meta
                if (idx > 0) {
                    val d = View(this)
                    d.layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
                    )
                    d.setBackgroundColor(colorOf(R.color.ds_track))
                    linksCard.addView(d)
                }
                linksCard.addView(dayLinkRow(dayKey, text, colRes))
            }
            weeklyList.addView(linksCard)
        }
        // dsUiFix110: маркер довідки
        addRow(weeklyList, "ⓘ Оцінка автоматична за таймлайном картки — звіряй з видруком тахографа.",
            R.color.ds_text_dim, false, 11f)
        applyUiScale(weeklyList)
    }

    /** Картка з обводкою (еталон: bg #151C24 + border rgba(242,245,247,0.09), radius 12). */
    private fun borderedCard(): LinearLayout {
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.setPadding(dp(12), dp(10), dp(12), dp(10))
        card.background = ContextCompat.getDrawable(this, R.drawable.bg_card_bordered)
        card.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(4), 0, dp(4)) }
        return card
    }

    /** Рядок-«піпси»: заповнені/порожні кола 14dp (еталон WeeklyScreen.PipsRow) + підпис праворуч. */
    private fun pipsRow(used: Int, max: Int, colorRes: Int, caption: String): View {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.setPadding(0, dp(4), 0, dp(4))
        row.gravity = android.view.Gravity.CENTER_VERTICAL
        for (i in 0 until max) {
            val pip = View(this)
            val filled = i < used
            val d = android.graphics.drawable.GradientDrawable()
            d.shape = android.graphics.drawable.GradientDrawable.OVAL
            d.setColor(if (filled) colorOf(colorRes) else android.graphics.Color.TRANSPARENT)
            d.setStroke(dp(2), colorOf(if (filled) colorRes else R.color.ds_track))
            pip.background = d
            pip.layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                setMargins(0, 0, dp(6), 0)
            }
            row.addView(pip)
        }
        val cap = TextView(this)
        cap.text = caption
        cap.setTextColor(colorOf(R.color.ds_text))
        cap.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
        cap.typeface = android.graphics.Typeface.DEFAULT_BOLD
        cap.gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.END
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        cap.layoutParams = lp
        row.addView(cap)
        return row
    }

    /** Картка тижневого відпочинку: смуга заповнення до 45:00 + борг, тап → аналіз дня. */
    private fun weeklyRestCard(w: CardAnalytics.RestEntry, entries: List<CardAnalytics.RestEntry>): View {
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.setPadding(dp(10), dp(8), dp(10), dp(8))
        val bg = android.graphics.drawable.GradientDrawable()
        bg.setColor(colorOf(R.color.ds_card))
        bg.cornerRadius = dp(10).toFloat()
        bg.setStroke(dp(1), colorOf(R.color.ds_track))
        card.background = bg
        card.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(4), 0, dp(4)) }

        val full = w.restLikeMinutes >= 2700
        val col = if (full) R.color.ds_green else R.color.ds_amber
        val titleRow = LinearLayout(this)
        titleRow.orientation = LinearLayout.HORIZONTAL
        titleRow.gravity = android.view.Gravity.CENTER_VERTICAL
        val title = TextView(this)
        title.text = "${weeklyDate(w.key)} · " +
            // dsUiFix126: ✓ повний / ⚠ скорочений
            (if (full) "✓ Повний " else "⚠ Скорочений ") + Regulation.hm(w.restLikeMinutes)
        title.setTextColor(colorOf(col))
        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
        title.typeface = android.graphics.Typeface.DEFAULT_BOLD
        title.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        titleRow.addView(title)
        val chev = TextView(this)
        chev.text = "›"
        chev.setTextColor(colorOf(R.color.ds_text_dim))
        chev.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 18f)
        titleRow.addView(chev)
        card.addView(titleRow)

        val bar = BarGaugeView(this)
        bar.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(10)
        )
        bar.max = 2700
        bar.value = w.restLikeMinutes
        bar.fillColor = colorOf(col)
        card.addView(bar)

        if (!full) {
            val debt = 2700 - w.restLikeMinutes
            // Компенсація боргу: доплата до будь-якого пізнішого відпочинку ≥ 9:00 (ст. 8.2).
            val repaid = entries.any { it.key > w.key && it.finished && it.restLikeMinutes >= 540 + debt }
            val dl = weeklyDeadlineKey(w.key)
            addRow(card, "Борг ${Regulation.hm(debt)} — додати до відпочинку ≥9:00 • до ~${weeklyDate(dl)} • " +
                // dsUiFix125: ✓ віддано / ✖ не віддано
                if (repaid) "✓ ймовірно віддано" else "✖ не віддано", R.color.ds_amber, false, 12f)
        }
        card.setOnClickListener { openAnalysisDay(w.key) }
        return card
    }

    /** Клікабельне посилання на день: відкриває його в графічному аналізі. */
    private fun dayLinkRow(key: Int, text: String, colorRes: Int): View {
        val tv = TextView(this)
        tv.text = "$text  ›"
        tv.setTextColor(colorOf(colorRes))
        tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
        tv.setPadding(dp(6), dp(6), dp(6), dp(6))
        tv.setOnClickListener { openAnalysisDay(key) }
        return tv
    }

    /** Відкрити конкретний день у вкладці «Аналіз» (гіперпосилання). */
    private fun openAnalysisDay(key: Int) {
        selectedDayKey = key
        analysisYear = key / 10000
        analysisMonth0 = (key / 100) % 100 - 1
        showAnalysis(true)
    }

    private fun dowName(key: Int): String {
        val c = java.util.Calendar.getInstance()
        c.clear()
        c.set(key / 10000, (key / 100) % 100 - 1, key % 100)
        return when (c.get(java.util.Calendar.DAY_OF_WEEK)) {
            java.util.Calendar.MONDAY -> "пн"
            java.util.Calendar.TUESDAY -> "вт"
            java.util.Calendar.WEDNESDAY -> "ср"
            java.util.Calendar.THURSDAY -> "чт"
            java.util.Calendar.FRIDAY -> "пт"
            java.util.Calendar.SATURDAY -> "сб"
            else -> "нд"
        }
    }

    private class DayCheck(val issues: List<Pair<Int, String>>, val marks: List<Pair<Int, Int>>)

    /** Перевірки одного дня за таймлайном + позначки хвилин порушень для графіка.
     *  Зміна (13:00/15:00) і десятки рахуються за 24-год циклом у computeDayAnalysis — тут лише денні перевірки. */
    private fun analyzeDayIssues(d: CardAnalytics.LocalDay): DayCheck {
        val out = ArrayList<Pair<Int, String>>()
        val marks = ArrayList<Pair<Int, Int>>()
        val tl = d.timeline

        var driveAcc = 0
        var restAcc = 0
        var m = 0
        while (m < 1440) {
            when (tl[m]) {
                3 -> driveAcc++
                0 -> {
                    var r = 0
                    while (m + r < 1440 && tl[m + r] == 0) r++
                    if (r >= 15) restAcc += r
                    if (restAcc >= 45) { driveAcc = 0; restAcc = 0 }
                    m += r
                    continue
                }
            }
            if (driveAcc == 271) marks.add(m to R.color.ds_red)
            m++
        }
        if (marks.isNotEmpty()) {
            out.add(R.color.ds_red to "понад 4:30 водіння без перерви 45 хв (ст. 7)")
        }

        var work = 0
        var pause = 0
        for (i in 0 until 1440) {
            when (tl[i]) {
                2, 3 -> { work++; pause = 0 }
                0, 1 -> { pause++; if (pause >= 30) work = 0 }
            }
            if (work == 361) marks.add(i to R.color.ds_orange)
        }
        if (marks.any { it.second == R.color.ds_orange }) {
            out.add(R.color.ds_amber to "понад 6:00 роботи без паузи 30 хв (2002/15/EC)")
        }

        return DayCheck(out, marks)
    }

    private class DayAnalysis(
        val key: Int,
        val severity: Int,
        val markers: List<Int>,
        val issues: List<Pair<Int, String>>,
        val day: CardAnalytics.LocalDay,
        val marks: List<Pair<Int, Int>> = emptyList(),
        val halfMask: Int = 0
    )

    private class DayEvent(val start: Int, val end: Int, val label: String, val colorRes: Int)

    private fun mondayKeyOf(key: Int): Int {
        val c = java.util.Calendar.getInstance()
        c.clear()
        c.set(key / 10000, (key / 100) % 100 - 1, key % 100)
        val dow = c.get(java.util.Calendar.DAY_OF_WEEK)
        val toMonday = if (dow == java.util.Calendar.SUNDAY) -6 else java.util.Calendar.MONDAY - dow
        c.add(java.util.Calendar.DAY_OF_MONTH, toMonday)
        return c.get(java.util.Calendar.YEAR) * 10000 +
            (c.get(java.util.Calendar.MONTH) + 1) * 100 + c.get(java.util.Calendar.DAY_OF_MONTH)
    }

    /** Серйозність кожного дня: 2 = порушення, 1 = зауваження, 0 = чисто + маркери подій. */
    private fun computeDayAnalysis(
        dailies: List<CardParser.DailyActivity>
    ): Triple<List<DayAnalysis>, Map<Int, Int>, Map<Int, Int>> {
        val locals = CardAnalytics.localDays(dailies)
        val entries = CardAnalytics.restEntries(dailies)
        val restByEnd = HashMap<Int, MutableList<CardAnalytics.RestEntry>>()
        for (r in entries) {
            if (r.minutes > 0) restByEnd.getOrPut(r.key) { ArrayList() }.add(r)
        }
        val weekTens = HashMap<Int, Int>()
        // Десятки і тривалість зміни — за 24-год циклом (ст. 8): зміна 21:00→10:00 — одна зміна,
        // а не дві половини по календарних днях. Питання зміни/dесятки вносимо в день ЗАВЕРШЕННЯ зміни.
        val shiftIssues = HashMap<Int, MutableList<Pair<Int, String>>>()
        val tensEndDays = HashSet<Int>()
        val weekWork = HashMap<Int, Int>()
        for (d in locals) {
            val wk = mondayKeyOf(d.key)
            weekWork[wk] = (weekWork[wk] ?: 0) + d.drivingMinutes + d.workMinutes
        }
        val split9EndKeys = HashSet<Int>()
        for (i in 1 until entries.size) {
            val r = entries[i]
            val p = entries[i - 1]
            if (r.finished && r.restLikeMinutes in 540..659 &&
                p.finished && p.restLikeMinutes >= 180 && p.restLikeMinutes < 540 &&
                (r.endStreamAbs - p.startStreamAbs) <= 1440L + 60L
            ) {
                split9EndKeys.add(r.key)
            }
        }
        val manualByDay = HashMap<Int, Int>()
        for (dd in dailies) {
            if (dd.manualMinutes >= 15) {
                manualByDay[dd.year * 10000 + dd.month * 100 + dd.day] = dd.manualMinutes
            }
        }
        for (s in CardAnalytics.shifts(dailies)) {
            if (s.drivingMinutes > 540) {
                val wk = mondayKeyOf(s.endDayKey)
                weekTens[wk] = (weekTens[wk] ?: 0) + 1
                tensEndDays.add(s.endDayKey)
            }
            val list = shiftIssues.getOrPut(s.endDayKey) { ArrayList() }
            if (s.hasNightWork && s.nightWorkMin > 600) {
                list.add(R.color.ds_red to "нічна робота ${Regulation.hm(s.nightWorkMin)} — понад 10:00 (2002/15/EC)")
            }
            if (s.dutyMinutes > 900) {
                list.add(R.color.ds_red to "зміна ${Regulation.hm(s.dutyMinutes)} — понад 15:00 (ст. 8.2)")
            } else if (s.dutyMinutes > 780) {
                list.add(R.color.ds_amber to "зміна ${Regulation.hm(s.dutyMinutes)} — понад 13:00 (ст. 8.2)")
            }
            if (s.drivingMinutes > 600) {
                list.add(R.color.ds_red to "їзда за зміну ${Regulation.hm(s.drivingMinutes)} — понад 10:00 (ст. 6.2)")
            } else if (s.drivingMinutes > 540) {
                list.add(R.color.ds_amber to "десятка: їзда за зміну ${Regulation.hm(s.drivingMinutes)}")
            }
        }

        // Країна початку відпочинку != країна кінця: переїзд за відпочинок має бути вписаний вручну.
        val borderWarning = HashMap<Int, String>()
        val places = CardStore.info?.places.orEmpty().sortedBy { it.entryEpochSec }
        var lastClosed: CardParser.PlaceRecord? = null
        val cal = java.util.Calendar.getInstance()
        for (pl in places) {
            if (pl.entryType == 1) {
                lastClosed = pl
            } else if (pl.entryType == 0) {
                val prev = lastClosed
                if (prev != null && prev.nation.isNotBlank() && pl.nation.isNotBlank() && prev.nation != pl.nation) {
                    cal.timeInMillis = pl.entryEpochSec * 1000
                    val k = cal.get(java.util.Calendar.YEAR) * 10000 +
                        (cal.get(java.util.Calendar.MONTH) + 1) * 100 +
                        cal.get(java.util.Calendar.DAY_OF_MONTH)
                    borderWarning[k] = "${prev.nation} → ${pl.nation}"
                }
                lastClosed = null
            }
        }
        val out = ArrayList<DayAnalysis>()
        for (d in locals) {
            val chk = analyzeDayIssues(d)
            val issues = chk.issues.toMutableList()
            issues.addAll(shiftIssues[d.key].orEmpty())
            val marks = chk.marks
            val markers = ArrayList<Int>()
            for (r in restByEnd[d.key].orEmpty()) {
                // dsUiFix38: відпочинок, що ще триває (дані обриваються на ньому), не оцінюємо —
                // він може дорости до 9:00/11:00 або тижневого; поточний день не має
                // червоніти через неповний відпочинок, що ще триває.
                if (!r.finished && !r.longPause) continue
                // Порівнюємо rest+«невідомо»: хвилини без карти вночі — це стоянка, а не порушення.
                when {
                    r.longPause ->
                        issues.add(R.color.ds_blue to "\uD83D\uDECC \u0442\u0440\u0438\u0432\u0430\u043b\u0430 \u043f\u0435\u0440\u0435\u0440\u0432\u0430 ${r.restLikeMinutes / 1440} \u0434\u0456\u0431 (\u043a\u0430\u0440\u0442\u0430 \u043f\u043e\u0437\u0430 \u0442\u0430\u0445\u043e\u0433\u0440\u0430\u0444\u043e\u043c) \u2014 \u044f\u043a\u0449\u043e \u0431\u0443\u043b\u0438 \u0440\u0443\u0445 \u0430\u0431\u043e \u0440\u043e\u0431\u043e\u0442\u0430, \u043c\u0430\u0454 \u0431\u0443\u0442\u0438 \u0440\u0443\u0447\u043d\u0438\u0439 \u0432\u043f\u0438\u0441")
                    r.restLikeMinutes in 540..659 -> {
                        if (r.key in split9EndKeys) {
                            issues.add(R.color.ds_blue to "\uD83D\uDECC спліт 3+9 зараховано як повний добовий відпочинок — дев'ятку не списано")
                        } else {
                            issues.add(R.color.ds_amber to "\uD83D\uDECF скорочений відпочинок ${Regulation.hm(r.restLikeMinutes)} (дев'ятка)")
                            markers.add(colorOf(R.color.ds_amber))
                        }
                    }
                    r.restLikeMinutes < 540 && r.restLikeMinutes >= 180 ->
                        if (r.overnight) issues.add(R.color.ds_red to "\uD83D\uDECF \u0432\u0456\u0434\u043f\u043e\u0447\u0438\u043d\u043e\u043a ${Regulation.hm(r.restLikeMinutes)} \u2014 \u043c\u0435\u043d\u0448\u0435 9:00 (\u0441\u0442. 8.2)")
                        else issues.add(R.color.ds_amber to "\uD83D\uDECF \u0434\u0435\u043d\u043d\u0430 \u043f\u0435\u0440\u0435\u0440\u0432\u0430 ${Regulation.hm(r.restLikeMinutes)} \u2014 \u0446\u0435 \u043d\u0435 \u0434\u043e\u0431\u043e\u0432\u0438\u0439 \u0432\u0456\u0434\u043f\u043e\u0447\u0438\u043d\u043e\u043a (\u0434\u043e\u0431\u043e\u0432\u0438\u0439: 9:00+ \u0430\u0431\u043e 3+9)")
                    r.restLikeMinutes < 180 ->
                        issues.add(R.color.ds_amber to "\uD83D\uDECF короткий відпочинок ${Regulation.hm(r.restLikeMinutes)} на межі доби — перевір розбитий 3+9")
                }
                if (r.restLikeMinutes >= 1440) markers.add(colorOf(R.color.ds_blue))
            }
            if (d.key in tensEndDays) markers.add(colorOf(R.color.ds_orange))
            manualByDay[d.key]?.let { mm ->
                issues.add(R.color.ds_blue to "\uD83D\uDDFA є ручний впис: ${Regulation.hm(mm)}")
            }
            borderWarning[d.key]?.let { cross ->
                issues.add(
                    R.color.ds_amber to
                        "⚠ за відпочинок змінилась країна: $cross — якщо переїзд не вписаний вручну, це порушення"
                )
                markers.add(colorOf(R.color.ds_amber))
            }
            val hasRed = issues.any { it.first == R.color.ds_red }
            val hasAmber = issues.any { it.first == R.color.ds_amber }
            val nineRows = issues.filter { it.second.contains("дев'ятка") }
            val shiftRows = issues.filter { it.second.contains("понад 13:00") }
            var halfMask = 0
            if (!hasRed && issues.size == nineRows.size + shiftRows.size) {
                if (nineRows.isNotEmpty()) halfMask = halfMask or 1
                if (shiftRows.isNotEmpty()) halfMask = halfMask or 2
            }
            out.add(
                DayAnalysis(
                    d.key,
                    if (hasRed) 2 else if (halfMask != 0) 3 else if (hasAmber) 1 else 0,
                    markers, issues, d, marks, halfMask
                )
            )
        }
        return Triple(out, weekTens, weekWork)
    }

    private fun analysisMonthName(m0: Int): String =
        arrayOf(
            "СІЧЕНЬ", "ЛЮТИЙ", "БЕРЕЗЕНЬ", "КВІТЕНЬ", "ТРАВЕНЬ", "ЧЕРВЕНЬ",
            "ЛИПЕНЬ", "СЕРПЕНЬ", "ВЕРЕСЕНЬ", "ЖОВТЕНЬ", "ЛИСТОПАД", "ГРУДЕНЬ"
        )[m0]

    private fun setAnalysisFilter(mode: Int) {
        filterMode = mode
        updateFilterChips()
        if (analysisScroll.visibility == android.view.View.VISIBLE) renderAnalysis()
        if (bordersScroll.visibility == android.view.View.VISIBLE) renderBorders()
    }

    // dsUiFix52: фільтри показують скільки днів у кожній категорії
    private fun updateFilterChips() {
        val ids = listOf(R.id.dsFilterAll, R.id.dsFilterViol, R.id.dsFilterWarn, R.id.dsFilterOk)
        val labels = listOf("Усі", "✖", "⚠", "✓")
        for ((i, id) in ids.withIndex()) {
            val b = findViewById<Button>(id)
            b.alpha = if (filterMode == i) 1f else 0.45f
            // dsUiFix53: активний фільтр — жирний, з кількістю днів
            b.typeface = if (filterMode == i) android.graphics.Typeface.DEFAULT_BOLD
            else android.graphics.Typeface.DEFAULT
            val n = filterCounts[i]
            // dsUiFix122: коли фільтр активний, чіп «Усі» читається як «скинути»
            val base = if (i == 0 && filterMode != 0) "⌫ Усі" else labels[i]
            b.text = if (n > 0) "$base $n" else base
        }
    }

    /** Вкладка «Аналіз»: графічний календар + лог вибраного дня, текст — лише висновок. */
    private fun renderAnalysis() {
        val dailies = CardStore.info?.dailyActivities
        if (dailies.isNullOrEmpty()) {
            analysisCalendar.visibility = android.view.View.GONE
            analysisDayCard.visibility = android.view.View.GONE
            dsMonthTitle.text = ""
            analysisList.removeAllViews()
            addRow(analysisList, "Немає даних картки для аналізу. Зчитай картку або імпортуй .ddd.")
            return
        }
        val (infos, weekTens, weekWork) = computeDayAnalysis(dailies)
        if (analysisYear == 0) {
            val last = infos.last().key
            analysisYear = last / 10000
            analysisMonth0 = (last / 100) % 100 - 1
            selectedDayKey = last
        }
        val monthPrefix = analysisYear * 10000 + (analysisMonth0 + 1) * 100
        val colors = HashMap<Int, Int>()
        val markers = HashMap<Int, List<Int>>()
        val dim = HashSet<Int>()
        val halfDays = HashMap<Int, Int>()
        for (info in infos) {
            if (info.key / 100 != monthPrefix / 100) continue
            val day = info.key % 100
            colors[day] = when (info.severity) {
                2 -> colorOf(R.color.ds_red)
                1, 3 -> colorOf(R.color.ds_amber)
                else -> colorOf(R.color.ds_green)
            }
            if (info.halfMask != 0) halfDays[day] = info.halfMask
            markers[day] = info.markers
            val eff = if (info.severity == 3) 0 else info.severity
            if (filterMode != 0 && eff != filterMode - 1) dim.add(day)
        }
        if (selectedDayKey / 100 != monthPrefix / 100) {
            selectedDayKey = infos.firstOrNull { it.key / 100 == monthPrefix / 100 }?.key ?: 0
        }
        val monthInfos = infos.filter { it.key / 100 == monthPrefix / 100 }
        // dsUiFix52: лічильники для підписів фільтрів — поточний місяць
        var fcViol = 0
        var fcWarn = 0
        for (mi in monthInfos) {
            when (if (mi.severity == 3) 0 else mi.severity) {
                2 -> fcViol++
                1 -> fcWarn++
            }
        }
        filterCounts = intArrayOf(monthInfos.size, fcViol, fcWarn, monthInfos.size - fcViol - fcWarn)
        updateFilterChips()
        // dsUiFix96: поточний місяць ще не завершений
        // dsUiFix98: в старому місяці видно що тап по заголовку веде до свіжого (dsUiFix67)
        val viewMonth = analysisYear * 10000 + (analysisMonth0 + 1) * 100
        val lastMonth = infos.last().key / 100
        val mTail = when {
            monthInfos.isEmpty() -> " — немає даних"
            // dsUiFix143: пісочний годинник у поточному місяці
            viewMonth == todayKey() / 100 -> " (триває ⏳)"
            viewMonth != lastMonth -> " • ⇑ тап → свіжий"
            else -> ""
        }
        dsMonthTitle.text = "${analysisMonthName(analysisMonth0)} $analysisYear" + mTail
        // dsUiFix67: клік по назві місяця = стрибок у найсвіжіший місяць з даними
        dsMonthTitle.setOnClickListener {
            val last = infos.last().key
            analysisYear = last / 10000
            analysisMonth0 = (last / 100) % 100 - 1
            selectedDayKey = last
            renderAnalysis()
        }
        analysisCalendar.visibility = android.view.View.VISIBLE
        analysisCalendar.setData(
            analysisYear, analysisMonth0, colors, markers,
            if (selectedDayKey != 0) selectedDayKey % 100 else 0,
            dim, halfDays
        )
        analysisCalendar.onDayClick = { day ->
            selectedDayKey = monthPrefix + day
            renderAnalysis()
        }

        renderMonthSummary(monthInfos)
        renderDayCard(infos)
        renderAnalysisSummary(infos, weekTens, weekWork)
    }

    private fun shiftMonth(delta: Int) {
        analysisMonth0 += delta
        if (analysisMonth0 < 0) { analysisMonth0 = 11; analysisYear-- }
        if (analysisMonth0 > 11) { analysisMonth0 = 0; analysisYear++ }
        if (analysisScroll.visibility == android.view.View.VISIBLE) renderAnalysis()
        if (bordersScroll.visibility == android.view.View.VISIBLE) renderBorders()
    }

    /** Підсумок місяця прамо під фільтрами: дні з порушеннями/зауваженнями, клікабельні. */
    private fun renderMonthSummary(monthInfos: List<DayAnalysis>) {
        dsMonthSummary.removeAllViews()
        if (monthInfos.isEmpty()) return
        // dsUiFix51: червоні та жовті дні — окремими групами з власними лічильниками,
        // а не одним змішаним рядком; якщо є й ті й ті — показуємо ОБИДВА.
        val viol = monthInfos.filter { it.severity == 2 }
        val warn = monthInfos.filter { it.severity == 1 }
        val clean = monthInfos.count { it.severity == 0 || it.severity == 3 }
        fun headLabel(text: String, colorRes: Int) {
            val tv = TextView(this)
            tv.text = text
            tv.setTextColor(colorOf(colorRes))
            tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            tv.typeface = android.graphics.Typeface.DEFAULT_BOLD
            dsMonthSummary.addView(tv)
        }
        fun chipFor(d: DayAnalysis, prefix: String) {
            val chip = TextView(this)
            chip.text = "$prefix${weeklyDate(d.key)}"
            chip.setTextColor(colorOf(if (d.severity == 2) R.color.ds_red else R.color.ds_amber))
            chip.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            chip.typeface = android.graphics.Typeface.DEFAULT_BOLD
            chip.setPadding(dp(6), dp(2), dp(6), dp(2))
            chip.contentDescription = weeklyDate(d.key)
            chip.setOnClickListener {
                selectedDayKey = d.key
                renderAnalysis()
            }
            dsMonthSummary.addView(chip)
        }
        // dsUiFix129: скільки днів у місяці показано
        headLabel("ДНІ: ${monthInfos.size}", R.color.ds_text_dim)
        if (viol.isNotEmpty()) {
            headLabel("✖ Порушень: ${viol.size}", R.color.ds_red)
            for (d in viol) chipFor(d, "✖ ")
        }
        if (warn.isNotEmpty()) {
            headLabel("⚠ Зауважень: ${warn.size}", R.color.ds_amber)
            for (d in warn) chipFor(d, "⚠ ")
        }
        if (viol.isEmpty() && warn.isEmpty()) {
            headLabel("✓ Порушень у місяці немає", R.color.ds_green)
        } else if (clean > 0) {
            // dsUiFix56: зелений хвіст — скільки чистих днів у місяці
            // dsUiFix121: чистих днів із загальної кількості
            headLabel("✓ Чистих днів: $clean з ${monthInfos.size}", R.color.ds_green)
        }
        applyUiScale(dsMonthSummary)
    }

    /** Картка вибраного дня: смуга активності, статистика, порушення, хронологічний лог. */
    private fun renderDayCard(infos: List<DayAnalysis>) {
        val info = infos.firstOrNull { it.key == selectedDayKey }
        if (info == null) {
            analysisDayCard.visibility = android.view.View.GONE
            return
        }
        analysisDayCard.visibility = android.view.View.VISIBLE
        val d = info.day
        val effSev = if (info.severity == 3) 0 else info.severity
        if (filterMode != 0 && effSev != filterMode - 1) {
            dsDayTitle.text = "День схований фільтром — натисни тут, щоб показати усі"
            dsDayTitle.setTextColor(colorOf(R.color.ds_text_dim))
            // dsUiFix57: сам заголовок скидає фільтр — не треба шукати кнопку «Усі»
            dsDayTitle.setOnClickListener { setAnalysisFilter(0) }
            dsDayStrip.timeline = null
            dsDaySubTitle.text = ""
            dsDayLegendRow.removeAllViews()
            dsDayStatsRow.removeAllViews()
            dsDayStatsRow.background = null
            dsDayIssues.removeAllViews()
            dsDayEvents.removeAllViews()
            lastSegs = emptyList()
            lastMarksRaw = emptyList()
            return
        }
        // dsUiFix57: у видимій гілці клік-скидання фільтру більше не потрібен
        dsDayTitle.setOnClickListener(null)
        // dsUiFix76: сьогоднішній день ще не завершений — хвіст після останнього запису невідомий
        val ongoingTag = if (info.day.key == todayKey()) " ⏳ день триває" else ""
        dsDayTitle.text = "${weeklyDate(d.key)} (${dowName(d.key)}) — " + when (info.severity) {
            2 -> "✖ порушення"
            1 -> "⚠ зауваження"
            3 -> when {
                info.halfMask == 3 -> "\uD83D\uDECF \u0434\u0435\u0432'\u044f\u0442\u043a\u0430 + \u0437\u043c\u0456\u043d\u0430 13+"
                info.halfMask and 2 != 0 -> "\uD83D\uDE9B \u0437\u043c\u0456\u043d\u0430 13+"
                else -> "\uD83D\uDECF \u0434\u0435\u0432'\u044f\u0442\u043a\u0430"
            }
            else -> "✓ чисто"
        } + ongoingTag
        dsDayTitle.setTextColor(
            colorOf(
                when (info.severity) {
                    2 -> R.color.ds_red
                    1, 3 -> R.color.ds_amber
                    else -> R.color.ds_green
                }
            )
        )
        dsDayStrip.visibility = android.view.View.GONE
        val duty = longestDuty(d.timeline)
        // dsUiFix91: зшита зміна підсвічується при перевищенні (13:00 амбер, 15:00 червоне)
        // dsUiFix95: поруч відразу видне водіння дня
        dsDaySubTitle.text = (if (duty > 0) "Зшита зміна 24г: ${Regulation.hm(duty)}" else "Зшита зміна 24г: —") +
            " • водіння ${Regulation.hm(d.drivingMinutes)}"
        dsDaySubTitle.setTextColor(colorOf(when {
            duty > 900 -> R.color.ds_red
            duty > 780 -> R.color.ds_amber
            else -> R.color.ds_text_dim
        }))

        dsDayLegendRow.removeAllViews()
        legendChip(dsDayLegendRow, R.color.ds_legend_drive, "водіння")
        legendChip(dsDayLegendRow, R.color.ds_legend_work, "робота")
        legendChip(dsDayLegendRow, R.color.ds_legend_avail, "готовність")
        legendChip(dsDayLegendRow, R.color.ds_legend_rest, "відпочинок")
        legendChip(dsDayLegendRow, R.color.ds_legend_mix, "маневри")
        // dsUiFix83: легенда червоної рамки дня з порушеннями
        legendChip(dsDayLegendRow, R.color.ds_red, "рамка = порушення")

        dsDayStatsRow.removeAllViews()
        dsDayStatsRow.setBackgroundResource(R.drawable.bg_inner)
        dsDayStatsRow.setPadding(0, (6 * resources.displayMetrics.density).toInt(), 0, (6 * resources.displayMetrics.density).toInt())
        dsDayStatsRow.addView(totalsCell(Regulation.hm(d.drivingMinutes), "Водіння", R.color.ds_green))
        dsDayStatsRow.addView(statsDivider())
        dsDayStatsRow.addView(totalsCell(Regulation.hm(d.workMinutes), "Робота", R.color.ds_orange))
        dsDayStatsRow.addView(statsDivider())
        dsDayStatsRow.addView(totalsCell(Regulation.hm(d.restMinutes), "Відпочинок", R.color.ds_blue))
        // dsUiFix99: пробіг дня окремою клітинкою (distanceKm — у DailyActivity, шукаємо за ключом дня)
        val km = CardStore.info?.dailyActivities
            ?.firstOrNull { it.year * 10000 + it.month * 100 + it.day == d.key }?.distanceKm ?: 0
        if (km > 0) {
            dsDayStatsRow.addView(statsDivider())
            dsDayStatsRow.addView(totalsCell("$km км", "Пробіг", R.color.ds_text))
        }

        dsDayIssues.removeAllViews()
        for ((col, txt) in info.issues) {
            addRow(dsDayIssues, txt, col, false, 13f)
        }
        if (info.issues.isEmpty()) {
            // dsUiFix92: ✓ на чистому дні — єдиний стиль з ВИСНОВКОМ
            addRow(dsDayIssues, "✓ Порушень нормативів не знайдено", R.color.ds_green, false, 13f)
        }

        lastSegs = daySegments(d.timeline)
        lastMarksRaw = info.marks.map { it.first to it.second }
        renderDayGraphRows()
    }

    /** Масштаб графа доби: 1..3, впливає на ширину смуг і висоту рядків. */
    private fun setDayZoom(z: Int) {
        dayZoom = z.coerceIn(1, 3)
        // dsUiFix60: підпис пояснює що зум збільшує рядки графа доби
        dsDayZoomLabel.text = "${dayZoom}× ряд."
        // dsUiFix58: на межах 1×/3× кнопка тьмяніє — видно що далі нікуди
        dsDayZoomOut.alpha = if (dayZoom == 1) 0.35f else 1f
        dsDayZoomIn.alpha = if (dayZoom == 3) 0.35f else 1f
        renderDayGraphRows()
    }

    /** Граф доби у стилі макета: рядок = час → іконка → смуга (частка доби) → тривалість. */
    private fun renderDayGraphRows() {
        dsDayEvents.removeAllViews()
        if (lastSegs.isEmpty()) {
            // dsUiFix112: порожній стан замість мовчазного виходу
            addRow(dsDayEvents, "Сегментів активності немає", R.color.ds_text_dim, false, 11f)
            return
        }
        val d = resources.displayMetrics.density
        val sp = resources.displayMetrics.scaledDensity
        for (seg in lastSegs) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = android.view.Gravity.CENTER_VERTICAL

            val time = TextView(this)
            time.text = "${Regulation.hm(seg.start)}–${Regulation.hm(seg.end)}"
            time.setTextColor(colorOf(R.color.ds_text_dim))
            time.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10f)
            time.typeface = android.graphics.Typeface.MONOSPACE
            time.fontFeatureSettings = "tnum"
            row.addView(
                time,
                LinearLayout.LayoutParams((76 * d).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT)
            )

            val icon = TextView(this)
            icon.text = seg.label.substringBefore(' ')
            icon.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            row.addView(
                icon,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )

            val durMin = (seg.end - seg.start).coerceAtLeast(1)
            val mult = if (dayZoom == 1) 1f else dayZoom * 0.7f
            val pct = (durMin / 360f * 100f * mult).coerceIn(8f, 100f)
            val barWrap = LinearLayout(this)
            barWrap.orientation = LinearLayout.HORIZONTAL
            val bar = View(this)
            val marked = lastMarksRaw.any { it.first >= seg.start && it.first <= seg.end }
            bar.background = segmentBarDrawable(seg.colorRes, marked)
            barWrap.addView(
                bar,
                LinearLayout.LayoutParams(0, (10 * d).toInt(), pct)
            )
            barWrap.addView(View(this), LinearLayout.LayoutParams(0, 1, 100f - pct))
            row.addView(
                barWrap,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (6 * d).toInt()
                    marginEnd = (6 * d).toInt()
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
            )

            val dur = TextView(this)
            dur.text = Regulation.hm(durMin)
            // dsUiFix111: тривалість червоним, коли сегмент із порушенням
            dur.setTextColor(colorOf(if (marked) R.color.ds_red else R.color.ds_text))
            dur.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
            dur.typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
            dur.fontFeatureSettings = "tnum"
            dur.gravity = android.view.Gravity.END
            row.addView(
                dur,
                LinearLayout.LayoutParams((40 * d).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
            )

            val rowH = (when (dayZoom) { 2 -> 28; 3 -> 34; else -> 22 } * d).toInt()
            dsDayEvents.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    rowH
                ).apply { topMargin = (3 * d).toInt() }
            )
        }
        applyUiScale(dsDayEvents)
    }

    /** Смуга сегмента: колір режиму; якщо всередині є позначка порушення — червона рамка. */
    private fun segmentBarDrawable(colorRes: Int, marked: Boolean): android.graphics.drawable.GradientDrawable {
        val gd = android.graphics.drawable.GradientDrawable()
        gd.shape = android.graphics.drawable.GradientDrawable.RECTANGLE
        gd.cornerRadius = 2f * resources.displayMetrics.density
        gd.setColor(colorOf(colorRes))
        if (marked) {
            gd.setStroke((2 * resources.displayMetrics.density).toInt(), colorOf(R.color.ds_red))
        }
        return gd
    }

    private fun totalsCell(value: String, label: String, colorRes: Int): LinearLayout {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.gravity = android.view.Gravity.CENTER_HORIZONTAL
        col.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        val valTv = TextView(this)
        valTv.text = value
        valTv.setTextColor(colorOf(colorRes))
        valTv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
        valTv.typeface = android.graphics.Typeface.MONOSPACE
        valTv.typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
        valTv.fontFeatureSettings = "tnum"
        col.addView(valTv)
        val labTv = TextView(this)
        labTv.text = label
        labTv.setTextColor(colorOf(R.color.ds_text_dim))
        labTv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10f)
        col.addView(labTv)
        return col
    }

    private fun statsDivider(): android.view.View {
        val v = android.view.View(this)
        v.setBackgroundColor(colorOf(R.color.ds_stroke))
        val lp = LinearLayout.LayoutParams((resources.displayMetrics.density).toInt(), LinearLayout.LayoutParams.MATCH_PARENT)
        lp.topMargin = (2 * resources.displayMetrics.density).toInt()
        lp.bottomMargin = (2 * resources.displayMetrics.density).toInt()
        v.layoutParams = lp
        return v
    }

    /** Найдовша робоча зміна дня: сегменти, розділені відпочинком 3+ годин. */
    private fun longestDuty(tl: IntArray): Int {
        var segFirst = -1
        var segLast = -1
        var restRun = 0
        var best = 0
        fun close() {
            if (segFirst >= 0 && segLast >= segFirst) best = maxOf(best, segLast + 1 - segFirst)
            segFirst = -1
            segLast = -1
        }
        for (i in 0 until 1440) {
            val v = tl[i]
            if (v in 1..3) {
                if (segFirst < 0) segFirst = i
                segLast = i
                restRun = 0
            } else if (v == 0) {
                restRun++
                if (restRun >= 180) close()
            }
        }
        close()
        return best
    }

    /** Позначки відкриття/закриття зміни з EF Places (початок/кінець роботи). */
    private fun addShiftMarkerRow(dayKey: Int) {
        val places = CardStore.info?.places.orEmpty()
        if (places.isEmpty()) return
        val cal = java.util.Calendar.getInstance()
        val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
        var opened: Long? = null
        var closed: Long? = null
        for (p in places) {
            cal.timeInMillis = p.entryEpochSec * 1000
            val k = cal.get(java.util.Calendar.YEAR) * 10000 +
                (cal.get(java.util.Calendar.MONTH) + 1) * 100 +
                cal.get(java.util.Calendar.DAY_OF_MONTH)
            if (k != dayKey) continue
            if (p.entryType == 0) {
                if (opened == null || p.entryEpochSec < opened) opened = p.entryEpochSec
            } else if (p.entryType == 1) {
                if (closed == null || p.entryEpochSec > closed) closed = p.entryEpochSec
            }
        }
        if (opened == null && closed == null) return
        val sb = StringBuilder("\uD83D\uDD52 Зміна (запис картки): ")
        if (opened != null) sb.append("відкрита ").append(fmt.format(java.util.Date(opened)))
        if (opened != null && closed != null) sb.append(" • ")
        if (closed != null) sb.append("закрита ").append(fmt.format(java.util.Date(closed)))
        addRow(dsDayIssues, sb.toString(), R.color.ds_accent, false, 13f)
    }

    private class DaySeg(val start: Int, val end: Int, val label: String, val colorRes: Int)

    /**
     * Усі інтервали дня (без стиснення нічного відпочинку) для вертикального графа.
     * Відпочинок: ≥ 3 год — добовий 🛌, коротший — пауза ☕. Підпис містить часовий діапазон.
     * Серії з 2+ підряд коротких (< 5 хв) інтервалів зливаються в один "маневровий" рядок,
     * щоб не засмічувати граф.
     */
    private fun daySegments(tl: IntArray): List<DaySeg> {
        val out = ArrayList<DaySeg>()
        var m = 0
        while (m < 1440) {
            val t = tl[m]
            var end = m
            while (end < 1440 && tl[end] == t) end++
            val len = end - m
            if (t in 0..3) {
                val (icon, col) = when (t) {
                    3 -> "\uD83D\uDE9B" to R.color.ds_legend_drive
                    2 -> "\uD83D\uDD27" to R.color.ds_legend_work
                    1 -> "\uD83D\uDCCB" to R.color.ds_legend_avail
                    else -> if (len >= 180) "\uD83D\uDECC" to R.color.ds_legend_rest
                        else "\u2615" to R.color.ds_legend_rest
                }
                out.add(DaySeg(m, end, "$icon ${Regulation.hm(m)}–${Regulation.hm(end)} ${Regulation.hm(len)}", col))
            }
            m = end
        }
        return mergeManeuvers(out)
    }

    /** Серії з 2+ підряд інтервалів коротших за 5 хв = маневрування: одна зведена строка. */
    private fun mergeManeuvers(segs: List<DaySeg>): List<DaySeg> {
        val out = ArrayList<DaySeg>(segs.size)
        var i = 0
        while (i < segs.size) {
            var j = i
            while (j < segs.size && segs[j].end - segs[j].start < 5) j++
            if (j - i >= 2) {
                val first = segs[i]
                val last = segs[j - 1]
                val total = segs.subList(i, j).sumOf { it.end - it.start }
                out.add(
                    DaySeg(
                        first.start, last.end,
                        "\uD83D\uDD00 ${Regulation.hm(first.start)}–${Regulation.hm(last.end)} ${Regulation.hm(total)}",
                        R.color.ds_legend_mix
                    )
                )
                i = j
            } else {
                out.add(segs[i])
                i++
            }
        }
        return out
    }

    private fun legendChip(row: LinearLayout, colorRes: Int, label: String) {
        val tv = TextView(this)
        tv.text = "\u25A0 $label"
        tv.setTextColor(colorOf(colorRes))
        tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
        tv.setPadding(0, 0, dp(10), 0)
        row.addView(tv)
    }

    private fun statCell(row: LinearLayout, icon: String, value: String, label: String, colorRes: Int) {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        val iconTv = TextView(this)
        iconTv.text = icon
        iconTv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
        col.addView(iconTv)
        val valTv = TextView(this)
        valTv.text = value
        valTv.setTextColor(colorOf(colorRes))
        valTv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17f)
        valTv.typeface = android.graphics.Typeface.DEFAULT_BOLD
        valTv.fontFeatureSettings = "tnum"
        col.addView(valTv)
        val labTv = TextView(this)
        labTv.text = label
        labTv.setTextColor(colorOf(R.color.ds_text_dim))
        labTv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10f)
        col.addView(labTv)
        row.addView(col)
    }

    /** Хронологічний лог дня: послідовні інтервали одного режиму. */
    private fun dayEvents(tl: IntArray): List<DayEvent> {
        val out = ArrayList<DayEvent>()
        var m = 0
        while (m < 1440) {
            val t = tl[m]
            var end = m
            while (end < 1440 && tl[end] == t) end++
            val len = end - m
            val minRun = if (t == 0) 240 else 15
            if (t in 0..3 && len >= minRun) {
                val (label, col) = when (t) {
                    3 -> "\uD83D\uDE9B водіння" to R.color.ds_green
                    2 -> "\uD83D\uDD27 робота" to R.color.ds_orange
                    1 -> "\uD83D\uDCCB готовність" to R.color.ds_text_dim
                    else -> "\uD83D\uDECF відпочинок" to R.color.ds_blue
                }
                out.add(DayEvent(m, end, "$label ${Regulation.hm(len)}", col))
            }
            m = end
        }
        return out
    }

    /** Текстовий висновок під графікою: підсумок порушень + тижневі суми їзди. */
    private fun renderAnalysisSummary(
        infos: List<DayAnalysis>,
        weekTens: Map<Int, Int>,
        weekWork: Map<Int, Int>
    ) {
        analysisList.removeAllViews()
        val viol = infos.count { it.severity == 2 }
        val warn = infos.count { it.severity == 1 }
        // dsUiFix54: короткий і завжди повний висновок — обидва лічильники одразу,
        // без «з захованого» дублювання у варіанті when
        val head = StringBuilder().apply {
            if (viol > 0) append("✖ Порушень: $viol")
            if (warn > 0) {
                if (isNotEmpty()) append(" • ")
                append("⚠ Зауважень: $warn")
            }
            if (isEmpty()) append("✓ Усі дні відповідають нормативам")
            // dsUiFix140: на скількох днях побудований висновок
            if (isNotEmpty() && infos.isNotEmpty()) append(" • днів: ${infos.size}")
        }.toString()
        addRow(
            analysisList,
            head,
            when {
                viol > 0 -> R.color.ds_red
                warn > 0 -> R.color.ds_amber
                else -> R.color.ds_green
            },
            true, 15f
        )

        val weekDriving = HashMap<Int, Int>()
        for (info in infos) {
            val wk = mondayKeyOf(info.day.key)
            weekDriving[wk] = (weekDriving[wk] ?: 0) + info.day.drivingMinutes
        }
        val weekKeys = weekDriving.keys.sorted()
        val weekData = weekKeys.associateWith { wk ->
            Triple(weekDriving[wk] ?: 0, weekWork[wk] ?: 0, weekTens[wk] ?: 0)
        }
        fun weekBad(s: Triple<Int, Int, Int>) =
            s.first > Regulation.WEEKLY || s.second > 3600 || s.third > 2
        val badWeeks = weekData.filterValues { weekBad(it) }
        if (badWeeks.isEmpty()) {
            addRow(
                analysisList,
                // dsUiFix55: коротший рядок без переліку лімітів (він у розкривашці нижче)
                "✓ Тижневі ліміти дотримані",
                R.color.ds_green, false, 13f
            )
        } else {
            // dsUiFix79: тижні з перевищенням — жирним, щоб не згубити у списку
            for ((wk, s) in badWeeks) {
                val over = mutableListOf<String>()
                if (s.first > Regulation.WEEKLY) over.add("їзда +${Regulation.hm(s.first - Regulation.WEEKLY)} понад 56:00")
                if (s.second > 3600) over.add("робота +${Regulation.hm(s.second - 3600)} понад 60:00")
                if (s.third > 2) over.add("десятків ${s.third} (макс. 2)")
                addRow(
                    analysisList,
                    "✖ Тиждень ${weeklyDate(wk)}: ${over.joinToString("; ")}",
                    R.color.ds_red, true, 13f
                )
            }
        }
        val weeksHead = TextView(this)
        // dsUiFix56: у заголовку одразу видно скільки тижнів з перевищенням
        weeksHead.text = (if (weekSummaryExpanded) "▼" else "▸") +
            " Усі тижні (${weekKeys.size}): їзда / робота / десятки" +
            (if (badWeeks.isNotEmpty()) " • ✖ ${badWeeks.size}" else "")
        weeksHead.setTextColor(colorOf(R.color.ds_text_dim))
        weeksHead.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
        weeksHead.setPadding(0, dp(8), 0, dp(2))
        weeksHead.setOnClickListener {
            weekSummaryExpanded = !weekSummaryExpanded
            renderAnalysis()
        }
        analysisList.addView(weeksHead)
        if (weekSummaryExpanded) {
            for (wk in weekKeys) {
                val s = weekData[wk]!!
                addRow(
                    analysisList,
                    "Тиждень ${weeklyDate(wk)}: їзда ${Regulation.hm(s.first)} з 56:00 • робота ${Regulation.hm(s.second)} з 60:00 • десяток ${s.third}/2",
                    if (weekBad(s)) R.color.ds_red else R.color.ds_text_dim, false, 13f
                )
            }
        }
        renderControlEvents()
        addRow(
            analysisList,
            // dsUiFix59: стиснутий рядок нормативів
            "Нормативи: ЄС 561/2006 ст. 6–8, 2002/15/EC. Оцінка приблизна — звіряй з роздруком.",
            R.color.ds_text_dim, false, 11f
        )
        applyUiScale(analysisList)
    }

    /** Події контролю з картки: OUT OF SCOPE/пором (EF 0522), події (0502), несправності (0503). */
    private fun renderControlEvents() {
        val info = CardStore.info ?: return
        val conds = info.specificConditions
        val faults = info.faults
        val events = info.events
        if (conds.isEmpty() && faults.isEmpty() && events.isEmpty()) return
        val total = conds.size + faults.size + events.size
        val fmt = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", java.util.Locale.US)
        val header = TextView(this)
        header.text = (if (controlEventsExpanded) "▼" else "▸") +
            " \uD83D\uDEA8 ПОДІЇ КОНТРОЛЮ ($total) — EF 0522/0502/0503"
        header.setTextColor(colorOf(R.color.ds_amber))
        header.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
        header.typeface = android.graphics.Typeface.DEFAULT_BOLD
        header.setPadding(0, dp(10), 0, dp(2))
        header.setOnClickListener {
            controlEventsExpanded = !controlEventsExpanded
            renderAnalysis()
        }
        analysisList.addView(header)
        if (!controlEventsExpanded) {
            // dsUiFix66: у згорнутому стані видно останню подію — не треба розгортати, щоб згадати
            val lastFault = faults.lastOrNull()
            val lastEv = events.lastOrNull()
            val preview = when {
                lastFault != null -> "остання несправність: ${faultName(lastFault.type)} — ${fmt.format(lastFault.beginEpochSec * 1000)}"
                lastEv != null -> "остання подія: ${eventName(lastEv.type)} — ${fmt.format(lastEv.beginEpochSec * 1000)}"
                conds.isNotEmpty() -> "умови (пором/out of scope): ${conds.size}"
                else -> null
            }
            if (preview != null) {
                // dsUiFix78: тап по прев'ю теж розгортає список — не тільки по заголовку
                val pv = TextView(this)
                pv.text = "· $preview — натисни, щоб розгорнути"
                pv.setTextColor(colorOf(R.color.ds_text_dim))
                pv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
                pv.setPadding(0, dp(2), 0, dp(2))
                pv.setOnClickListener {
                    controlEventsExpanded = true
                    renderAnalysis()
                }
                analysisList.addView(pv)
            }
            return
        }
        if (conds.isNotEmpty()) {
            var openT: Long? = null
            var openFerry = false
            fun emit(begin: Long, end: Long, ferry: Boolean, unfinished: Boolean) {
                val icon = if (ferry) "\uD83D\uDEF3" else "\uD83D\uDEAB"
                val name = if (ferry) "Пором/поїзд" else "OUT OF SCOPE"
                val tail = if (unfinished) " — без завершення" else ""
                addRow(
                    analysisList,
                    "$icon $name ${fmt.format(begin * 1000)} – ${fmt.format(end * 1000)}$tail",
                    if (ferry) R.color.ds_blue else R.color.ds_amber, false, 13f
                )
            }
            for (c in conds) {
                when {
                    c.type == 1 || c.type == 3 -> {
                        if (openT != null) emit(openT, c.epochSec, openFerry, true)
                        openT = c.epochSec
                        openFerry = c.type == 3
                    }
                    c.type == 2 || c.type == 4 -> {
                        if (openT != null) {
                            emit(openT, c.epochSec, openFerry, false)
                            openT = null
                        }
                    }
                }
            }
            if (openT != null) emit(openT, openT, openFerry, true)
        }
        // dsUiFix113: заголовок секції несправностей
        if (faults.isNotEmpty()) addRow(analysisList, "НЕСПРАВНОСТІ (${faults.size})", R.color.ds_amber, true, 12f)
        for (f in faults.asReversed()) {
            val plate = if (f.plate.isNotEmpty()) {
                " • ${flagOf(nationUa[f.nation]?.second ?: "")} ${f.plate}"
            } else ""
            addRow(
                analysisList,
                "\uD83D\uDD27 ${fmt.format(f.beginEpochSec * 1000)} — ${faultName(f.type)}$plate",
                R.color.ds_amber, false, 13f
            )
        }
        // dsUiFix114: заголовок секції подій
        if (events.isNotEmpty()) addRow(analysisList, "ПОДІЇ (${events.size})", R.color.ds_red, true, 12f)
        for (e in events.asReversed()) {
            val plate = if (e.plate.isNotEmpty()) {
                " • ${flagOf(nationUa[e.nation]?.second ?: "")} ${e.plate}"
            } else ""
            addRow(
                analysisList,
                "\u26A0 ${fmt.format(e.beginEpochSec * 1000)} — ${eventName(e.type)}$plate",
                R.color.ds_red, false, 13f
            )
        }
        // dsUiFix115: маркер довідки у футері подій контролю
        addRow(
            analysisList,
            "ⓘ Перше, що перевіряє інспекція: їзда без картки, швидкість, несправності та OUT OF SCOPE.",
            R.color.ds_text_dim, false, 11f
        )
    }

    private fun faultName(t: Int): String = when (t) {
        0x30 -> "Загальна несправність тахографа"
        0x31 -> "Внутрішня помилка тахографа"
        0x32 -> "Несправність принтера"
        0x33 -> "Немає зв'язку з датчиком руху"
        0x34 -> "Помилка завантаження даних (невдала спроба зчитування)"
        0x35 -> "Несправність датчика руху"
        else -> String.format("Несправність 0x%02X", t)
    }

    private fun eventName(t: Int): String = when (t) {
        1 -> "Їзда без дійсної картки водія"
        2 -> "Конфлікт карток"
        3 -> "Перевищення швидкості"
        4 -> "Переривання живлення"
        5 -> "Несправність тахографа"
        6 -> "Помилка даних часу"
        7 -> "Проблема з датчиком руху"
        else -> String.format("Подія 0x%02X", t)
    }

    /**
     * Компактне зчитування картки прямо з головного екрана: та сама перевірена
     * послідовність CardDownload, тільки маленьке поле прогресу замість логу.
     */
    @SuppressLint("MissingPermission")
    private fun readCardCompact() {
        val address = deviceAddress
        if (address == null) {
            logLine("Тахограф не вибраний: відкрийте екран «Зв'язок» і підключіться")
            return
        }
        if (!readInProgress.compareAndSet(false, true)) return
        val hasPermission = ContextCompat.checkSelfPermission(
            this, Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            readInProgress.set(false)
            blePermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            return
        }
        val device = try {
            (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                ?.getRemoteDevice(address)
        } catch (e: Exception) {
            logLine("Немає збереженого тахографа: ${e.message}")
            null
        }
        if (device == null) {
            logLine("Тахограф не знайдений: відкрийте екран «Зв'язок» і підключіться")
            readInProgress.set(false)
            return
        }
        readCardButton.isEnabled = false
        setConnectState(1, "⏳ З'єднання…")
        readProgress.visibility = android.view.View.VISIBLE
        readProgress.isIndeterminate = true
        readProgressText.visibility = android.view.View.VISIBLE
        readProgressText.text = "Підготовка…"
        try {
            readWakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MistralTacho:CardReadCompact")
                .apply { setReferenceCounted(false); acquire(30L * 60L * 1000L) }
        } catch (_: Exception) {
        }
        lifecycleScope.launch {
            val sid = link.currentSessionId
            try {
                val transfer = CardDownload.download(
                    applicationContext,
                    link,
                    device,
                    log = { msg -> runOnUiThread { logLine(msg) } },
                    progress = { msg -> runOnUiThread {
                        readProgressText.text = CardDownload.progressLabel(msg)
                        CardDownload.progressBytes(msg)?.let { bytes ->
                            readProgress.isIndeterminate = false
                            readProgress.progress =
                                (bytes * 100 / CardDownload.ESTIMATED_TOTAL_BYTES).toInt().coerceIn(0, 100)
                        }
                    } }
                )
                readProgress.isIndeterminate = false
                readProgress.progress = readProgress.max
                readProgressText.text = "Готово: %.1f КБ".format(transfer.payload.size / 1024.0)
                setConnectState(2, "📞 Тахограф ✓")
                try {
                    renderCard()
                } catch (e: Exception) {
                    logLine("Помилка показу картки: ${e.message}")
                }
                try {
                    renderDecisionPanel()
                } catch (_: Exception) {
                }
                updateCardDataStrip()
            } catch (e: kotlinx.coroutines.CancellationException) {
                logLine("Зчитування перервано")
            } catch (e: Exception) {
                logLine("Помилка зчитування: ${e.message}")
                readProgressText.text = "Помилка зчитування"
                setConnectState(3, "📞 Помилка зв'язку")
            } finally {
                try {
                    readWakeLock?.let { if (it.isHeld) it.release() }
                } catch (_: Exception) {
                }
                readWakeLock = null
                readCardButton.isEnabled = true
                readInProgress.set(false)
                // Не розриваємо GATT, який вже використовується новою сесiєю (оновлення екрана).
                if (sid == link.currentSessionId) {
                    try {
                        link.disconnectQuietly()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private val ACTION_USB_PERMISSION = "com.mistral.tacho.USB_PERMISSION"

    private var pendingUsbDevice: android.hardware.usb.UsbDevice? = null

    private val usbPermissionReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val dev = pendingUsbDevice
            pendingUsbDevice = null
            val granted = intent.getBooleanExtra(android.hardware.usb.UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (granted && dev != null) runUsbCardRead(dev)
            else logLine("Дозвіл на USB-кардридер не надано")
        }
    }

    /** Підменю "З'єднання": тахограф (BLE), кардридер (USB), імпорт файлу. */
    private fun setConnectState(state: Int, label: String) {
        connectState = state
        connectButton.text = label
        connectButton.backgroundTintList = ColorStateList.valueOf(
            colorOf(
                when (state) {
                    1 -> R.color.ds_amber
                    2 -> R.color.ds_green
                    3 -> R.color.ds_red
                    else -> R.color.ds_blue
                }
            )
        )
    }

    private fun openConnectionMenu() {
        val usbManager = getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager
        val reader = com.mistral.tacho.usb.UsbCardReader.findReader(usbManager)
        val bleStatus = when {
            connectState == 2 -> "підключено ✓"
            connectState == 1 -> "з'єднання…"
            connectState == 3 -> "помилка зв'язку"
            deviceAddress == null -> "не обрано"
            else -> "вибрано"
        }
        val usbStatus = when {
            reader == null -> "не підключено"
            !com.mistral.tacho.usb.UsbCardReader.hasPermission(usbManager, reader) -> "потрібен дозвіл"
            else -> "готовий"
        }
        val items = arrayOf(
            "📡 Підключитися до тахографа (BLE) — $bleStatus",
            "💾 Зчитати картку (.ddd) — BLE",
            "\uD83D\uDCB3 Кардрідер (USB) — $usbStatus",
            "\uD83D\uDCC4 Імпорт .ddd з файлу…",
            "🔍 Вибрати інший тахограф…"
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("З'єднання")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> if (deviceAddress == null) startActivity(Intent(this, MainActivity::class.java)) else refresh()
                    1 -> readCardCompact()
                    2 -> startUsbCardRead(reader)
                    3 -> importLauncher.launch(arrayOf("*/*"))
                    4 -> startActivity(Intent(this, MainActivity::class.java))
                }
            }
            .setNegativeButton("Закрити", null)
            .show()
    }

    private fun startUsbCardRead(reader: android.hardware.usb.UsbDevice?) {
        val usbManager = getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager
        val dev = reader ?: com.mistral.tacho.usb.UsbCardReader.findReader(usbManager)
        if (dev == null) {
            logLine("USB-кардридер не знайдено — підключи ридер зі вставленою карткою водія")
            android.widget.Toast.makeText(this, "Кардридер не знайдено", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        if (!com.mistral.tacho.usb.UsbCardReader.hasPermission(usbManager, dev)) {
            pendingUsbDevice = dev
            val pi = android.app.PendingIntent.getBroadcast(
                this, 0,
                Intent(ACTION_USB_PERMISSION).setPackage(packageName),
                android.app.PendingIntent.FLAG_MUTABLE
            )
            usbManager.requestPermission(dev, pi)
            return
        }
        runUsbCardRead(dev)
    }

    private fun runUsbCardRead(dev: android.hardware.usb.UsbDevice) {
        readCardButton.isEnabled = false
        readProgress.visibility = android.view.View.VISIBLE
        readProgress.isIndeterminate = true
        readProgressText.visibility = android.view.View.VISIBLE
        readProgressText.text = "Картридер: підготовка…"
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val payload = com.mistral.tacho.usb.UsbCardReader.readDriverCard(applicationContext, dev) { msg ->
                    runOnUiThread { readProgressText.text = "Картридер: $msg" }
                }
                CardStore.save(applicationContext, payload)
                logLine("Картку зчитано з кардридера: ${payload.size} Б")
                try {
                    // dsUiFix48: свіже зчитування з кардрідера
                    CardStore.info = CardParser.parse(payload, System.currentTimeMillis() / 1000L)
                    logLine("Картка: ${CardStore.info?.fullName ?: "?"}, файлів: ${CardStore.info?.fileCount}")
                } catch (e: Exception) {
                    logLine("Розбір .ddd не вдався: ${e.message}")
                }
                runOnUiThread {
                    readProgress.isIndeterminate = false
                    readProgress.progress = readProgress.max
                    readProgressText.text = "Готово: %.1f КБ".format(payload.size / 1024.0)
                    try { renderCard() } catch (e: Exception) { logLine("Помилка показу картки: ${e.message}") }
                    updateCardDataStrip()
                    refresh()
                }
            } catch (e: Exception) {
                logLine("Помилка кардридера: ${e.message}")
                runOnUiThread {
                    readProgress.isIndeterminate = false
                    readProgress.visibility = android.view.View.GONE
                    readProgressText.text = "Помилка кардридера"
                    android.widget.Toast.makeText(
                        this@DriverStateActivity,
                        "Помилка кардридера: ${e.message}",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                runOnUiThread { readCardButton.isEnabled = true }
            }
        }
    }

    /** Смужка свіжості даних картки: коли зчитано і за який день показуємо аналітику. */
    private fun updateCardDataStrip() {
        val savedAt = CardStore.lastSavedAt(this)
        val latest = CardStore.info?.dailyActivities
            ?.takeIf { it.isNotEmpty() }
            ?.let { CardAnalytics.latestLocalDay(it) }
        if (savedAt == null || CardStore.info == null) {
            cardDataText.text = "Картка: не зчитана"
            cardDataText.setTextColor(colorOf(R.color.ds_amber))
            return
        }
        val fmt = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US)
        val fresh = latest != null && latest.key == todayKey()
        cardDataText.text = buildString {
            append("Картка: зчитано ").append(fmt.format(java.util.Date(savedAt)))
            if (latest != null) {
                append(" • дані до ").append(CardAnalytics.formatDayKey(latest.key))
            }
        }
        cardDataText.setTextColor(colorOf(if (fresh) R.color.ds_text_dim else R.color.ds_amber))
    }

    private fun render(live: LiveReader.LiveState, speedKmh: Double?) {
        val now = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        lastSpeedKmh = speedKmh
        lastLive = live
        lastRefreshTime = now

        val info = CardStore.info
        val dailies = info?.dailyActivities ?: emptyList()
        val latest = if (dailies.isEmpty()) null else CardAnalytics.latestLocalDay(dailies)
        val cardCurrent = latest != null && latest.key == todayKey()
        val stats = if (dailies.isNotEmpty()) CardAnalytics.analyze(dailies) else null

        val st = Regulation.compute(live, speedKmh, stats, cardCurrent, latest?.drivingMinutes)

        // --- HERO ---
        updatedAtText.text = "Оновлено о $now" + when {
            info == null -> ""
            cardCurrent -> " • ✓ дані актуальні"
            latest != null -> " • ⚠ потрібне оновлення картки (дані з ${String.format("%02d.%02d", latest.key % 100, latest.key / 100 % 100)})"
            else -> " • ⚠ потрібне оновлення картки"
        }
        updatedAtText.setTextColor(
            colorOf(
                if (info != null && !cardCurrent) R.color.ds_amber else R.color.ds_text_dim
            )
        )
        statusText.text = when (st.mode) {
            Regulation.Mode.DRIVING -> "\uD83D\uDE9B " + st.modeTitle
            Regulation.Mode.PAUSE -> "\u2615 " + st.modeTitle
            Regulation.Mode.REST -> "\uD83D\uDECF " + st.modeTitle
            Regulation.Mode.UNKNOWN -> "\u2753 " + st.modeTitle
        }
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
        // Тоновий фон + обводка стану (еталон GlanceScreen: green/amber/red/blue soft + border).
        heroCard.setBackgroundResource(
            when {
                st.countdownAlert -> R.drawable.bg_hero_red
                st.mode == Regulation.Mode.DRIVING -> when {
                    (st.continuousLeftMin ?: 999) <= 10 -> R.drawable.bg_hero_red
                    (st.continuousLeftMin ?: 999) <= 30 -> R.drawable.bg_hero_amber
                    else -> R.drawable.bg_hero_green
                }
                st.mode == Regulation.Mode.PAUSE -> R.drawable.bg_hero_blue
                st.mode == Regulation.Mode.REST -> R.drawable.bg_hero_blue
                else -> R.drawable.bg_card
            }
        )
        heroCountdownLabel.text = when (st.mode) {
            Regulation.Mode.DRIVING -> if (st.breakTier15Done) "до зупинки (потрібно 30 хв)"
            else "до обов'язкової перерви 45 хв"
            Regulation.Mode.PAUSE -> "пауза триває (перерва 15+30)"
            Regulation.Mode.REST -> "добовий відпочинок триває"
            Regulation.Mode.UNKNOWN -> ""
        }
        // Точний час на годиннику під таймером (еталон GlanceScreen: "Стоп до HH:MM" / "... буде о HH:MM").
        fun heroClockIn(minFromNow: Int): String {
            val c = java.util.Calendar.getInstance()
            c.add(java.util.Calendar.MINUTE, minFromNow)
            return java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(c.time)
        }
        when (st.mode) {
            Regulation.Mode.DRIVING -> {
                val hardLeft = listOfNotNull(
                    st.continuousLeftMin, st.dailyLeftMin, st.weeklyLeftMin, st.twoWeekLeftMin
                ).minOrNull()
                heroClockNote.text = hardLeft?.let { "Стоп до " + heroClockIn(it) }
                heroClockNote.setTextColor(
                    colorOf(if (st.countdownAlert) R.color.ds_red else R.color.ds_text)
                )
            }
            Regulation.Mode.PAUSE -> {
                val driveLeft = listOfNotNull(st.continuousLeftMin, st.dailyLeftMin).minOrNull()
                heroClockNote.text = driveLeft?.let { "Водіння доступне: " + Regulation.hm(it) }
                heroClockNote.setTextColor(colorOf(R.color.ds_text))
            }
            Regulation.Mode.REST -> {
                val elapsed = st.pauseElapsedMin ?: 0
                if (elapsed >= FULL_REST_MIN) {
                    heroClockNote.text = "✓ повний 11:00 є — можна починати нову зміну"
                    heroClockNote.setTextColor(colorOf(R.color.ds_green))
                } else {
                    heroClockNote.text = "Повний 11:00 буде о " + heroClockIn(FULL_REST_MIN - elapsed)
                    heroClockNote.setTextColor(colorOf(R.color.ds_text))
                }
            }
            Regulation.Mode.UNKNOWN -> heroClockNote.text = null
        }
        heroClockNote.visibility =
            if (heroClockNote.text.isNullOrBlank()) android.view.View.GONE else android.view.View.VISIBLE
        // Другорядний рядок HERO (еталон GlanceScreen): "Зміна 13:00 до HH:MM".
        fun heroClockAt(epochMin: Long): String {
            val sameDay = epochMin * 60000L / 86_400_000L == System.currentTimeMillis() / 86_400_000L
            val f = if (sameDay) java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
            else java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US)
            return f.format(java.util.Date(epochMin * 60000L))
        }
        val shiftEnd = if (st.mode == Regulation.Mode.DRIVING || st.mode == Regulation.Mode.PAUSE)
            stats?.shiftStartEpochMin?.let { "Зміна 13:00 до " + heroClockAt(it + 780) } else null
        heroClockNote2.text = shiftEnd
        heroClockNote2.visibility =
            if (shiftEnd.isNullOrBlank()) android.view.View.GONE else android.view.View.VISIBLE
        heroHintText.text = st.modeHint
        speedText.text = if (speedKmh != null) String.format("%.0f км/год", speedKmh)
                         else "Швидкість: недоступно"

        renderAlerts(st, stats)

        // --- КІЛЬЦЯ ---
        // 1. Безперервне водіння 4:30
        ringContinuous.max = Regulation.CONTINUOUS_LIMIT
        val contUsed = st.continuousUsedMin
        if (contUsed != null) {
            val cLeft = st.continuousLeftMin ?: 0
            val col = if (cLeft <= 15) R.color.ds_red
                      else if (cLeft <= 60) R.color.ds_orange
                      else R.color.ds_green
            ringContinuous.value = cLeft
            ringContinuous.arcColor = colorOf(col)
            ringContinuous.centerText = Regulation.hm(cLeft)
            ringContinuous.centerTextColor = colorOf(col)
            ringContinuous.subText = "з 4:30"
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
            ringDaily.value = dLeft
            ringDaily.arcColor = colorOf(col)
            ringDaily.centerText = Regulation.hm(dLeft)
            ringDaily.centerTextColor = colorOf(col)
            ringDaily.subText = "з " + Regulation.hm(st.dailyLimitMin)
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
            ringWeekly.value = wLeft
            ringWeekly.arcColor = colorOf(col)
            ringWeekly.centerText = Regulation.hm(wLeft)
            ringWeekly.centerTextColor = colorOf(col)
            ringWeekly.subText = "з 56:00"
        } else {
            ringWeekly.value = 0
            ringWeekly.arcColor = colorOf(R.color.ds_track)
            ringWeekly.centerText = "—"
            ringWeekly.centerTextColor = colorOf(R.color.ds_text_dim)
            ringWeekly.subText = "F99B не відповів"
        }
        ringWeekly.label = "ТИЖДЕНЬ 56:00"

        // 4. Два тижні 90:00 (кільце)
        val twUsed = st.twoWeekUsedMin
        if (twUsed != null) {
            val twLeft = st.twoWeekLeftMin ?: 0
            val col = if (twLeft <= 0) R.color.ds_red
                      else if (twLeft <= 300) R.color.ds_orange
                      else R.color.ds_green
            ringTwoWeek.max = Regulation.TWO_WEEK
            ringTwoWeek.value = twLeft
            ringTwoWeek.arcColor = colorOf(col)
            ringTwoWeek.centerText = Regulation.hm(twLeft)
            ringTwoWeek.centerTextColor = colorOf(col)
            ringTwoWeek.subText = "з 90:00"
        } else {
            ringTwoWeek.max = Regulation.TWO_WEEK
            ringTwoWeek.value = 0
            ringTwoWeek.arcColor = colorOf(R.color.ds_track)
            ringTwoWeek.centerText = "—"
            ringTwoWeek.centerTextColor = colorOf(R.color.ds_text_dim)
            ringTwoWeek.subText = "немає даних"
        }
        ringTwoWeek.label = "2 ТИЖНІ 90:00"

        // --- Відпочинок: компактно на головному, деталі — в «Деталі» ---
        var restMilestones: String? = null
        if (st.mode == Regulation.Mode.PAUSE || st.mode == Regulation.Mode.REST) {
            val elapsed = st.pauseElapsedMin ?: 0
            fun clockIn(minFromNow: Int): String {
                val c = java.util.Calendar.getInstance()
                c.add(java.util.Calendar.MINUTE, minFromNow)
                return java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(c.time)
            }
            fun at(limit: Int): String {
                val left = limit - elapsed
                return if (left <= 0) "\u2713вже є" else "о " + clockIn(left)
            }
            restEndText.visibility = android.view.View.VISIBLE
            if (elapsed >= REDUCED_REST_MIN) {
                restEndText.text = "\uD83D\uDECF \u2713 9:00 відпочинку виконано \u2014 можна починати зміну"
                restEndText.setTextColor(colorOf(R.color.ds_green))
            } else {
                restEndText.text = "\uD83D\uDECF Наступна зміна з " + clockIn(REDUCED_REST_MIN - elapsed)
                restEndText.setTextColor(colorOf(R.color.ds_text))
            }
            restMilestones = "Відпочинок:\n" +
                "\u2022 9:00 (скорочений добовий) " + at(REDUCED_REST_MIN) + " \u2014 після нього можна починати нову зміну\n" +
                "\u2022 3:00 " + at(180) + " \u2014 \u0447\u0430\u0441\u0442\u0438\u043d\u0430 \u0441\u043f\u043b\u0456\u0442\u0443 3+9: \u0434\u043e\u0441\u0438\u0434\u0438 \u043f\u0456\u0441\u043b\u044f \u043d\u0435\u0457 \u0449\u0435 9:00 \u2014 \u0431\u0443\u0434\u0435 \u043f\u043e\u0432\u043d\u0438\u0439 \u0434\u043e\u0431\u043e\u0432\u0438\u0439 \u0432\u0456\u0434\u043f\u043e\u0447\u0438\u043d\u043e\u043a, \u0434\u0435\u0432\u02bc\u044f\u0442\u043a\u0443 \u043d\u0435 \u0441\u043f\u0438\u0441\u0443\u0454\n" +
                "\u2022 11:00 (повний добовий) " + at(FULL_REST_MIN) + "\n" +
                "\u2022 24:00 (скорочений тижневий) " + at(1440) + " \u2014 потім треба компенсувати +9 год відпочинку до кінця 3-го тижня\n" +
                "\u2022 45:00 (тижневий) " + at(2700) + " \u2014 обнулює дев'ятки і десятки"
        } else {
            restEndText.visibility = android.view.View.GONE
        }

        // --- Великі клітинки залишку на головному екрані ---
        fun leftCell(v: TextView, sub: TextView, left: Int?, limit: Int, label: String) {
            if (left == null) {
                v.text = "—"
                v.setTextColor(colorOf(R.color.ds_text_dim))
                sub.text = label
            } else {
                v.text = Regulation.hm(left)
                v.setTextColor(colorOf(when {
                    left <= 0 -> R.color.ds_red
                    left <= 60 -> R.color.ds_orange
                    else -> R.color.ds_green
                }))
                sub.text = label + " з " + Regulation.hm(limit)
            }
        }
        leftCell(glDailyLeftText, glDailySubText, if (dayUsed != null) st.dailyLeftMin else null, st.dailyLimitMin, "ДЕНЬ")
        leftCell(glWeeklyLeftText, glWeeklySubText, if (weekUsed != null) st.weeklyLeftMin else null, Regulation.WEEKLY, "ТИЖДЕНЬ")
        glActionText.text = st.options.firstOrNull() ?: ""

        // --- ЗМІНА СЬОГОДНІ ТА ЗАПАСИ ТИЖНЯ ---
        val driveLeftCandidates = listOfNotNull(st.dailyLeftMin, st.weeklyLeftMin, st.twoWeekLeftMin)
        val shiftLeftMin = driveLeftCandidates.minOrNull()
        if (shiftLeftMin != null) {
            val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
            val endCal = java.util.Calendar.getInstance()
            endCal.add(java.util.Calendar.MINUTE, shiftLeftMin)
            fun clockOf(epochMin: Long): String = fmt.format(java.util.Date(epochMin * 60000L))
            shiftUntilText.visibility = android.view.View.VISIBLE
            val nowMin = java.util.Calendar.getInstance().timeInMillis / 60000L
            val dutyEndMin = stats?.shiftStartEpochMin?.plus(DUTY_LIMIT_MIN.toLong())
            if (st.mode == Regulation.Mode.PAUSE || st.mode == Regulation.Mode.REST) {
                when {
                    shiftLeftMin <= 0 && dutyEndMin != null -> {
                        shiftUntilText.text = "\uD83D\uDE9B Водіння вичерпано • зміна до " + clockOf(dutyEndMin) +
                            " (лишилось " + Regulation.hm((dutyEndMin - nowMin).coerceAtLeast(0L).toInt()) + ")"
                        shiftUntilText.setTextColor(colorOf(R.color.ds_red))
                    }
                    shiftLeftMin <= 0 -> {
                        shiftUntilText.text = "\uD83D\uDE9B Водіння на сьогодні вичерпано — чекай нову зміну після відпочинку"
                        shiftUntilText.setTextColor(colorOf(R.color.ds_red))
                    }
                    dutyEndMin == null -> {
                        shiftUntilText.text = "\uD83D\uDE9B Водіння в запасі: " + Regulation.hm(shiftLeftMin) +
                        " • межа зміни невідома"
                        shiftUntilText.setTextColor(colorOf(R.color.ds_text_dim))
                    }
                    nowMin >= dutyEndMin -> {
                        shiftUntilText.text = "\uD83D\uDE9B Зміна закінчилась о " + clockOf(dutyEndMin) + " — чекай нову зміну"
                        shiftUntilText.setTextColor(colorOf(R.color.ds_red))
                    }
                    nowMin + shiftLeftMin <= dutyEndMin -> {
                        shiftUntilText.text = "\uD83D\uDE9B Зміна відкрита до " + clockOf(dutyEndMin) + " • лишилось " +
                            Regulation.hm((dutyEndMin - nowMin).toInt()) + " — встигнеш"
                        shiftUntilText.setTextColor(colorOf(R.color.ds_green))
                    }
                    else -> {
                        shiftUntilText.text = "\uD83D\uDE9B Зміна до " + clockOf(dutyEndMin) + " • лишилось " +
                            Regulation.hm((dutyEndMin - nowMin).toInt()) + " — водіння не встигнеш"
                        shiftUntilText.setTextColor(colorOf(R.color.ds_orange))
                    }
                }
            } else if (dutyEndMin != null) {
                val remShift = (dutyEndMin - nowMin).coerceAtLeast(0L)
                shiftUntilText.text = "\uD83D\uDE9B Зміна до " + clockOf(dutyEndMin) + " • зміни лишилось " +
                    Regulation.hm(remShift.toInt())
                shiftUntilText.setTextColor(colorOf(if (remShift <= 30) R.color.ds_red else R.color.ds_text))
            } else {
                shiftUntilText.text = "\uD83D\uDE9B Водіння в запасі: " + Regulation.hm(shiftLeftMin)
                shiftUntilText.setTextColor(colorOf(if (shiftLeftMin <= 30) R.color.ds_red else R.color.ds_text))
            }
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
            shiftUntilText.visibility = android.view.View.VISIBLE
            shiftUntilText.text = "Зміна: невідомо"
            shiftUntilText.setTextColor(colorOf(R.color.ds_text_dim))
            shiftUntilHintText.text = "Потрібні дані: F99A/F99B (LIVE) або свіжа картка .ddd"
        }

        // --- ЗМІНА (робочий час): з якої години відкрита і яка допустима довжина ---
        val shiftStartEpoch = stats?.shiftStartEpochMin
        val shiftDuty = stats?.shiftDutyElapsedMin
        if (shiftStartEpoch != null && shiftDuty != null) {
            fun clockAt(epochMin: Long): String {
                val sameDay = epochMin * 60000L / 86_400_000L == System.currentTimeMillis() / 86_400_000L
                val f = if (sameDay) java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
                else java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US)
                return f.format(java.util.Date(epochMin * 60000L))
            }
            dutyText.visibility = android.view.View.VISIBLE
            dutyText.text = "\u231A Зміна з " + clockAt(shiftStartEpoch) + ", межа до " + clockAt(shiftStartEpoch + 780) +
                " • на зміні " + Regulation.hm(shiftDuty) + " з 13:00"
            dutyText.setTextColor(colorOf(if (shiftDuty > 780) R.color.ds_red else R.color.ds_text))
            dutyHintText.text = "Межа зміни: до " + clockAt(shiftStartEpoch + 780) +
                " (зі скороченим відпочинком 9:00 — до " + clockAt(shiftStartEpoch + 900) + ")"
        } else {
            dutyText.visibility = android.view.View.GONE
            dutyText.setTextColor(colorOf(R.color.ds_text_dim))
            dutyHintText.text = "Зчитайте або імпортуйте свіжу .ddd — початок зміни беремо з таймлайну картки"
        }
        if (restMilestones != null) {
            shiftUntilHintText.text = listOf(shiftUntilHintText.text.toString(), restMilestones)
                .filter { it.isNotBlank() }.joinToString("\n")
        }

        // --- Норма 2002/15/EC: пауза 30 хв після 6:00 роботи (молотки + їзда) ---
        val workMin = CardStore.info?.dailyActivities?.takeIf { it.isNotEmpty() }?.let { workSinceBreak(it) }
        if (workMin != null) {
            workText.visibility = android.view.View.VISIBLE
            val livePause = st.pauseElapsedMin
            when {
                st.mode == Regulation.Mode.PAUSE && livePause != null && livePause >= 30 -> {
                    workText.text = "\uD83D\uDD28 ✓ пауза 30 хв виконана — лічильник роботи скинуто"
                    workText.setTextColor(colorOf(R.color.ds_green))
                }
                workMin >= 360 -> {
                    workText.text = "\uD83D\uDD28 6:00 роботи (молотки+їзда) без паузи — потрібна пауза 30 хв"
                    workText.setTextColor(colorOf(R.color.ds_red))
                }
                workMin >= 300 -> {
                    val brkCal = java.util.Calendar.getInstance()
                    brkCal.add(java.util.Calendar.MINUTE, 360 - workMin)
                    val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
                    workText.text = "\uD83D\uDD28 Робота і їзда: " + Regulation.hm(workMin) + " з 6:00 — пауза 30 хв о " +
                        fmt.format(brkCal.time)
                    workText.setTextColor(colorOf(R.color.ds_amber))
                }
                else -> {
                    workText.text = "\uD83D\uDD28 Робота і їзда: " + Regulation.hm(workMin) + " з 6:00"
                    workText.setTextColor(colorOf(R.color.ds_text_dim))
                }
            }
        } else {
            workText.visibility = android.view.View.GONE
        }

        // --- Картка «Зміна 24 год і цикл 144 год» (еталон DetailsScreen) ---
        val dShiftStart = stats?.shiftStartEpochMin
        val dShiftDuty = stats?.shiftDutyElapsedMin
        if (dShiftStart != null && dShiftDuty != null) {
            fun clockAt(epochMin: Long): String {
                val sameDay = epochMin * 60000L / 86_400_000L == System.currentTimeMillis() / 86_400_000L
                val f = if (sameDay) java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
                else java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US)
                return f.format(java.util.Date(epochMin * 60000L))
            }
            shiftElapsedText.text = Regulation.hm(dShiftDuty)
            shiftElapsedText.setTextColor(colorOf(if (dShiftDuty > 780) R.color.ds_red else R.color.ds_text))
            shiftSinceText.text = "з " + clockAt(dShiftStart) + " · 13ч до " + clockAt(dShiftStart + 780)
        } else {
            shiftElapsedText.text = if (st.mode == Regulation.Mode.PAUSE || st.mode == Regulation.Mode.REST) "На відпочинку" else "—"
            shiftElapsedText.setTextColor(colorOf(R.color.ds_text_dim))
            shiftSinceText.text = ""
        }
        val d144 = stats?.weekly144LeftMin
        if (d144 != null) {
            val col144 = if (d144 < 0) R.color.ds_red else if (d144 <= 480) R.color.ds_amber else R.color.ds_text
            week144LeftText.text = when {
                d144 < 0 -> "прострочено " + Regulation.hm(-d144)
                else -> Regulation.hm(d144)
            }
            week144LeftText.setTextColor(colorOf(col144))
            week144StopText.text = stats?.weekly144DeadlineEpochMin?.let { dl ->
                val c = java.util.Calendar.getInstance()
                c.timeInMillis = dl * 60000L
                "стоп до " + java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US).format(c.time)
            } ?: ""
            bar144.max = 8640
            bar144.value = (8640 - d144).coerceIn(0, 8640)
            bar144.fillColor = colorOf(if (d144 < 0) R.color.ds_red else if (d144 <= 480) R.color.ds_amber else R.color.ds_accent)
        } else {
            week144LeftText.text = "—"
            week144LeftText.setTextColor(colorOf(R.color.ds_text_dim))
            week144StopText.text = ""
            bar144.max = 8640
            bar144.value = 0
            bar144.fillColor = colorOf(R.color.ds_track)
        }
        val dailiesNow = CardStore.info?.dailyActivities
        val splitDone = dailiesNow?.let {
            CardAnalytics.restEntries(it).any { e -> e.key == todayKey() && e.minutes in 180..539 && e.longPause }
        } ?: false
        splitNoteText.visibility = if (splitDone) android.view.View.VISIBLE else android.view.View.GONE
        if (splitDone) {
            splitNoteText.text = "\u2713 Вдень виконано відпочинок \u22653:00 — нічні 9:00 зараховуються як повний 3+9, дев'ятку не списано"
        }

        // --- Картка «Робочий час (Директива 2002/15/EC)» ---
        workNoPauseValue.text = if (workMin != null) Regulation.hm(workMin) + " / 6:00" else "—"
        workNoPauseValue.setTextColor(colorOf(when {
            workMin == null -> R.color.ds_text_dim
            workMin >= 360 -> R.color.ds_red
            workMin >= 300 -> R.color.ds_amber
            else -> R.color.ds_text
        }))
        val wkMonday = mondayKeyOf(todayKey())
        val weekWorkTotal = dailiesNow
            ?.takeIf { it.isNotEmpty() }
            ?.let { CardAnalytics.localDays(it) }
            ?.filter { it.key in wkMonday..todayKey() }
            ?.sumOf { it.drivingMinutes + it.workMinutes } ?: 0
        weekWorkValue.text = if (dailiesNow.isNullOrEmpty()) "—" else Regulation.hm(weekWorkTotal) + " / 60:00"
        weekWorkValue.setTextColor(colorOf(when {
            dailiesNow.isNullOrEmpty() -> R.color.ds_text_dim
            weekWorkTotal > 3600 -> R.color.ds_red
            weekWorkTotal >= 3240 -> R.color.ds_amber
            else -> R.color.ds_text
        }))
        val nightTotal = dailiesNow
            ?.takeIf { it.isNotEmpty() }
            ?.let { CardAnalytics.shifts(it) }
            ?.filter { it.endDayKey in wkMonday..todayKey() }
            ?.sumOf { it.nightWorkMin } ?: 0
        nightWorkValue.text = when {
            dailiesNow.isNullOrEmpty() -> "—"
            nightTotal <= 0 -> "Не було"
            else -> Regulation.hm(nightTotal) + " / 10:00"
        }
        nightWorkValue.setTextColor(colorOf(when {
            dailiesNow.isNullOrEmpty() -> R.color.ds_text_dim
            nightTotal > 600 -> R.color.ds_red
            else -> R.color.ds_text
        }))
        val rrLeft = stats?.reducedRestsUsed?.let { (REDUCED_RESTS_MAX - it).coerceAtLeast(0) }
        if (rrLeft != null) {
            reducedRestsLeftText.text = "${REDUCED_RESTS_MAX - rrLeft}/${REDUCED_RESTS_MAX}"
            reducedRestsLeftText.setTextColor(colorOf(if (rrLeft == 0) R.color.ds_red else R.color.ds_text))
        } else {
            reducedRestsLeftText.text = "—"
            reducedRestsLeftText.setTextColor(colorOf(R.color.ds_text_dim))
        }
        val extLeft = stats?.extendedDaysUsed?.let { (EXTENDED_DAYS_MAX - it).coerceAtLeast(0) }
        if (extLeft != null) {
            extendedDaysLeftText.text = "${EXTENDED_DAYS_MAX - extLeft}/${EXTENDED_DAYS_MAX}"
            extendedDaysLeftText.setTextColor(colorOf(if (extLeft == 0) R.color.ds_amber else R.color.ds_text))
        } else {
            extendedDaysLeftText.text = "—"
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
            // dsUiFix127: заголовок блоку джерел
            append("ДЖЕРЕЛА ДАНИХ:\n")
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
            restNowText.text = ""
            daysList.text = ""
            renderDecisionPanel()
            return
        }
        cardName.setTextColor(colorOf(R.color.ds_text))
        cardName.text = info.fullName ?: "Дані картки отримано"
        val lastDl = info.lastDownloadEpochSec
        val dlText = if (lastDl != null && lastDl > 0) {
            " • картку зчитано " + java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US)
                .format(java.util.Date(lastDl * 1000))
        } else ""
        // dsUiFix74: єдиний роздільник «•» у мета-рядку замість коми
        cardMeta.text = "Записів-файлів: ${info.fileCount}$dlText" +
            (info.licenceAuthority?.takeIf { it.isNotBlank() }?.let { " • $it" } ?: "")
        // dsUiFix77: дані застарілі (> 3 діб з моменту зчитування) — мета-рядок амбером
        cardMeta.setTextColor(
            if (lastDl != null && lastDl > 0 &&
                System.currentTimeMillis() / 1000 - lastDl > 3 * 86400
            ) colorOf(R.color.ds_amber) else colorOf(R.color.ds_text_dim)
        )

        renderWeekStats(info)

        val daily = CardAnalytics.latestLocalDay(info.dailyActivities)
        if (daily == null) {
            dailyDriving.text = ""
            dailyLeft.text = ""
            dayLabel.text = ""
            strip.timeline = null
            strip.invalidate()
            dayScheduleText.text = ""
            daysList.text = "Записів активності в картці не знайдено"
            renderDecisionPanel()
            return
        }
        // dsUiFix128: ліміт 9:00 одразу видно
        dailyDriving.text = "Денне водіння: " + Regulation.hm(daily.drivingMinutes) + " • ліміт 9:00"
        val left = (DAILY_LIMIT_MIN - daily.drivingMinutes)
        // dsUiFix73: головна цифра дня кольором — зелена з запасом, амбер близько ліміту, червона вичерпана
        dailyDriving.setTextColor(
            colorOf(
                when {
                    left <= 0 -> R.color.ds_red
                    left <= 60 -> R.color.ds_amber
                    else -> R.color.ds_green
                }
            )
        )
        dailyLeft.text = when {
            left <= 0 -> "ДЕННИЙ ЛІМІТ 9:00 ВИЧЕРПАНО"
            else -> "Залишок: " + Regulation.hm(left) +
                " з 9:00 (10:00 — двічі на тиждень) • відпочинок за день: " + Regulation.hm(daily.restMinutes)
        }
        dailyLeft.setTextColor(
            if (left <= 0) colorOf(R.color.ds_red) else colorOf(R.color.ds_text_dim)
        )
        dayLabel.text = "Хронологія " + CardAnalytics.formatDayKey(daily.key) + " → аналіз дня"
        // dsUiFix75: тап по заголовку хронології одразу відкриває Аналіз на цей день
        dayLabel.setOnClickListener { openAnalysisDay(daily.key) }
        strip.timeline = daily.timeline
        strip.invalidate()
        dayScheduleText.text = buildDaySchedule(daily)
        daysList.text = buildDaysList(info)
        renderDecisionPanel()
    }

    private fun hm(min: Int): String = Regulation.hm(min)

    /**
     * Тривалість поточної паузи (хв) з таймлайну картки — тільки якщо дані за сьогодні.
     * F923 тахографа рахунок безперервного водіння на стоянці НЕ скидає, тому для
     * коректних «4:30 доступні знову» паузу беремо з картки.
     */
    private fun currentPauseMinutes(): Int? {
        val info = CardStore.info ?: return null
        val dailies = info.dailyActivities
        if (dailies.isEmpty()) return null
        val latest = CardAnalytics.latestLocalDay(dailies) ?: return null
        if (latest.key != todayKey()) return null
        return CardAnalytics.analyze(dailies).restElapsedMin
    }

    private fun todayKey(): Int {
        val c = java.util.Calendar.getInstance()
        return c.get(java.util.Calendar.YEAR) * 10000 +
            (c.get(java.util.Calendar.MONTH) + 1) * 100 + c.get(java.util.Calendar.DAY_OF_MONTH)
    }

    /**
     * Норма 2002/15/EC: пауза 30 хв після 6:00 робочого часу (робота + їзда).
     * Рахуємо хвилини роботи з таймлайну картки за сьогодні — з останньої паузи >= 30 хв.
     */
    private fun workSinceBreak(dailies: List<CardParser.DailyActivity>): Int? {
        val today = CardAnalytics.localDays(dailies).firstOrNull { it.key == todayKey() } ?: return null
        val nowCal = java.util.Calendar.getInstance()
        val nowMin = nowCal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + nowCal.get(java.util.Calendar.MINUTE)
        val tl = today.timeline
        var work = 0
        var pause = 0
        for (m in 0..minOf(nowMin, 1439)) {
            when (tl[m]) {
                2, 3 -> { work++; pause = 0 }
                0, 1 -> { pause++; if (pause >= 30) work = 0 }
            }
        }
        return work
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
        val latest = if (dailies.isEmpty()) null else CardAnalytics.latestLocalDay(dailies)
        val stats = if (dailies.isNotEmpty()) CardAnalytics.analyze(dailies) else null
        val dataCurrent = latest != null && latest.key == todayKey()
        val latestDate = latest?.let { CardAnalytics.formatDayKey(it.key) } ?: "—"

        val opt = StringBuilder()

        if (lastLive != null && lastSpeedKmh != null) {
            // Варіанти вже пораховані Regulation у render() — оновлюємо лише статус задач.
            renderTasksStatus()
            return
        }

        when {
            speed == null -> {
                // dsUiFix116: позначка очікування в невідомому стані
                opt.append("⏳ СТАН: НЕВИДОМИЙ — тахограф не відповів на запит швидкості (F902).\n\n")
                opt.append("• Натисніть «Оновити»: перший запит після підключення іноді втрачається.\n")
                opt.append("• Умови: Bluetooth увімкнено, тахограф у зоні досяжності.")
            }
            speed > 0.5 -> {
                opt.append(String.format("СТАН: ЇДЕТЕ (%.0f км/год)\n\n", speed))
                val cont = live?.continuousMinutes
                if (cont != null) {
                    val left = CONTINUOUS_LIMIT_MIN - cont
                    // dsUiFix82: узгоджені позначки ✓/✖ на рядках відліку
                    opt.append(if (left > 0) "✓ До обов'язкової перерви 45 хв: лишилось ${hm(left)}"
                               else "✖ ЛІМІТ 4:30 ВИЧЕРПАНО — зупинка на 45 хв")
                    opt.append("  (безперервне водіння ${hm(cont)})\n")
                    opt.append("  Перерва: 45 хв поспіль, або 15 + 30 хв.\n")
                } else {
                    // dsUiFix136: маркер очікування даних F923
                    opt.append("⏳ • До перерви 45 хв: НЕВИДОМО — F923 не відповів. Натисніть «Оновити».\n")
                }
                // dsUiFix87: наступна віха у русі — що закриється найближче
                if (dataCurrent && latest != null && stats != null) {
                    val l45 = live?.continuousMinutes?.let { CONTINUOUS_LIMIT_MIN - it } ?: Int.MAX_VALUE
                    val d1 = DAILY_LIMIT_MIN - latest.drivingMinutes
                    val w1 = WEEKLY_LIMIT_MIN - stats.weekDrivingMin
                    val t1 = TWO_WEEK_LIMIT_MIN - stats.twoWeekMin
                    val nm = listOf(l45, d1, w1, t1).filter { it > 0 }.minOrNull()
                    if (nm != null && nm != Int.MAX_VALUE) {
                        val nname = when (nm) {
                            l45 -> "обов'язкова перерва 45 хв"
                            d1 -> "денне водіння 9:00"
                            w1 -> "тиждень 56:00"
                            else -> "два тижні 90:00"
                        }
                        opt.append("  ⏱ Наступна віха: ").append(nname)
                        opt.append(" — через ").append(hm(nm)).append("\n")
                    }
                }
                if (dataCurrent && latest != null) {
                    val dayLeft = DAILY_LIMIT_MIN - latest.drivingMinutes
                    opt.append(if (dayLeft > 0) "✓ Денне водіння 9:00: лишилось ${hm(dayLeft)}" else "✖ Денне водіння 9:00: ВИЧЕРПАНО")
                    opt.append("  (сьогодні водіння ${hm(latest.drivingMinutes)})\n")
                    if (stats != null) {
                        // dsUiFix89: ✓/✖ на варіанті 10:00
                        if (stats.extendedDaysUsed < EXTENDED_DAYS_MAX) {
                            val ext = 600 - latest.drivingMinutes
                            opt.append("  ✓ Варіант 10:00 (подовжений день): лишилось ${hm(ext)} — використано ")
                            opt.append("${stats.extendedDaysUsed}/2 цього тижня\n")
                        } else {
                            opt.append("  ✖ Подовжені дні 10:00: використано 2/2 — недоступні.\n")
                        }
                        // dsUiFix85: ✓/✖ на тижневих лімітах
                        val wl = WEEKLY_LIMIT_MIN - stats.weekDrivingMin
                        opt.append(if (wl > 0) "✓ Тиждень 56:00: лишилось ${hm(wl)}" else "✖ Тиждень 56:00: ВИЧЕРПАНО")
                        val tw = TWO_WEEK_LIMIT_MIN - stats.twoWeekMin
                        opt.append(if (tw > 0) "\n✓ Два тижні 90:00: лишилось ${hm(tw)}" else "\n✖ Два тижні 90:00: ВИЧЕРПАНО")
                        opt.append("\n")
                    }
                } else {
                    // dsUiFix90: головний рядок старих даних — з позначкою статусу
                    opt.append("⏳ Денний/тижневий ліміт: НЕВІДОМІ — дані картки станом на ")
                    opt.append(latestDate).append(", не за сьогодні.\n")
                    opt.append("  Що потрібно: імпортувати свіжий .ddd або зчитати картку з тахографа.\n")
                }
            }
            else -> {
                // dsUiFix117: скільки триває пауза — прямо в заголовку
                opt.append("СТАН: СТОЇТЕ" +
                    (stats?.restElapsedMin?.let { " (пауза ${hm(it)})" } ?: " (пауза)") + "\n\n")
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
                    // dsUiFix81: наступна віха на стоянці — що закриється найближче
                    val m15 = 15 - rest
                    val m45 = 45 - rest
                    val nm = listOf(m15, m45, r9, r11).filter { it > 0 }.minOrNull()
                    if (nm != null) {
                        val nname = when (nm) {
                            m15 -> "перерва 15 хв"
                            m45 -> "перерва 45 хв"
                            r9 -> "скорочений добовий 9:00"
                            else -> "повний добовий 11:00"
                        }
                        opt.append("  ⏱ Наступна віха: ").append(nname)
                        opt.append(" — через ").append(hm(nm)).append("\n")
                    }
                    // dsUiFix84: явне «можна їхати далі» після повної 45-хв паузи
                    if (rest >= 45 && latest != null && latest.drivingMinutes < DAILY_LIMIT_MIN) {
                        opt.append("  ✓ Можна їхати далі — денне водіння залишилось ")
                        opt.append(hm(DAILY_LIMIT_MIN - latest.drivingMinutes)).append("\n")
                    }
                } else {
                    // dsUiFix86: підказка про коротку паузу, коли тривалість невідома
                    opt.append("• Тривалість паузи: НЕВИДОМА.\n")
                    opt.append("  Підказка: пауза 45 хв обнуляє рахунок 4:30; схема 15+30 теж зараховується.\n")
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


    /**
     * Банер порушень і попереджень (за зразком BAG/ITD-контролю):
     * червоний — перевищено ліміт 561/2006, жовтий — ліміт майже вичерпано.
     */
    private fun renderAlerts(st: Regulation.Status, stats: CardAnalytics.Stats?) {
        val dailies = CardStore.info?.dailyActivities ?: emptyList()
        val latestKey = if (dailies.isEmpty()) null else CardAnalytics.latestLocalDay(dailies)?.key
        data class A(val text: String, val red: Boolean)
        val alerts = ArrayList<A>()

        val cont = lastLive?.continuousMinutes
        if (cont != null) {
            if (cont > Regulation.CONTINUOUS_LIMIT) {
                alerts.add(A("ПОРУШЕННЯ, ст. 7: 4:30 безперервного водіння перевищено на " +
                    hm(cont - Regulation.CONTINUOUS_LIMIT) + " — негайна зупинка на перерву 45 хв", true))
            } else if (st.mode == Regulation.Mode.DRIVING && cont >= Regulation.CONTINUOUS_LIMIT - 15) {
                alerts.add(A("До кінця 4:30 водіння лишилось " + hm(Regulation.CONTINUOUS_LIMIT - cont) +
                    " — плануй зупинку на перерву 45 хв", false))
            }
        }

        st.dailyUsedMin?.let { du ->
            if (du > st.dailyLimitMin) {
                alerts.add(A("ПОРУШЕННЯ, ст. 6: денне водіння перевищено: " + hm(du) +
                    " з " + hm(st.dailyLimitMin), true))
            }
        }
        st.weeklyUsedMin?.let { wu ->
            if (wu > Regulation.WEEKLY) {
                alerts.add(A("ПОРУШЕННЯ, ст. 6: тижневе водіння перевищено 56:00 (" + hm(wu) + ")", true))
            }
        }
        st.twoWeekUsedMin?.let { tw ->
            if (tw > Regulation.TWO_WEEK) {
                alerts.add(A("ПОРУШЕННЯ, ст. 6: водіння за 2 тижні перевищено 90:00 (" + hm(tw) + ")", true))
            }
        }

        if (stats != null && latestKey != null && latestKey == todayKey()) {
            val onDuty = stats.shiftDutyElapsedMin
            if (onDuty != null) {
                if (onDuty > DUTY_LIMIT_REDUCED_MIN) {
                    alerts.add(A("ПОРУШЕННЯ, ст. 8: зміна триває " + hm(onDuty) +
                        " — максимум 15:00 зі скороченим відпочинком. Час на відпочинок!", true))
                } else if (onDuty > DUTY_LIMIT_MIN) {
                    alerts.add(A("Зміна триває " + hm(onDuty) + " з 13:00 — далі тільки з повним відпочинком 11:00", false))
                }
            }
        }

        if (alerts.isEmpty()) {
            // dsUiFix137: блок тривог не зникає, а показує спокійний зелений стан
            alertText.visibility = View.VISIBLE
            alertText.setBackgroundResource(R.drawable.bg_alert_green)
            alertText.text = "✓ Порушень LIVE немає"
        } else {
            alertText.visibility = View.VISIBLE
            val red = alerts.any { it.red }
            alertText.setBackgroundResource(if (red) R.drawable.bg_alert_red else R.drawable.bg_alert_amber)
            alertText.text = alerts.joinToString("\n") { it.text }
        }
    }

    /** Статус двох задач: поточний стан (LIVE) і дані картки (.ddd). */
    private fun renderTasksStatus() {
        val live = lastLive
        val speed = lastSpeedKmh
        val info = CardStore.info
        val dailies = info?.dailyActivities ?: emptyList()
        val latest = if (dailies.isEmpty()) null else CardAnalytics.latestLocalDay(dailies)
        val dataCurrent = latest != null && latest.key == todayKey()
        val latestDate = latest?.let { CardAnalytics.formatDayKey(it.key) } ?: "—"
        val t = StringBuilder()
        t.append("1. ПОТОЧНИЙ СТАН (LIVE-канал)\n")
        t.append(mark(speed != null, " підключення + швидкість F902"))
        // dsUiFix118: значення швидкості прямо в статусі задачі
        if (speed != null) t.append(String.format(" (%.0f км/год, оновлено %s)\n", speed, lastRefreshTime ?: "—"))
        else t.append("\n")
        t.append(mark(live?.continuousMinutes != null, " безперервне водіння F923"))
        // dsUiFix119: лічильник безперервного водіння поруч із прапорцем
        live?.continuousMinutes?.let { t.append(" — ${hm(it)}") }
        t.append("\n")
        t.append(if (live?.dailyMinutes != null) "✓ F99A/F99B/F925 — цей DTCO віддає денні/тижневі суми\n"
                  else "✗ F903/F925/F99A/F99B — частина DID не віддає (перевірено)\n")
        // dsUiFix138: маркер довідки в умовах
        t.append("ⓘ Умови: авто нерухоме, Bluetooth увімкнено. Кнопка «Оновити».\n\n")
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
        // dsUiFix100: остання вигрузка діагностики і у статусі задач
        uiPrefs().getString("last_upload", null)?.let {
            t.append("\nВигрузка діагностики: ").append(it)
        }
        t.append("\nЗбірка: ").append(com.mistral.tacho.BuildConfig.BUILD_TIME)
        tasksStatusText.text = t.toString()
    }

    private fun mark(ok: Boolean, label: String): String = if (ok) "✓$label" else "✗$label"

    /** Детальний розклад дня по сегментах (за зразком таблички активностей). */
    private fun buildDaySchedule(day: CardAnalytics.LocalDay): String {
        val names = arrayOf("ВІДПОЧИНОК", "ГОТОВНІСТЬ", "РОБОТА", "ВОДІННЯ")
        fun clock(min: Int): String = String.format("%02d:%02d", min / 60, min % 60)
        // dsUiFix135: короткі сегменти не малюються — попереджаємо одразу
        val sb = StringBuilder("РОЗКЛАД ДНЯ (місцевий час) • сегменти ≥5 хв\n")
        var start = 0
        var lines = 0
        for (m in 1..1440) {
            val changed = m == 1440 || day.timeline[m] != day.timeline[start]
            if (!changed) continue
            val code = day.timeline[start]
            val dur = m - start
            if (dur >= 5) {
                val name = if (code in 0..3) names[code] else "НЕМАЄ ДАНИХ"
                sb.append(clock(start)).append("–").append(clock(m))
                    .append("  ").append(name)
                    .append(" (").append(hm(dur)).append(")\n")
                lines++
                if (lines >= 30) {
                    sb.append("…").append("\n")
                    break
                }
            }
            start = m
        }
        // dsUiFix124: підсумок дня в кінці розкладу
        if (lines > 0) sb.append("Водіння: ").append(hm(day.drivingMinutes))
            .append(" • Відпочинок: ").append(hm(day.restMinutes)).append("\n")
        return if (lines == 0) "Розклад: немає сегментів активності" else sb.toString().trimEnd()
    }

    /** Видимий список останніх 7 днів: дата, водіння, відпочинок, пробіг. */
    private fun buildDaysList(info: CardParser.CardInfo): String {
        val dailies = info.dailyActivities
        if (dailies.isEmpty()) return "Записів активності не знайдено"
        // dsUiFix103: легенда ⚠ прямо в заголовку списку
        val sb = StringBuilder("ОСТАННІ ДНІ (З КАРТКИ) • ⚠ = понад 9:00\n")
        // dsUiFix102: ключ сьогоднішнього дня для позначки ◀
        val todayKey = todayKey()
        dailies.sortedByDescending { it.year * 10000 + it.month * 100 + it.day }
            .take(7)
            .forEach { d ->
                sb.append(
                    String.format(
                        "%02d.%02d.%04d: водіння %d:%02d, відпочинок %d:%02d%s\n",
                        d.day, d.month, d.year,
                        d.drivingMinutes / 60, d.drivingMinutes % 60,
                        d.restMinutes / 60, d.restMinutes % 60,
                        // dsUiFix101: ⚠ на днях із водінням понад 9:00 (десятка); dsUiFix102: ◀ сьогодні
                        (if (d.distanceKm > 0) ", пробіг ${d.distanceKm} км" else "") +
                            (if (d.drivingMinutes > 540) " ⚠" else "") +
                            (if (d.year * 10000 + d.month * 100 + d.day == todayKey) " ◀ сьогодні" else "")
                    )
                )
            }
        // dsUiFix93: підсумок за показані дні
        val shown = dailies.sortedByDescending { it.year * 10000 + it.month * 100 + it.day }.take(7)
        val dSum = shown.sumOf { it.drivingMinutes }
        val rSum = shown.sumOf { it.restMinutes }
        sb.append("Разом за ").append(shown.size).append(" дн.: водіння ").append(hm(dSum))
        sb.append(" • відпочинок ").append(hm(rSum))
        // dsUiFix142: сумарний пробіг показаних днів
        val kmSum = shown.sumOf { it.distanceKm }
        if (kmSum > 0) sb.append(" • пробіг ").append(String.format("%,d", kmSum).replace(',', ' ')).append(" км")
        sb.append("\n")
        return sb.toString().trimEnd()
    }

    /** Якщо дані картки не за сьогодні — позначаємо, на яку дату вони актуальні. */
    private fun referenceDateSuffix(info: CardParser.CardInfo): String {
        val last = CardAnalytics.latestLocalDay(info.dailyActivities) ?: return ""
        val now = java.util.Calendar.getInstance()
        val today = now.get(java.util.Calendar.YEAR) * 10000 +
            (now.get(java.util.Calendar.MONTH) + 1) * 100 +
            now.get(java.util.Calendar.DAY_OF_MONTH)
        return if (last.key == today) ""
        else " (дані станом на " + CardAnalytics.formatDayKey(last.key) + ")"
    }

    /** Тижнева аналітика та стан відпочинку — все з добових записів картки. */
    private fun renderWeekStats(info: CardParser.CardInfo) {
        try {
            val stats = CardAnalytics.analyze(info.dailyActivities)

            restNowText.text = restNowDescription(stats)
        } catch (e: Exception) {
            logLine("Помилка аналітики тижня: ${e.message}")
        }
    }

    /** Чи триває зараз добовий відпочинок і скільки лишилось до 9/11 год. */
    private fun restNowDescription(stats: CardAnalytics.Stats): String {
        val moving = (lastSpeedKmh ?: 0.0) > 0.5
        // dsUiFix120: явні маркери стану відпочинку
        if (moving) return "🚛 У русі — добовий відпочинок не почато"

        val elapsed = stats.restElapsedMin
        if (elapsed != null) {
            val to9 = REDUCED_REST_MIN - elapsed
            val to11 = FULL_REST_MIN - elapsed
            val sb = StringBuilder("⏳ Відпочинок триває " + hm(elapsed))
            // dsUiFix88: ✓ на виконаних віхах у блоці «відпочинок триває»
            if (to11 > 0) sb.append("\n• до повного 11:00 — " + hm(to11))
            else sb.append("\n• ✓ повний 11 год — виконано")
            if (to9 > 0) sb.append("\n• до скороченого 9:00 — " + hm(to9))
            else sb.append("\n• ✓ скорочений 9 год — виконано")
            return sb.toString()
        }

        stats.lastRestMin?.let {
            return "Відпочинок зараз не триває.\nОстанній завершений добовий відпочинок: " + hm(it)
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

        /** Максимальна довжина зміни (добовий цикл 24 год мінус повний відпочинок 11 год). */
        const val DUTY_LIMIT_MIN = 780

        /** Максимальна довжина зміни зі скороченим відпочинком 9 год (24 - 9). */
        const val DUTY_LIMIT_REDUCED_MIN = 900
    }
}
