package com.mistral.tacho.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager

/**
 * Зчитування картки водія через USB-кардридер (CCID / ISO 7816).
 * Формує той самий .ddd-контейнер [FID:2][type:1][LEN:2][data], що й передача з тахографа,
 * тож далі працюють CardStore / CardParser без змін.
 */
object UsbCardReader {

    private val EF_LIST = intArrayOf(
        0x0002, 0x0501, 0x0502, 0x0503, 0x0504, 0x0505, 0x0506,
        0x0520, 0x0521, 0x0522, 0x0523,
        0xC100, 0xC101, 0xC102, 0xC103, 0xC104, 0xC105, 0xC106, 0xC107, 0xC108,
        0xC138, 0xC139
    )

    private const val CLS_SMART_CARD = 0x0B
    private const val TIMEOUT_MS = 5000
    private const val READ_CHUNK = 240

    /** Пошук CCID-пристрою серед підключених USB-пристроїв. */
    fun findReader(usbManager: UsbManager): UsbDevice? {
        for (dev in usbManager.deviceList.values) {
            for (i in 0 until dev.interfaceCount) {
                val itf = dev.getInterface(i)
                if (itf.interfaceClass == CLS_SMART_CARD) return dev
            }
            // Деякі дешеві рідери мають vendor-specific клас, але CCID-інтерфейс із bulk in+out.
            var hasIn = false
            var hasOut = false
            for (i in 0 until dev.interfaceCount) {
                val itf = dev.getInterface(i)
                for (e in 0 until itf.endpointCount) {
                    val ep = itf.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN) hasIn = true else hasOut = true
                    }
                }
            }
            if (hasIn && hasOut && dev.deviceClass != UsbConstants.USB_CLASS_HUB) return dev
        }
        return null
    }

    fun hasPermission(usbManager: UsbManager, dev: UsbDevice): Boolean = usbManager.hasPermission(dev)

    private class Session(val conn: UsbDeviceConnection, val itf: UsbInterface, val din: UsbEndpoint, val dout: UsbEndpoint) {
        var seq = 0
    }

    private fun txRx(s: Session, type: Int, payload: ByteArray, levelParam: Int = 0): ByteArray {
        val bwi = 0
        val cmd = ByteArray(10 + payload.size)
        cmd[0] = type.toByte()
        putInt32(cmd, 1, payload.size)
        cmd[5] = 0 // slot
        cmd[6] = (s.seq++ and 0xFF).toByte()
        cmd[7] = bwi.toByte()
        putInt16(cmd, 8, levelParam)
        payload.copyInto(cmd, 10)
        val n = s.conn.bulkTransfer(s.dout, cmd, cmd.size, TIMEOUT_MS)
        if (n < 0) throw IllegalStateException("USB-запис не вдався (таймаут?)")
        return readCcidResponse(s)
    }

    private fun readCcidResponse(s: Session): ByteArray {
        while (true) {
            val hdr = ByteArray(10)
            val n = s.conn.bulkTransfer(s.din, hdr, 10, TIMEOUT_MS)
            if (n < 10) throw IllegalStateException("USB-читання не вдалося (короткий заголовок)")
            val type = hdr[0].toInt() and 0xFF
            val len = getInt32(hdr, 1)
            val status = hdr[7].toInt() and 0xFF
            if (type == 0x80 || type == 0x81) { // DataBlock / DataBlock+chain
                val data = if (len > 0) {
                    val buf = ByteArray(len)
                    var off = 0
                    while (off < len) {
                        val m = s.conn.bulkTransfer(s.din, buf, off, len - off, TIMEOUT_MS)
                        if (m < 0) throw IllegalStateException("USB-читання даних перервалось")
                        off += m
                    }
                    buf
                } else ByteArray(0)
                val error = hdr[8].toInt() and 0xFF
                if (status and 0x40 != 0) throw IllegalStateException("CCID помилка слота 0x${error.toString(16)}")
                return data
            } else if (type == 0x82) { // TimeExtension — приймаємо
                continue
            } else if (type == 0x83) { // SlotStatus
                if (status and 0x40 != 0) throw IllegalStateException("Картка не в слоті або помилка CCID")
                continue
            } else {
                continue
            }
        }
    }

    private fun apdu(s: Session, apdu: ByteArray): ByteArray {
        var data = txRx(s, 0x6F, apdu)
        // SW у кінці
        if (data.size >= 2) {
            var sw1 = data[data.size - 2].toInt() and 0xFF
            val sw2 = data.last().toInt() and 0xFF
            if (sw1 == 0x6C) { // неправильний Le — повтор з вірним Le
                val retry = apdu.copyOf()
                retry[retry.size - 1] = sw2.toByte()
                data = txRx(s, 0x6F, retry)
                sw1 = if (data.size >= 2) data[data.size - 2].toInt() and 0xFF else 0
            }
            if (sw1 == 0x61) { // більше даних
                var out = data.copyOfRange(0, data.size - 2)
                var guard = 0
                while (sw1 == 0x61 && guard++ < 64) {
                    val more = txRx(s, 0x6F, byteArrayOf(0x00, 0xC0.toByte(), 0x00, 0x00, sw2.toByte()))
                    if (more.size < 2) break
                    out += more.copyOfRange(0, more.size - 2)
                    sw1 = more[more.size - 2].toInt() and 0xFF
                }
                return out
            }
            if (sw1 != 0x90 || sw2 != 0x00) throw CardSw(sw1 shl 8 or sw2)
        }
        return data
    }

    class CardSw(val sw: Int) : Exception("Карта відмовила: SW=0x${sw.toString(16)}")

    private fun putInt32(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte(); b[off + 1] = ((v shr 8) and 0xFF).toByte()
        b[off + 2] = ((v shr 16) and 0xFF).toByte(); b[off + 3] = ((v shr 24) and 0xFF).toByte()
    }

    private fun getInt32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun putInt16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte(); b[off + 1] = ((v shr 8) and 0xFF).toByte()
    }

    /**
     * Повне зчитування картки: SELECT MF, далі кожен EF — 5-байтний TLV-заголовок + тіло.
     * Повертає .ddd-контейнер (послідовність TLV-блоків).
     */
    fun readDriverCard(
        context: Context,
        device: UsbDevice,
        onProgress: (String) -> Unit
    ): ByteArray {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val conn = usbManager.openDevice(device)
            ?: throw IllegalStateException("Не вдалося відкрити USB-пристрій")
        var used: UsbInterface? = null
        var din: UsbEndpoint? = null
        var dout: UsbEndpoint? = null
        for (i in 0 until device.interfaceCount) {
            val itf = device.getInterface(i)
            var epIn: UsbEndpoint? = null
            var epOut: UsbEndpoint? = null
            for (e in 0 until itf.endpointCount) {
                val ep = itf.getEndpoint(e)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) epIn = ep else epOut = ep
            }
            if (epIn != null && epOut != null) { used = itf; din = epIn; dout = epOut; break }
        }
        val itf = used ?: throw IllegalStateException("Це не кардридер (немає CCID-інтерфейсу)")
        conn.claimInterface(itf, true)
        val s = Session(conn, itf, din!!, dout!!)
        try {
            // PowerOn (ATR)
            txRx(s, 0x62, byteArrayOf(0x01, 0x00, 0x00))
            onProgress("Картку знайдено, читаю…")

            apdu(s, byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, 0x3F, 0x00)) // SELECT MF

            val out = java.io.ByteArrayOutputStream()
            var totalKnown = 0
            var doneBytes = 0

            for (fid in EF_LIST) {
                val sel = byteArrayOf(0x00, 0xA4.toByte(), 0x02, 0x0C, 0x02, (fid shr 8).toByte(), (fid and 0xFF).toByte())
                try {
                    apdu(s, sel)
                } catch (e: CardSw) {
                    if (e.sw == 0x6A82) continue // файлу немає на цій картці
                    throw e
                }
                // TLV-заголовок 5 байтів
                val hdr = apdu(s, byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, 0x05))
                if (hdr.size < 5) continue
                val len = ((hdr[3].toInt() and 0xFF) shl 8) or (hdr[4].toInt() and 0xFF)
                if (len <= 0 || len > 65535) continue
                totalKnown += 5 + len
                out.write(hdr, 0, 5)
                var off = 5
                while (off < 5 + len) {
                    val chunk = minOf(READ_CHUNK, 5 + len - off)
                    val p1 = ((off shr 8) and 0x7F).toByte()
                    val data = apdu(s, byteArrayOf(0x00, 0xB0.toByte(), p1, (off and 0xFF).toByte(), chunk.toByte()))
                    out.write(data, 0, data.size)
                    off += data.size
                    doneBytes += data.size
                    onProgress("EF ${Integer.toHexString(fid)}: $doneBytes Б")
                }
            }
            val payload = out.toByteArray()
            onProgress("Прочитано ${payload.size} Б")
            return payload
        } finally {
            try { conn.releaseInterface(itf) } catch (_: Exception) {}
            try { conn.close() } catch (_: Exception) {}
        }
    }
}
