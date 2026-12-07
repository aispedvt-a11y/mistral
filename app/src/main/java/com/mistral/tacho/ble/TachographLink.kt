package com.mistral.tacho.ble

import com.mistral.tacho.AppLog

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * BLE-канал до смарт-тахографа (VDO DTCO 4.x, Stoneridge 2.x) за протоколом
 * віддаленого завантаження. Використовує сервіс Download з парою
 * характеристик FIFO/credits та flow-control на основі кредитів.
 */
@SuppressLint("MissingPermission")
class TachographLink(context: Context) {

    /**
     * Два BLE-канали смарт-тахографа. Польовий перевірений порядок роботи:
     * спочатку LIVE-сесія через сервіс Diagnostics (TesterPresent + перевірка
     * нерухомості), потім закриття, пауза і свіже підключення через сервіс
     * Download для зчитування картки.
     */
    enum class Channel(
        val service: UUID,
        val fifo: UUID,
        val credits: UUID,
        val label: String
    ) {
        DIAGNOSTICS(
            UUID.fromString("fa213def-aef4-475c-bcea-0a8d69073efc"),
            UUID.fromString("e413960c-75ba-4ca9-8a67-99bc052a1b13"),
            UUID.fromString("e168d1a6-304f-42b4-ab96-4cd1d4efebd9"),
            "діагностика (LIVE)"
        ),
        DOWNLOAD(
            UUID.fromString("eef90782-55dd-4388-b80b-695aba7a69b5"),
            UUID.fromString("29d3a479-1592-47df-80a4-afa742d369bb"),
            UUID.fromString("db9c4128-bff3-41fe-a306-fb6f9a8aeb2d"),
            "завантаження"
        )
    }

    fun interface Logger {
        fun log(message: String)
    }

    var logger: Logger? = null

    @Volatile
    var channel: Channel = Channel.DOWNLOAD

    private val appContext: Context = context.applicationContext

    /**
     * Iдентифiкатор поточної сесiї з'єднання: зростає на 1 з кожним connect().
     * Екрани використовують його, щоб не закрити GATT, перехоплений iншим екраном.
     */
    private val sessionCounter = java.util.concurrent.atomic.AtomicLong(0L)
    val currentSessionId: Long get() = sessionCounter.get()
    private val adapter: BluetoothAdapter?
        get() = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var gatt: BluetoothGatt? = null
    private var fifoChar: BluetoothGattCharacteristic? = null
    private var creditsChar: BluetoothGattCharacteristic? = null

    /** Push-канал третього сервісу (виробничий, поза Додатком 11) — саме ним VDO Fleet отримує стан за 1 с. */
    private var liveDataChar: BluetoothGattCharacteristic? = null

    private var itsAssembler = com.mistral.tacho.tacho.Ddp.ItsAssembler()
    private var messageHandler: ((ByteArray) -> Unit)? = null

    private val creditLock = Object()
    private var serverCredits = 0
    private val creditWaiters = ConcurrentLinkedQueue<CancellableContinuation<Unit>>()

    /** Вікно кредитів для тахографа: скільки пакетів дозволяємо надіслати вперед (Додаток 11). */
    private val receiveWindowLock = Object()
    private var receiveWindow = 0
    /** Серіалізує фонові поповнення кредитів із циклом ACK: НЕ дозволяємо writeCredit(need)
     *  летіти одночасно з sendApp(ACK) — на DTCO-KN така гонка обриває передачу TREP 06. */
    private val creditTopUpMutex = kotlinx.coroutines.sync.Mutex()

    // Proven working scheme (reference project tachoextract): initial receive window 32,
    // top-up back to 32 whenever the estimate drops to 8 or below. The VU needs a healthy
    // transmit window to answer RequestUpload and to stream the card download; keeping it
    // at 1 (previous scheme) starves the VU and stalls step 3/6.
    private val creditWindow = 127
    private val creditLowWater = 8

    private val pendingRx = AtomicReference<CancellableContinuation<ByteArray>?>(null)
    private val writeQueue = ConcurrentLinkedQueue<CancellableContinuation<Unit>>()
    private val writeMutex = Mutex()
    private val initStarted = AtomicReference<Boolean>(false)

    /** Час останньої відповіді тахографа — для P3-паузи перед наступним надсиланням. */
    @Volatile
    private var lastVuResponseAt = 0L
    private val scanCallbackRef = AtomicReference<ScanCallback?>(null)
    private val connectContinuation = AtomicReference<CancellableContinuation<BluetoothGatt>?>(null)
    private val descriptorContinuation = AtomicReference<CancellableContinuation<Unit>?>(null)
    /** Буфер "ранніх" відповідей VU: прийнято до виставлення pendingRx — не губимо. */
    private val rxBuffer = ArrayDeque<ByteArray>()

    private fun pollBufferedMessage(): ByteArray? = synchronized(rxBuffer) { rxBuffer.removeFirstOrNull() }

    @Volatile
    private var connectedDevice: BluetoothDevice? = null

    @Volatile
    private var peerClosed = false

    val isConnected: Boolean get() = gatt != null && connectedDevice != null
    val connectedName: String? get() = connectedDevice?.name ?: connectedDevice?.address

