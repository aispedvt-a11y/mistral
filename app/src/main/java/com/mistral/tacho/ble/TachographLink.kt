package com.mistral.tacho.ble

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

    fun interface Logger {
        fun log(message: String)
    }

    var logger: Logger? = null

    private val appContext: Context = context.applicationContext
    private val adapter: BluetoothAdapter?
        get() = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var gatt: BluetoothGatt? = null
    private var fifoChar: BluetoothGattCharacteristic? = null
    private var creditsChar: BluetoothGattCharacteristic? = null

    private val itsAssembler = com.mistral.tacho.tacho.Ddp.ItsAssembler()
    private var messageHandler: ((ByteArray) -> Unit)? = null

    private val creditLock = Object()
    private var serverCredits = 0
    private val creditWaiters = ConcurrentLinkedQueue<CancellableContinuation<Unit>>()

    private val pendingRx = AtomicReference<CancellableContinuation<ByteArray>?>(null)
    private val rxBuffer = java.io.ByteArrayOutputStream()
    private val writeQueue = ConcurrentLinkedQueue<CancellableContinuation<Unit>>()
    private val writeMutex = Mutex()
    private val initStarted = AtomicReference<Boolean>(false)
    private val scanCallbackRef = AtomicReference<ScanCallback?>(null)
    private val connectContinuation = AtomicReference<CancellableContinuation<BluetoothGatt>?>(null)
    private val descriptorContinuation = AtomicReference<CancellableContinuation<Unit>?>(null)

    @Volatile
    private var connectedDevice: BluetoothDevice? = null

    @Volatile
    private var peerClosed = false

    val isConnected: Boolean get() = gatt != null && connectedDevice != null
    val connectedName: String? get() = connectedDevice?.name ?: connectedDevice?.address

    private fun log(message: String) {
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
                        bondState.set(Unit)
                    }
                    BluetoothDevice.BOND_NONE -> {
                        log("Системний паринг не вдався")
                        bondState.set(Unit)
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
                throw IllegalStateException("Таймаут системного парингу")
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

    private val bondState = AtomicReference<Unit?>(null)
    private val bondContinuation = AtomicReference<CancellableContinuation<Unit>?>(null)

    suspend fun connect(device: BluetoothDevice) {
        stopScan()
        ensureBonded(device)
        log("Підключення до ${device.name ?: device.address}…")
        peerClosed = false
        initStarted.set(false)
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
        } catch (e: Exception) {
            // закриваємо півмережевий GATT, інакше його колбеки продовжать жити
            try {
                gatt?.close()
            } catch (_: Exception) {
            }
            gatt = null
            connectedDevice = null
            throw e
        }
        log("Готово: канал встановлено, можна зчитувати картку.")
    }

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
                            c.resumeWithException(IllegalStateException("Відключено під час ініціалізації"))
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
            val download = g.getService(UUID_DOWNLOAD_SERVICE)
            if (download == null) {
                dumpGatt(g)
                failConnect("Сервіс завантаження DTCO не знайдено (це тахограф 2-го покоління?)")
                return
            }
            fifoChar = download.getCharacteristic(UUID_FIFO)
            creditsChar = download.getCharacteristic(UUID_CREDITS)
            if (fifoChar == null || creditsChar == null) {
                failConnect("Характеристики FIFO/credits не знайдено в сервісі завантаження")
                return
            }
            log("Канал: сервіс завантаження, FIFO+credits знайдено")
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
                    writeCredit(1)
                    log("Flow-control відкрито (початковий кредит 1)")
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
            when (characteristic.uuid) {
                UUID_CREDITS -> handleCredits(value)
                UUID_FIFO -> handleFifo(value)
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

    /** FIFO notification: пакет ITS → асемблер → одержувач повідомлення; віддаємо кредит назад. */
    private fun handleFifo(value: ByteArray) {
        scope.launch {
            try {
                writeCredit(1)
            } catch (_: Exception) {
            }
        }
        log("◀ FIFO ${value.size} Б: " + value.joinToString(" ") { String.format("%02X", it) }.take(120))
        val assembled = itsAssembler.push(value)
        when (assembled) {
            is com.mistral.tacho.tacho.Ddp.ItsAssembler.PushResult.Pending -> {}
            is com.mistral.tacho.tacho.Ddp.ItsAssembler.PushResult.Invalid -> {
                log("ITS: некоректний фрагмент (${assembled.reason})")
            }
            is com.mistral.tacho.tacho.Ddp.ItsAssembler.PushResult.Complete -> {
                val message = assembled.message
                log("DDP-повідомлення зібрано (${message.size} Б)")
                pendingRx.getAndSet(null)?.let { c ->
                    if (c.isActive) c.resume(message)
                }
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
                val response = withTimeoutOrNull(timeoutMs) {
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
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<ByteArray> { cont ->
                pendingRx.set(cont)
                cont.invokeOnCancellation { pendingRx.compareAndSet(cont, null) }
            }
        }
    }

    /** Записує повідомлення у FIFO: чекає кредит, потім [0x01,0x01,…DDP]. */
    suspend fun sendApp(ddpMessage: ByteArray) {
        if (peerClosed) throw IllegalStateException("Тахограф закрив flow-control")
        consumeServerCredit()
        val frame = ByteArray(ddpMessage.size + 2)
        frame[0] = 1
        frame[1] = 1
        System.arraycopy(ddpMessage, 0, frame, 2, ddpMessage.size)
        log("▶ TX DDP ${ddpMessage.size} Б: " + ddpMessage.joinToString(" ") { String.format("%02X", it) })
        writeTo(fifoChar, frame)
    }

    /** Кредит для тахографа пишеться строго у характеристику Credits. */
    private suspend fun writeCredit(count: Int) {
        writeTo(creditsChar, byteArrayOf(count.toByte()))
    }

    private suspend fun writeTo(target: BluetoothGattCharacteristic?, chunk: ByteArray) {
        val g = gatt ?: throw IllegalStateException("Немає з'єднання")
        val c = target ?: throw IllegalStateException("характеристика не знайдена")
        writeMutex.withLock {
            suspendCancellableCoroutine { cont ->
                writeQueue.add(cont)
                @Suppress("DEPRECATION")
                c.value = chunk
                @Suppress("DEPRECATION")
                val ok = g.writeCharacteristic(c)
                if (!ok && cont.isActive) {
                    writeQueue.remove(cont)
                    cont.resumeWithException(IllegalStateException("writeCharacteristic відхилено"))
                }
            }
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
        val UUID_DOWNLOAD_SERVICE: UUID = UUID.fromString("eef90782-55dd-4388-b80b-695aba7a69b5")
        val UUID_FIFO: UUID = UUID.fromString("29d3a479-1592-47df-80a4-afa742d369bb")
        val UUID_CREDITS: UUID = UUID.fromString("db9c4128-bff3-41fe-a306-fb6f9a8aeb2d")
        private val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val SCAN_DURATION_MS = 12_000L
        private const val BOND_TIMEOUT_MS = 60_000L
        private const val MTU_REQUEST = 517
        private const val REQUEST_TIMEOUT_MS = 7_000L
        private const val COMMAND_DEADLINE_MS = 90_000L
        private const val CREDIT_TIMEOUT_MS = 7_000L
        private const val CARD_IDLE_TIMEOUT_MS = 60_000L
        private const val FIRST_PACKET_TIMEOUT_MS = 90_000L
    }
}
