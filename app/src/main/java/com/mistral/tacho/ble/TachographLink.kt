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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@SuppressLint("MissingPermission")
class TachographLink(context: Context) {

    fun interface Logger {
        fun log(message: String)
    }

    var logger: Logger? = null

    private val appContext: Context = context.applicationContext
    private val adapter: BluetoothAdapter?
        get() = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null

    private val pendingRx = AtomicReference<CancellableContinuation<ByteArray>?>(null)
    private val rxBuffer = ByteArrayOutputStream()
    private val writeQueue = ConcurrentLinkedQueue<CancellableContinuation<Unit>>()
    private val scanCallbackRef = AtomicReference<ScanCallback?>(null)
    private val connectContinuation = AtomicReference<CancellableContinuation<BluetoothGatt>?>(null)
    private val descriptorContinuation = AtomicReference<CancellableContinuation<Unit>?>(null)

    @Volatile
    private var sessionKey: SecretKeySpec? = null

    @Volatile
    private var connectedDevice: BluetoothDevice? = null

    @Volatile
    private var currentMtu: Int = DEFAULT_MTU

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
        enableNotifications(connected)
        log("Готово: канал встановлено, можна проходити автентифікацію сесії.")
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
                    sessionKey = null
                    connectedDevice = null
                    failPending("З'єднання втрачено")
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
            dumpGatt(g)
            val pair = pickCharacteristics(g)
            if (pair == null) {
                failConnect("Канал обміну не знайдено: немає пари write/notify|indicate характеристик")
                return
            }
            writeChar = pair.first
            notifyChar = pair.second
            log("Канал: сервіс ${pair.first.service.uuid}")
            g.requestMtu(MTU_REQUEST)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            log("MTU = $mtu (status=$status)")
            currentMtu = mtu
            connectContinuation.getAndSet(null)?.let { c ->
                if (c.isActive) c.resume(g)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            descriptorContinuation.getAndSet(null)?.let { c ->
                if (c.isActive) {
                    if (status == BluetoothGatt.GATT_SUCCESS) c.resume(Unit)
                    else c.resumeWithException(IllegalStateException("Не вдалося увімкнути нотифікації: $status"))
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
            if (characteristic.uuid != notifyChar?.uuid) return
            log("◀ RX ${value.size} Б: " + value.joinToString(" ") { String.format("%02X", it) }.take(120))
            rxBuffer.write(value)
            tryDeliverFrame()
        }
    }

    private fun failConnect(message: String) {
        connectContinuation.getAndSet(null)?.let { c ->
            if (c.isActive) c.resumeWithException(IllegalStateException(message))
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

    private fun pickCharacteristics(g: BluetoothGatt): Pair<BluetoothGattCharacteristic, BluetoothGattCharacteristic>? {
        val generic = setOf(
            UUID.fromString("00001800-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("00001801-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        )
        fun isTx(c: BluetoothGattCharacteristic) =
            c.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        fun isRx(c: BluetoothGattCharacteristic) =
            c.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0

        val customServices = g.services.filter { it.uuid !in generic }
        // 1) пара в одному кастомному сервісі
        for (service in customServices) {
            val w = service.characteristics.firstOrNull(::isTx)
            val n = service.characteristics.firstOrNull(::isRx)
            if (w != null && n != null) return w to n
        }
        // 2) пара через різні кастомні сервіси
        val w = customServices.flatMap { it.characteristics }.firstOrNull(::isTx)
        val n = customServices.flatMap { it.characteristics }.firstOrNull(::isRx)
        if (w != null && n != null) return w to n
        // 3) останній шанс — будь-які сервіси
        val wAny = g.services.flatMap { it.characteristics }.firstOrNull(::isTx)
        val nAny = g.services.flatMap { it.characteristics }.firstOrNull(::isRx)
        if (wAny != null && nAny != null) return wAny to nAny
        return null
    }

    private suspend fun enableNotifications(g: BluetoothGatt) {
        val n = notifyChar ?: throw IllegalStateException("notify-характеристика не знайдена")
        g.setCharacteristicNotification(n, true)
        val cccd = n.getDescriptor(UUID_CCCD) ?: throw IllegalStateException("CCCD не знайдено")
        val useIndication = n.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0 &&
            n.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
        suspendCancellableCoroutine { cont ->
            descriptorContinuation.set(cont)
            @Suppress("DEPRECATION")
            cccd.value = if (useIndication) {
                log("Канал: indications (CCCD=0002)")
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            } else {
                log("Канал: notifications (CCCD=0001)")
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            }
            @Suppress("DEPRECATION")
            val ok = g.writeDescriptor(cccd)
            if (!ok && cont.isActive) {
                descriptorContinuation.compareAndSet(cont, null)
                cont.resumeWithException(IllegalStateException("writeDescriptor(CCCD) відхилено"))
            }
        }
    }

    suspend fun sendReceive(frame: ByteArray, timeoutMs: Long = FRAME_TIMEOUT_MS): ByteArray {
        val key = sessionKey
        val payload = if (key != null) encrypt(key, frame) else frame
        log("▶ TX ${frame.size} Б: " + frame.joinToString(" ") { String.format("%02X", it) }.take(120))
        rxBuffer.reset()
        writeChunks(withLengthPrefix(payload))
        val response = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<ByteArray> { cont ->
                pendingRx.set(cont)
                cont.invokeOnCancellation { pendingRx.compareAndSet(cont, null) }
            }
        } ?: run {
            pendingRx.getAndSet(null)
            throw IllegalStateException("Таймаут відповіді тахографа")
        }
        return if (key != null) decrypt(key, response) else response
    }

    private fun withLengthPrefix(payload: ByteArray): ByteArray {
        val out = ByteArray(payload.size + 2)
        out[0] = ((payload.size ushr 8) and 0xFF).toByte()
        out[1] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 2, payload.size)
        return out
    }

    private suspend fun writeChunks(data: ByteArray) {
        val chunkSize = currentMtu - 3
        var offset = 0
        while (offset < data.size) {
            val len = minOf(chunkSize, data.size - offset)
            writeOne(data.copyOfRange(offset, offset + len))
            offset += len
        }
    }

    private suspend fun writeOne(chunk: ByteArray) {
        val g = gatt ?: throw IllegalStateException("Немає з'єднання")
        val c = writeChar ?: throw IllegalStateException("write-характеристика не знайдена")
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

    private fun tryDeliverFrame() {
        val buf = rxBuffer.toByteArray()
        if (buf.size < 2) return
        val expected = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
        if (expected == 0 || expected > MAX_FRAME) {
            log("Кадр некоректної довжини ($expected), буфер скинуто")
            rxBuffer.reset()
            return
        }
        if (buf.size < expected + 2) return
        val frame = buf.copyOfRange(2, expected + 2)
        rxBuffer.reset()
        if (buf.size > expected + 2) {
            rxBuffer.write(buf, expected + 2, buf.size - expected - 2)
        }
        val cont = pendingRx.getAndSet(null)
        if (cont != null && cont.isActive) {
            cont.resume(frame)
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
    }

    fun setPlainMode() {
        sessionKey = null
    }

    fun setSessionKey(key: ByteArray) {
        require(key.size == 16 || key.size == 24 || key.size == 32) { "Некоректний ключ сесії" }
        sessionKey = SecretKeySpec(key, "AES")
        log("Канал переведено в захищений режим (AES)")
    }

    private fun encrypt(key: SecretKeySpec, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        val iv = ByteArray(16)
        SecureRandom().nextBytes(iv)
        cipher.init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(iv))
        val ct = cipher.doFinal(plain)
        val out = ByteArray(16 + ct.size)
        System.arraycopy(iv, 0, out, 0, 16)
        System.arraycopy(ct, 0, out, 16, ct.size)
        return out
    }

    private fun decrypt(key: SecretKeySpec, data: ByteArray): ByteArray {
        if (data.size < 32) throw IllegalStateException("Занадто короткий зашифрований кадр")
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, key, IvParameterSpec(data.copyOfRange(0, 16)))
        return cipher.doFinal(data, 16, data.size - 16)
    }

    fun disconnect() {
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
        connectedDevice = null
        sessionKey = null
        failPending("Відключено")
        log("Відключено користувачем")
    }

    companion object {
        private val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val SCAN_DURATION_MS = 12_000L
        private const val BOND_TIMEOUT_MS = 60_000L
        private const val MTU_REQUEST = 517
        private const val DEFAULT_MTU = 23
        private const val FRAME_TIMEOUT_MS = 8_000L
        private const val MAX_FRAME = 0xFFFF
    }
}