    private fun log(message: String) {
        AppLog.log(message)
        logger?.log(message)
    }

    fun startScan(onFound: (BluetoothDevice) -> Unit, onDone: () -> Unit) {
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            log("BLE-сканер недоступний (Bluetooth вимкнено?)")
            onDone()
            return
        }
        log("Сканування запущено (${SCAN_DURATION_MS / 1000} с)…")
        val callback = object : ScanCallback() {
            private val seen = HashSet<String>()

            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device ?: return
                val key = device.address ?: return
                if (!seen.add(key)) return
                val name = device.name ?: "(без назви)"
                val uuids = result.scanRecord?.serviceUuids
                    ?.joinToString(",") { it.uuid.toString().take(8) } ?: ""
                log("Знайдено: $name [${device.address}] rssi=${result.rssi} svc=$uuids")
                onFound(device)
            }

            override fun onScanFailed(errorCode: Int) {
                log("Помилка сканування: код $errorCode")
                scanCallbackRef.getAndSet(null)
                onDone()
            }
        }
        scanCallbackRef.set(callback)
        scanner.startScan(callback)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (scanCallbackRef.compareAndSet(callback, null)) {
                stopScanQuietly(callback)
                onDone()
            }
        }, SCAN_DURATION_MS)
    }

    fun stopScan() {
        val callback = scanCallbackRef.getAndSet(null) ?: return
        stopScanQuietly(callback)
    }

    private fun stopScanQuietly(callback: ScanCallback) {
        try {
            adapter?.bluetoothLeScanner?.stopScan(callback)
            log("Сканування зупинено")
        } catch (e: Exception) {
            log("Не вдалося зупинити сканування: ${e.message}")
        }
    }

    suspend fun ensureBonded(device: BluetoothDevice) {
        if (device.bondState == BluetoothDevice.BOND_BONDED) {
            log("Пристрій уже зпарений з Android")
            return
        }
        log("Запускаю системний паринг — введіть код, показаний на екрані тахографа")
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: android.content.Intent) {
                val bondedDevice = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE) as? BluetoothDevice
                val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                if (bondedDevice?.address != device.address) return
                when (state) {
                    BluetoothDevice.BOND_BONDED -> {
                        log("Системний паринг успішний")
                        resumeBondWaiter()
                    }
                    BluetoothDevice.BOND_NONE -> {
                        log("Системний паринг не вдався")
                        resumeBondWaiter()
                    }
                }
            }
        }
        val filter = android.content.IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        appContext.registerReceiver(receiver, filter)
        try {
            if (!device.createBond()) {
                throw IllegalStateException("Система відхилила запит парингу")
            }
            withTimeoutOrNull(BOND_TIMEOUT_MS) {
                suspendCancellableCoroutine<Unit> { cont ->
                    bondContinuation.set(cont)
                    cont.invokeOnCancellation { bondContinuation.compareAndSet(cont, null) }
                }
            } ?: run {
                bondContinuation.getAndSet(null)
                // Race: BOND_BONDED міг прийти ДО реєстрації continuation — resume втрачається,
                // але паринг насправді успішний. Перевіряємо фінальний стан пристрою.
                if (device.bondState == BluetoothDevice.BOND_BONDED) {
                    log("Паринг завершився під час очікування — продовжуємо")
                } else {
                    throw IllegalStateException("Таймаут системного парингу")
                }
            }
            if (device.bondState != BluetoothDevice.BOND_BONDED) {
                throw IllegalStateException("Паринг не завершено — перевірте код на екрані тахографа")
            }
        } finally {
            try {
                appContext.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
        }
    }

    private val bondContinuation = AtomicReference<CancellableContinuation<Unit>?>(null)

    private fun resumeBondWaiter() {
        bondContinuation.getAndSet(null)?.let { c ->
            if (c.isActive) c.resume(Unit)
        }
    }

    suspend fun connect(device: BluetoothDevice, channel: Channel = Channel.DOWNLOAD) {
        stopScan()
        sessionCounter.incrementAndGet()
        // DTCO не видає нові кредити, якщо попереднє з'єднання не закрите і пауза замала
        // (спостереження з логів: успіх лише через ~20-60 с після попередньої сесії).
        if (gatt != null || connectedDevice != null) {
            log("Закриваю попереднє з'єднання; пауза перед новим (вимога тахографа)…")
            try {
                disconnectQuietly()
            } catch (_: Exception) {
            }
            kotlinx.coroutines.delay(RECONNECT_PAUSE_MS)
        }
        ensureBonded(device)
        this.channel = channel
        log("Підключення до ${device.name ?: device.address} (канал: ${channel.label})…")
        peerClosed = false
        initStarted.set(false)
        // Повне скидання стану попередньої сесії (handoff LIVE-Download).
        itsAssembler = com.mistral.tacho.tacho.Ddp.ItsAssembler()
        pendingRx.getAndSet(null)?.let { c -> if (c.isActive) c.cancel() }
        synchronized(creditLock) { serverCredits = 0 }
        while (true) {
            val w = creditWaiters.poll() ?: break
            if (w.isActive) w.cancel()
        }
        lastVuResponseAt = 0L
        var attempt = 0
        while (true) {
            try {
                val connected = suspendCancellableCoroutine { cont ->
                    val newGatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
                    if (newGatt == null) {
                        cont.resumeWithException(IllegalStateException("connectGatt відхилено"))
                        return@suspendCancellableCoroutine
                    }
                    connectContinuation.set(cont)
                    cont.invokeOnCancellation {
                        connectContinuation.compareAndSet(cont, null)
                        newGatt.disconnect()
                    }
                    gatt = newGatt
                    connectedDevice = device
                }
                gatt = connected
                break
            } catch (e: Exception) {
                // закриваємо півмережевий GATT, інакше його колбеки продовжать жити
                try {
                    gatt?.close()
                } catch (_: Exception) {
                }
                gatt = null
                connectedDevice = null
                // dsUiFix39: status=133 під час ініціалізації — повний скидання стану сесії,
                // пауза ~500 мс і до 2 автоматичних повторів (без повторного пошуку пристрою).
                if (e is GattInitLostException && attempt < 2) {
                    attempt++
                    peerClosed = false
                    initStarted.set(false)
                    itsAssembler = com.mistral.tacho.tacho.Ddp.ItsAssembler()
                    pendingRx.getAndSet(null)?.let { c -> if (c.isActive) c.cancel() }
                    synchronized(creditLock) { serverCredits = 0 }
                    log("GATT status=${e.gattStatus} під час ініціалізації — повторна спроба $attempt/2…")
                    kotlinx.coroutines.delay(2_000L)
                    continue
                }
                throw e
            }
        }
        log("Готово: канал ${channel.label} встановлено.")
    }

    // dsUiFix39: GATT status=133 під час ініціалізації (типово Xiaomi/Android 13) —
    // транзієнтна відмова стека; відрізняємо її від інших помилок, щоб зробити ретрай.
    private class GattInitLostException(val gattStatus: Int) :
        IllegalStateException("Відключено під час ініціалізації (GATT status=$gattStatus)")

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    log("GATT: підключено, пошук сервісів…")
                    g.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    log("GATT: відключено (status=$status)")
                    connectedDevice = null
                    peerClosed = true
                    failPending("З'єднання втрачено")
                    grantCreditWaiters(0, "З'єднання втрачено")
                    connectContinuation.getAndSet(null)?.let { c ->
                        if (c.isActive) {
                            c.resumeWithException(GattInitLostException(status))
                        }
                    }
                    try {
                        g.close()
                    } catch (_: Exception) {
                    }
                    if (gatt === g) gatt = null
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failConnect("Помилка виявлення сервісів: $status")
                return
            }
            val service = g.getService(channel.service)
            if (service == null) {
                dumpGatt(g)
                failConnect("Сервіс ${channel.label} не знайдено (${channel.service})")
                return
            }
            fifoChar = service.getCharacteristic(channel.fifo)
            creditsChar = service.getCharacteristic(channel.credits)
            if (fifoChar == null || creditsChar == null) {
                failConnect("Характеристики FIFO/credits не знайдено в сервісі ${channel.label}")
                return
            }
            log("Канал: сервіс ${channel.label}, FIFO+credits знайдено")
            g.requestMtu(MTU_REQUEST)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            log("MTU = $mtu (status=$status)")
            // Тахограф може сам ініціювати MTU-обмін — ініціалізуємо канал лише один раз.
            if (!initStarted.compareAndSet(false, true)) return
            scope.launch {
                try {
                    enableIndications(creditsChar!!)
                    enableIndications(fifoChar!!)
                    writeCredit(creditWindow)
                    synchronized(receiveWindowLock) { receiveWindow = creditWindow }
                    // ЗАЙВИЙ writeCredit(1) ПРИБРАНО: після нього VU мав 33 кредити при вікні 32,
                    // що зсувало flow-control і голодувало вікно передачі.
                    log("Flow-control \u0432\u0456\u0434\u043a\u0440\u0438\u0442\u043e (\u0432\u0456\u043a\u043d\u043e " + creditWindow + " \u043a\u0440\u0435\u0434\u0438\u0442\u0456\u0432)")
                    val fifo = fifoChar
                    log("GATT-запис: FIFO [" + propsOf(fifoChar) + "], Credits [" + propsOf(creditsChar) + "], writeType=" +
                        (if (fifo != null && fifo.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) "WRITE_NO_RESPONSE" else "WRITE_DEFAULT"))
                    // Push-канал живих даних потрібен ЛИШЕ на LIVE-каналі: на DOWNLOAD під час
                    // зчитування картки LIVE-PUSH створює зайвий трафік і збиває передачу TREP 06.
                    if (channel != Channel.DOWNLOAD) {
                        try {
                            subscribeLiveData(g)
                        } catch (e: Exception) {
                            log("LIVE-PUSH: підписка не вдалася (${e.message ?: e.javaClass.simpleName})")
                        }
                    }
                    connectContinuation.getAndSet(null)?.let { c ->
                        if (c.isActive) c.resume(g)
                    }
                } catch (e: Exception) {
                    failConnect("Помилка ініціалізації каналу: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            descriptorContinuation.getAndSet(null)?.let { c ->
                if (c.isActive) {
                    if (status == BluetoothGatt.GATT_SUCCESS) c.resume(Unit)
                    else c.resumeWithException(IllegalStateException("Не вдалося увімкнути індикації: $status"))
                }
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            writeQueue.poll()?.let { c ->
                if (c.isActive) {
                    if (status == BluetoothGatt.GATT_SUCCESS) c.resume(Unit)
                    else c.resumeWithException(IllegalStateException("Помилка запису: $status"))
                }
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val value = characteristic.value ?: return
            when {
                characteristic.uuid == channel.credits -> handleCredits(value)
                characteristic.uuid == channel.fifo -> handleFifo(value)
                characteristic.uuid == UUID_LIVE_DATA_CHAR -> log(
                    "◀ LIVE-PUSH ${value.size} Б: " + value.joinToString(" ") { String.format("%02X", it) }
                )
            }
        }
    }

    private fun dumpGatt(g: BluetoothGatt) {
        for (service in g.services) {
            log("Сервіс: ${service.uuid} (характеристик: ${service.characteristics.size})")
            for (c in service.characteristics) {
                val props = buildString {
                    if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) append("write ")
                    if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) append("writeNR ")
                    if (c.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) append("read ")
                    if (c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) append("notify ")
                    if (c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) append("indicate ")
                }.trim()
                log("  • ${c.uuid} [$props]")
                for (d in c.descriptors) {
                    log("      desc: ${d.uuid}")
                }
            }
        }
    }

    private fun failConnect(message: String) {
        connectContinuation.getAndSet(null)?.let { c ->
            if (c.isActive) c.resumeWithException(IllegalStateException(message))
        }
    }

    private suspend fun enableIndications(characteristic: BluetoothGattCharacteristic) {
        gatt?.setCharacteristicNotification(characteristic, true)
        val cccd = characteristic.getDescriptor(UUID_CCCD)
            ?: throw IllegalStateException("CCCD не знайдено для ${characteristic.uuid}")
        suspendCancellableCoroutine { cont ->
            descriptorContinuation.set(cont)
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            @Suppress("DEPRECATION")
            val ok = gatt?.writeDescriptor(cccd) ?: false
            if (!ok && cont.isActive) {
                descriptorContinuation.compareAndSet(cont, null)
                cont.resumeWithException(IllegalStateException("writeDescriptor(CCCD) відхилено"))
            }
        }
        log("Індикації увімкнено: ${characteristic.uuid}")
    }

    /**
     * Підписка на notify-характеристику третього сервісу (виробничий push живих даних).
     * Викликається після відкриття flow-control; помилка не фатальна для каналу Додатку 11.
     */
    private suspend fun subscribeLiveData(g: BluetoothGatt) {
        val service = g.getService(UUID_LIVE_DATA_SERVICE)
        if (service == null) {
            log("LIVE-PUSH: сервіс не знайдено")
            return
        }
        val ch = service.getCharacteristic(UUID_LIVE_DATA_CHAR)
        if (ch == null) {
            log("LIVE-PUSH: характеристику не знайдено")
            return
        }
        g.setCharacteristicNotification(ch, true)
        val cccd = ch.getDescriptor(UUID_CCCD)
            ?: throw IllegalStateException("CCCD відсутній для ${ch.uuid}")
        suspendCancellableCoroutine { cont ->
            descriptorContinuation.set(cont)
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            val ok = gatt?.writeDescriptor(cccd) ?: false
            if (!ok && cont.isActive) {
                descriptorContinuation.compareAndSet(cont, null)
                cont.resumeWithException(IllegalStateException("writeDescriptor(CCCD) відхилено"))
            }
        }
        liveDataChar = ch
        log("LIVE-PUSH: підписку увімкнено (${ch.uuid})")
    }

    /** credits notification: байт = кількість кредитів від тахографа; 0xFF = канал закрито. */
    private fun handleCredits(value: ByteArray) {
        if (value.isEmpty()) return
        val credit = value[0].toInt() and 0xFF
        if (credit == 0xFF) {
            peerClosed = true
            log("Тахограф закрив flow-control (0xFF)")
            failPending("Тахограф закрив flow-control")
            grantCreditWaiters(0, "Тахограф закрив flow-control")
            return
        }
        if (credit == 0) return
        log("◀ кредити від тахографа: $credit")
        grantCreditWaiters(credit, null)
    }

    private fun grantCreditWaiters(count: Int, errorMessage: String?) {
        synchronized(creditLock) {
            if (errorMessage != null) {
                serverCredits = 0
            } else {
                serverCredits += count
            }
        }
        if (errorMessage != null) {
            while (true) {
                val w = creditWaiters.poll() ?: break
                if (w.isActive) w.resumeWithException(IllegalStateException(errorMessage))
            }
            return
        }
        while (true) {
            synchronized(creditLock) {
                if (serverCredits <= 0) return
            }
            val w = creditWaiters.poll() ?: return
            synchronized(creditLock) { serverCredits -= 1 }
            if (w.isActive) w.resume(Unit)
        }
    }

    private suspend fun consumeServerCredit() {
        if (peerClosed) throw IllegalStateException("Тахограф закрив flow-control")
        synchronized(creditLock) {
            if (serverCredits > 0) {
                serverCredits -= 1
                return
            }
        }
        withTimeoutOrNull(CREDIT_TIMEOUT_MS) {
            suspendCancellableCoroutine<Unit> { cont ->
                creditWaiters.add(cont)
                cont.invokeOnCancellation { creditWaiters.remove(cont) }
            }
        } ?: run {
            creditWaiters.removeIf { c -> !c.isActive }
            throw IllegalStateException("Таймаут server-кредиту")
        }
    }

    /** FIFO notification: ITS packet -> assembler -> receiver; window estimate decremented,
     *  topped up to 32 between complete messages (proven tachoextract scheme). */
    private fun handleFifo(value: ByteArray) {
        lastVuResponseAt = System.currentTimeMillis()
        // Proven working scheme (reference project tachoextract): track our own receive
        // window estimate (credits granted minus packets received) and top it up back to
        // the target ONLY between complete ITS messages - never mid-message. Granting
        // multi-credit top-ups mid-message aborts DTCO-KN transfers; starving the window
        // stalls RequestUpload (VU has no credits left to answer).
        synchronized(receiveWindowLock) { if (receiveWindow > 0) receiveWindow -= 1 }
        log("\u25c0 FIFO ${value.size} \u0411: " + value.joinToString(" ") { String.format("%02X", it) }.take(120))
        val assembled = itsAssembler.push(value)
        when (assembled) {
            is com.mistral.tacho.tacho.Ddp.ItsAssembler.PushResult.Pending -> {}
            is com.mistral.tacho.tacho.Ddp.ItsAssembler.PushResult.Invalid -> {
                log("ITS: \u043d\u0435\u043a\u043e\u0440\u0435\u043a\u0442\u043d\u0438\u0439 \u0444\u0440\u0430\u0433\u043c\u0435\u043d\u0442 (${assembled.reason})")
                maybeTopUpCredits()
            }
            is com.mistral.tacho.tacho.Ddp.ItsAssembler.PushResult.Complete -> {
                val message = assembled.message
                log("\u041f\u043e\u0432\u0456\u0434\u043e\u043c\u043b\u0435\u043d\u043d\u044f \u0437\u0456\u0431\u0440\u0430\u043d\u043e (${message.size} \u0411)")
                val cont = pendingRx.getAndSet(null)
                if (cont != null && cont.isActive) {
                    cont.resume(message)
                } else {
                    // Відповідь прийшла ДО того, як awaitMessage/pendingRx виставлено
                    // (гонка sendApp(ACK) -> awaitMessage): НЕ губимо, кладемо в буфер.
                    synchronized(rxBuffer) {
                        if (rxBuffer.size >= 4) rxBuffer.removeFirst()  // страховка від переповнення
                        rxBuffer.addLast(message)
                    }
                    log("Ранню відповідь буферизовано (приймач ще не готовий) - ${message.size} \u0411")
                }
                maybeTopUpCredits()
            }
        }
    }

    /** Режим "синхронних" кредитів (активна передача TREP 06): handleFifo НЕ запускає
     *  фонове поповнення, demand накопичується і виконується CardReader-ом ПІСЛЯ відправки
     *  ACK — ACK завжди має пріоритет над writeCredit (інакше 2-секундний writeCredit
     *  затримує ACK за P2-таймер тахографа і він закриває передачу). */
    @Volatile
    var synchronousCreditTopUp = false

    private var pendingTopUpDemand = 0

    /**
     * Синхронне поповнення вікна кредитів — викликається з циклу передачі ПІСЛЯ sendApp(ACK).
     */
    suspend fun topUpCreditsNow() {
        val need: Int
        synchronized(receiveWindowLock) {
            need = if (pendingTopUpDemand > 0) pendingTopUpDemand
            else if (receiveWindow <= creditLowWater) creditWindow - receiveWindow
            else 0
            pendingTopUpDemand = 0
        }
        if (need <= 0) return
        try {
            creditTopUpMutex.withLock {
                writeCredit(need)
                synchronized(receiveWindowLock) { receiveWindow += need }
                log("\u25b6 \u043a\u0440\u0435\u0434\u0438\u0442\u0438 \u0442\u0430\u0445\u043e\u0433\u0440\u0430\u0444\u0443: $need (\u0432\u0456\u043a\u043d\u043e ${receiveWindow})")
            }
        } catch (e: Exception) {
            log("\u041f\u043e\u043c\u0438\u043b\u043a\u0430 \u043f\u043e\u043f\u043e\u0432\u043d\u0435\u043d\u043d\u044f \u0432\u0456\u043a\u043d\u0430 \u043a\u0440\u0435\u0434\u0438\u0442\u0456\u0432: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * \u041f\u043e\u043f\u043e\u0432\u043d\u0435\u043d\u043d\u044f \u0432\u0456\u043a\u043d\u0430 \u043a\u0440\u0435\u0434\u0438\u0442\u0456\u0432 \u0434\u043b\u044f \u0442\u0430\u0445\u043e\u0433\u0440\u0430\u0444\u0430:
     * \u043a\u043e\u043b\u0438 \u043e\u0446\u0456\u043d\u043a\u0430 \u043f\u0430\u0434\u0430\u0454 \u0434\u043e low-water (8) - \u0434\u043e\u043f\u043e\u0432\u043d\u044e\u0454\u043c\u043e \u0434\u043e \u0437\u0430\u043f\u043b\u0430\u043d\u043e\u0432\u0430\u043d\u043e\u0457 \u0432\u0435\u043b\u0438\u0447\u0438\u043d\u0438 (32).
     * \u0412\u0438\u043a\u043b\u0438\u043a\u0430\u0454\u0442\u044c\u0441\u044f \u043b\u0438\u0448\u0435 \u043d\u0430 \u043c\u0435\u0436\u0430\u0445 \u0437\u0430\u0432\u0435\u0440\u0448\u0435\u043d\u0438\u0445 ITS-\u043f\u043e\u0432\u0456\u0434\u043e\u043c\u043b\u0435\u043d\u044c.
     */
    private fun maybeTopUpCredits() {
        var need: Int
        synchronized(receiveWindowLock) {
            if (receiveWindow > creditLowWater) return
            need = creditWindow - receiveWindow
        }
        if (need <= 0) return
        if (synchronousCreditTopUp) {
            // Активна передача: ACK важливіший за кредити — накопичуємо demand,
            // виконає topUpCreditsNow() після найближчого sendApp(ACK).
            synchronized(receiveWindowLock) { pendingTopUpDemand = maxOf(pendingTopUpDemand, need) }
            return
        }
        scope.launch {
            try {
                creditTopUpMutex.withLock {
                    writeCredit(need)
                    synchronized(receiveWindowLock) { receiveWindow += need }
                    log("\u25b6 \u043a\u0440\u0435\u0434\u0438\u0442\u0438 \u0442\u0430\u0445\u043e\u0433\u0440\u0430\u0444\u0443: $need (\u0432\u0456\u043a\u043d\u043e ${receiveWindow})")
                }
            } catch (e: Exception) {
                log("\u041f\u043e\u043c\u0438\u043b\u043a\u0430 \u043f\u043e\u043f\u043e\u0432\u043d\u0435\u043d\u043d\u044f \u0432\u0456\u043a\u043d\u0430 \u043a\u0440\u0435\u0434\u0438\u0442\u0456\u0432: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /**
     * Надсилає DDP-команду та очікує відповідне DDP-повідомлення.
     * Повертає null за таймаутом.
     */
    suspend fun sendSimple(
        message: ByteArray,
        requestSid: Int,
        trep: Int? = null,
        timeoutMs: Long = REQUEST_TIMEOUT_MS,
        deadlineMs: Long = COMMAND_DEADLINE_MS
    ): com.mistral.tacho.tacho.Ddp.Classified? {
        messageHandler?.let { throw IllegalStateException("Паралельний DDP-запит не дозволено") }
        val deadline = System.currentTimeMillis() + deadlineMs
        // Надсилаємо команду у фоновому режимі одночасно з очікуванням відповіді:
        // індикація може прийти раніше, ніж завершиться GATT-запис.
        val sendResult = kotlinx.coroutines.CompletableDeferred<Unit>()
        val sendJob = scope.launch {
            try {
                sendApp(message)
                sendResult.complete(Unit)
            } catch (e: Exception) {
                sendResult.completeExceptionally(e)
            }
        }
        try {
            while (true) {
                if (System.currentTimeMillis() > deadline) throw IllegalStateException("COMMAND_DEADLINE_TIMEOUT")
                if (peerClosed) throw IllegalStateException("Тахограф закрив flow-control")
                val response = pollBufferedMessage() ?: withTimeoutOrNull(timeoutMs) {
                    suspendCancellableCoroutine<ByteArray> { cont ->
                        pendingRx.set(cont)
                        cont.invokeOnCancellation { pendingRx.compareAndSet(cont, null) }
                    }
                }
                if (sendResult.isCompleted && sendResult.getCompletionExceptionOrNull() != null) {
                    sendResult.await()
                }
                if (response == null) return null
                val classified = com.mistral.tacho.tacho.Ddp.classify(response, requestSid, trep)
                if (!classified.valid) throw IllegalStateException("DDP invalid: ${classified.reason}")
                // NRC 0x78 = responsePending: чекаємо далі, не повертаємо негатив (як в еталоні).
                if (classified.responsePending) continue
                if (!classified.matches) continue
                return classified
            }
        } finally {
            try {
                sendJob.join()
            } catch (_: Exception) {
            }
        }
    }

    /** Очікує будь-яке DDP-повідомлення (без прив'язки до SID). */
    suspend fun awaitMessage(timeoutMs: Long = CARD_IDLE_TIMEOUT_MS): ByteArray? {
        pollBufferedMessage()?.let { return it }
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<ByteArray> { cont ->
                pendingRx.set(cont)
                cont.invokeOnCancellation { pendingRx.compareAndSet(cont, null) }
            }
        }
    }

    /** Надсилає DDP-команду через FIFO поточного каналу. */
    suspend fun sendApp(ddpMessage: ByteArray) {
        sendFramed(ddpMessage, "DDP")
    }

    /**
     * Надсилає UDS-запит (RAW-байти, без DDP-контрольної суми) через FIFO
     * поточного каналу і очікує відповідний UDS-відповідний пакет.
     * Повертає null за таймаутом.
     */
    suspend fun sendUds(
        payload: ByteArray,
        timeoutMs: Long = UDS_TIMEOUT_MS,
        deadlineMs: Long = UDS_DEADLINE_MS
    ): ByteArray? {
        val deadline = System.currentTimeMillis() + deadlineMs
        val sendResult = kotlinx.coroutines.CompletableDeferred<Unit>()
        val sendJob = scope.launch {
            try {
                sendFramed(payload, "UDS")
                sendResult.complete(Unit)
            } catch (e: Exception) {
                sendResult.completeExceptionally(e)
            }
        }
        try {
            while (true) {
                if (System.currentTimeMillis() > deadline) throw IllegalStateException("UDS_DEADLINE_TIMEOUT")
                if (peerClosed) throw IllegalStateException("Тахограф закрив flow-control")
                val buffered = pollBufferedMessage()
                if (buffered != null && com.mistral.tacho.tacho.Uds.matchesResponse(buffered, payload)) return buffered
                val response = withTimeoutOrNull(timeoutMs) {
                    suspendCancellableCoroutine<ByteArray> { cont ->
                        pendingRx.set(cont)
                        cont.invokeOnCancellation { pendingRx.compareAndSet(cont, null) }
                    }
                }
                if (sendResult.isCompleted && sendResult.getCompletionExceptionOrNull() != null) {
                    sendResult.await()
                }
                if (response == null) {
                    // Запит міг не піти взагалі (немає server-кредиту) — покажемо
                    // справжню причину замість оманливого "не відповів".
                    if (sendResult.isCompleted && sendResult.getCompletionExceptionOrNull() != null) {
                        sendResult.await()
                    }
                    return null
                }
                if (com.mistral.tacho.tacho.Uds.matchesResponse(response, payload)) return response
                // Неочікуваний пакет — продовжуємо чекати потрібний.
            }
        } finally {
            try {
                sendJob.join()
            } catch (_: Exception) {
            }
        }
    }

    /** P3-пауза: після останньої відповіді тахографа чекаємо перш ніж слати далі. */
    private suspend fun waitP3Guard() {
        val remaining = P3_GUARD_MS - (System.currentTimeMillis() - lastVuResponseAt)
        if (remaining > 0) kotlinx.coroutines.delay(remaining)
    }

    /** Миттєве відхилення запису стеком Android («зайнято») — можна повторити. */
    private class WriteBusyException : IllegalStateException("writeCharacteristic відхилено")

    /** Чекає кредит, потім пише [0x01,0x01, payload] у FIFO. */
    private suspend fun sendFramed(payload: ByteArray, label: String) {
        if (peerClosed) throw IllegalStateException("Тахограф закрив flow-control")
        // Чекаємо завершення будь-якого фонового поповнення кредитів, щоб writeCredit
        // і наш запит/ACK пішли послідовно (порядок еталонної реалізації).
        creditTopUpMutex.withLock { }
        waitP3Guard()
        consumeServerCredit()
        val frame = ByteArray(payload.size + 2)
        frame[0] = 1
        frame[1] = 1
        System.arraycopy(payload, 0, frame, 2, payload.size)
        log("▶ TX $label ${payload.size} Б: " + payload.joinToString(" ") { String.format("%02X", it) })
        writeTo(fifoChar, frame)
    }

    /**
     * Коректне закриття flow-control: кредит 0xFF тахографу, потім від'єднання.
     * Обов'язковий крок перед повторним підключенням (handoff LIVE-Download).
     */
    suspend fun closeFlowControl() {
        try {
            writeTo(creditsChar, byteArrayOf(0xFF.toByte()))
        } catch (e: Exception) {
            log("Не вдалося надіслати 0xFF: ${e.message}")
        }
        disconnectQuietly()
    }

    fun disconnectQuietly() {
        try {
            gatt?.disconnect()
        } catch (_: Exception) {
        }
        try {
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
        connectedDevice = null
        peerClosed = false
        synchronized(receiveWindowLock) { receiveWindow = 0 }
        failPending("Відключено")
        grantCreditWaiters(0, "Відключено")
    }

    private fun propsOf(c: BluetoothGattCharacteristic?): String {
        if (c == null) return "характеристика відсутня"
        val p = StringBuilder()
        if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) p.append("write ")
        if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) p.append("writeNoResponse ")
        if (c.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) p.append("read ")
        if (c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) p.append("notify ")
        if (c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) p.append("indicate ")
        return p.toString().trim()
    }

    /** Кредит для тахографа пишеться строго у характеристику Credits. */
    private suspend fun writeCredit(count: Int) {
        writeTo(creditsChar, byteArrayOf(count.toByte()))
    }

    /**
     * Запис у GATT-характеристику за схемою еталонного tachoextract:
     * WRITE_TYPE_NO_RESPONSE, якщо властивість є (інакше VU може проігнорувати
     * значення credits), повтор при миттєвому відхиленні («зайнято») і пауза
     * після кожного запису, щоб FIFO-запис і запис кредитів не пішли підряд.
     */
    private suspend fun writeTo(target: BluetoothGattCharacteristic?, chunk: ByteArray) {
        val g = gatt ?: throw IllegalStateException("Немає з'єднання")
        val c = target ?: throw IllegalStateException("характеристика не знайдена")
        writeMutex.withLock {
            @Suppress("DEPRECATION")
            val writeType = if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            else
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            var attempt = 0
            while (true) {
                attempt++
                var rejected = false
                if (writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) {
                    @Suppress("DEPRECATION")
                    c.value = chunk
                    @Suppress("DEPRECATION")
                    c.writeType = writeType
                    @Suppress("DEPRECATION")
                    if (!g.writeCharacteristic(c)) {
                        rejected = true
                    } else {
                        // Чекаємо підтвердження стеку (onCharacteristicWrite), але недовго:
                        // таймаут не вважаємо помилкою, GATT-статус ≠ SUCCESS — повторюємо.
                        val confirmed: Boolean? = try {
                            kotlinx.coroutines.withTimeoutOrNull(WRITE_CALLBACK_WAIT_MS) {
                                suspendCancellableCoroutine { cont ->
                                    writeQueue.add(cont)
                                    cont.invokeOnCancellation { writeQueue.remove(cont) }
                                }
                                true
                            }
                        } catch (e: IllegalStateException) {
                            false
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        }
                        if (confirmed == false) rejected = true
                    }
                } else {
                    try {
                        suspendCancellableCoroutine { cont ->
                            writeQueue.add(cont)
                            cont.invokeOnCancellation { writeQueue.remove(cont) }
                            @Suppress("DEPRECATION")
                            c.value = chunk
                            @Suppress("DEPRECATION")
                            c.writeType = writeType
                            @Suppress("DEPRECATION")
                            val ok = g.writeCharacteristic(c)
                            if (!ok && cont.isActive) {
                                writeQueue.remove(cont)
                                cont.resumeWithException(WriteBusyException())
                            }
                        }
                    } catch (e: WriteBusyException) {
                        rejected = true
                    }
                }
                if (!rejected) break
                if (attempt >= WRITE_ATTEMPTS) throw IllegalStateException("writeCharacteristic відхилено після $attempt спроб")
                kotlinx.coroutines.delay(WRITE_RETRY_DELAY_MS)
            }
            kotlinx.coroutines.delay(WRITE_PACING_MS)
        }
    }

    private fun failPending(message: String) {
        pendingRx.getAndSet(null)?.let { c ->
            if (c.isActive) c.resumeWithException(IllegalStateException(message))
        }
        while (true) {
            val c = writeQueue.poll() ?: break
            if (c.isActive) c.resumeWithException(IllegalStateException(message))
        }
        messageHandler = null
    }

    fun disconnect() {
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
        connectedDevice = null
        peerClosed = false
        failPending("Відключено")
        grantCreditWaiters(0, "Відключено")
        log("Відключено користувачем")
    }

    companion object {
        @Volatile
        private var sharedInstance: TachographLink? = null

        /**
         * Спiльний екземпляр на весь застосунок: головний екран i вкладка "Стан водiя"
         * працюють з одним GATT-з'єднанням. Два паралельнi з'єднання DTCO не tolerated.
         */
        fun getInstance(context: Context): TachographLink =
            sharedInstance ?: synchronized(this) {
                sharedInstance ?: TachographLink(context).also { sharedInstance = it }
            }

        val UUID_DOWNLOAD_SERVICE: UUID = UUID.fromString("eef90782-55dd-4388-b80b-695aba7a69b5")
        val UUID_FIFO: UUID = UUID.fromString("29d3a479-1592-47df-80a4-afa742d369bb")
        val UUID_CREDITS: UUID = UUID.fromString("db9c4128-bff3-41fe-a306-fb6f9a8aeb2d")

        /** Третій сервіс з логів DTCO-KN 7631K — ймовірний push-канал живих даних (як у VDO Fleet). */
        val UUID_LIVE_DATA_SERVICE: UUID = UUID.fromString("36ab9731-5701-489a-943a-5e16a9dd3183")
        val UUID_LIVE_DATA_CHAR: UUID = UUID.fromString("c9446e2e-527f-48eb-bbd4-f3c5e79ee716")
        private val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val SCAN_DURATION_MS = 12_000L
        private const val BOND_TIMEOUT_MS = 60_000L
        private const val MTU_REQUEST = 517
        private const val REQUEST_TIMEOUT_MS = 7_000L
        private const val COMMAND_DEADLINE_MS = 90_000L
        private const val CREDIT_TIMEOUT_MS = 7_000L
        private const val CARD_IDLE_TIMEOUT_MS = 60_000L
        private const val FIRST_PACKET_TIMEOUT_MS = 90_000L
        private const val UDS_TIMEOUT_MS = 4_000L
        private const val UDS_DEADLINE_MS = 30_000L
        private const val P3_GUARD_MS = 100L
        private const val WRITE_ATTEMPTS = 12
        private const val WRITE_RETRY_DELAY_MS = 50L
        private const val WRITE_PACING_MS = 60L

        /** Максимальне очікування onCharacteristicWrite для WRITE_NO_RESPONSE. */
        private const val WRITE_CALLBACK_WAIT_MS = 1_000L

        /** Пауза перед новим GATT-з'єднанням, якщо попереднє ще було відкрите. */
        const val RECONNECT_PAUSE_MS = 15_000L
    }
}
