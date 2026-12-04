package com.mistral.tacho.tacho

/**
 * DDP (DTCO Download Protocol) поверх BLE-каналу тахографа.
 *
 * Кадр DDP: [адреса][0xF0][0xEE][довжина][дані][контрольна сума]
 * Контрольна сума — сума всіх попередніх байтів за модулем 256.
 * Запити: адреса 0x80 (або 0x81 для StartCommunication).
 * Відповіді приходять з адресою-парою 0xF0/0xEE у байтах 1–2.
 *
 * BLE-пакет (notification): [всього_пакетів][порядковий][дані]
 * Перший пакет має послідовність 1 і загальну кількість; наступні — 0 у полі "всього".
 */
object Ddp {

    fun checksum(bytes: ByteArray, from: Int = 0, to: Int = bytes.size): Int {
        var sum = 0
        for (i in from until to) sum = (sum + (bytes[i].toInt() and 0xFF)) and 0xFF
        return sum
    }

    private fun withChecksum(data: IntArray): ByteArray {
        val out = ByteArray(data.size + 1)
        var sum = 0
        for (i in data.indices) {
            out[i] = (data[i] and 0xFF).toByte()
            sum = (sum + data[i]) and 0xFF
        }
        out[data.size] = sum.toByte()
        return out
    }

    val START_COMMUNICATION: ByteArray = withChecksum(intArrayOf(0x81, 0xEE, 0xF0, 0x81))
    val START_DIAGNOSTIC_SESSION: ByteArray =
        withChecksum(intArrayOf(0x80, 0xEE, 0xF0, 0x02, 0x10, 0x81))
    val REQUEST_UPLOAD: ByteArray = withChecksum(
        intArrayOf(0x80, 0xEE, 0xF0, 0x0A, 0x35, 0x00, 0x00, 0x00, 0x00, 0x00, 0xFF, 0xFF, 0xFF, 0xFF)
    )
    val CARD_SLOT_1: ByteArray = withChecksum(intArrayOf(0x80, 0xEE, 0xF0, 0x03, 0x36, 0x06, 0x01))
    val TRANSFER_EXIT: ByteArray = withChecksum(intArrayOf(0x80, 0xEE, 0xF0, 0x01, 0x37))
    val STOP_COMMUNICATION: ByteArray = withChecksum(intArrayOf(0x80, 0xEE, 0xF0, 0x01, 0x82))

    fun buildAck(counter: Int): ByteArray {
        require(counter in 0..0xFFFF) { "ACK counter поза межами uint16" }
        return withChecksum(
            intArrayOf(0x80, 0xEE, 0xF0, 0x04, 0x83, 0x76, (counter ushr 8) and 0xFF, counter and 0xFF)
        )
    }

    private val POSITIVE_SID = mapOf(
        0x81 to 0xC1, 0x10 to 0x50, 0x35 to 0x75,
        0x36 to 0x76, 0x37 to 0x77, 0x82 to 0xC2
    )

    data class Parsed(val valid: Boolean, val reason: String?, val sid: Int?, val data: ByteArray)

    fun parse(message: ByteArray): Parsed {
        if (message.size < 6) return Parsed(false, "коротке повідомлення", null, ByteArray(0))
        val length = message[3].toInt() and 0xFF
        if (message.size != 4 + length + 1) return Parsed(false, "невідповідність довжини", null, ByteArray(0))
        if (checksum(message, 0, message.size - 1) != (message[message.size - 1].toInt() and 0xFF)) {
            return Parsed(false, "контрольна сума", null, ByteArray(0))
        }
        if ((message[1].toInt() and 0xFF) != 0xF0 || (message[2].toInt() and 0xFF) != 0xEE) {
            return Parsed(false, "адреса", null, ByteArray(0))
        }
        val data = message.copyOfRange(4, 4 + length)
        return Parsed(true, null, data[0].toInt() and 0xFF, data)
    }

    data class Classified(
        val valid: Boolean,
        val reason: String?,
        val matches: Boolean,
        val positive: Boolean,
        val negative: Boolean,
        val responsePending: Boolean,
        val nrc: Int?,
        val data: ByteArray
    )

    fun classify(message: ByteArray, requestSid: Int, trep: Int? = null): Classified {
        val parsed = parse(message)
        if (!parsed.valid) {
            return Classified(false, parsed.reason, false, false, false, false, null, ByteArray(0))
        }
        val negative = parsed.sid == 0x7F && parsed.data.getOrNull(1)?.toInt()?.and(0xFF) == requestSid
        val nrc = if (negative) parsed.data.getOrNull(2)?.toInt()?.and(0xFF) else null
        val responseTrep = if (parsed.sid == 0x76) parsed.data.getOrNull(1)?.toInt()?.and(0xFF) else null
        val positiveSid = POSITIVE_SID[requestSid] ?: ((requestSid + 0x40) and 0xFF)
        val positive = parsed.sid == positiveSid && (trep == null || responseTrep == trep)
        return Classified(
            valid = true,
            reason = null,
            matches = positive || negative,
            positive = positive,
            negative = negative,
            responsePending = negative && nrc == 0x78,
            nrc = nrc,
            data = parsed.data
        )
    }

    /** Збирає BLE-пакети в ціле DDP-повідомлення. */
    class ItsAssembler {
        private var expectedPackets = 0
        private var nextPacket = 1
        private val chunks = ArrayList<ByteArray>()

        sealed class PushResult {
            object Pending : PushResult()
            data class Invalid(val reason: String) : PushResult()
            data class Complete(val message: ByteArray) : PushResult()
        }

        @Synchronized
        fun push(packet: ByteArray): PushResult {
            if (packet.size < 2) return PushResult.Invalid("короткий пакет")
            val total = packet[0].toInt() and 0xFF
            val sequence = packet[1].toInt() and 0xFF
            if (sequence == 1) {
                if (total < 1) return PushResult.Invalid("некоректна загальна кількість")
                expectedPackets = total
                nextPacket = 2
                chunks.clear()
                chunks.add(packet.copyOfRange(2, packet.size))
            } else {
                if (total != 0 || expectedPackets < 2 || sequence != nextPacket) {
                    expectedPackets = 0
                    nextPacket = 1
                    chunks.clear()
                    return PushResult.Invalid("порушення порядку")
                }
                chunks.add(packet.copyOfRange(2, packet.size))
                nextPacket += 1
            }
            if (sequence < expectedPackets) return PushResult.Pending
            val out = ByteArray(chunks.sumOf { it.size })
            var off = 0
            for (c in chunks) {
                System.arraycopy(c, 0, out, off, c.size)
                off += c.size
            }
            expectedPackets = 0
            nextPacket = 1
            chunks.clear()
            return PushResult.Complete(out)
        }
    }

    /** Збирає відповідь TREP 06 (зчитування картки) ізmultipart-повідомлень. */
    class CardAssembler {
        private var multipart = false
        private var expectedCounter = 1
        private var submessages = 0
        private var total = 0
        private val chunks = ArrayList<ByteArray>()
        private var done = false

        sealed class PushResult {
            object Pending : PushResult()
            object Ignored : PushResult()
            data class Error(val reason: String) : PushResult()
            data class Continue(val submessages: Int, val total: Int, val nextAck: ByteArray) : PushResult()
            data class Complete(val submessages: Int, val total: Int, val payload: ByteArray) : PushResult()
        }

        /** Кількість підкадрів, зібраних у поточному ланцюзі (для діагностики таймаутів). */
        fun submessagesSoFar(): Int = submessages

        /**
         * Зріз вже зібраних байтів для аварійного збереження часткової передачі.
         * Повертає null, якщо жодного підкадра із даними ще не дійшло. */
        @Synchronized
        fun snapshot(): ByteArray? = if (total > 0) merge() else null

        @Synchronized
        fun push(message: ByteArray): PushResult {
            if (done) return PushResult.Error("передача вже завершена")
            val parsed = parse(message)
            if (!parsed.valid) return PushResult.Error("DDP: ${parsed.reason}")
            val data = parsed.data

            if (parsed.sid == 0x7F && (data.getOrNull(1)?.toInt()?.and(0xFF)) == 0x36) {
                val nrc = data.getOrNull(2)?.toInt()?.and(0xFF)
                return when (nrc) {
                    0x78 -> PushResult.Pending
                    // NRC 0x12: даних більше немає — якщо щось вже зчитано, вважаємо передачу завершеною.
                    0x12 -> {
                        if (total > 0) {
                            done = true
                            PushResult.Complete(submessages, total, merge())
                        } else {
                            PushResult.Error("NRC 0x12 — тахограф не має даних для передачі")
                        }
                    }
                    0x22 -> PushResult.Error("NRC 0x22 — умови не виконано: перевірте, що картка вставлена у слот 1, а тахограф не зайнятий")
                    else -> PushResult.Error("NRC 0x" + (nrc ?: 0).toString(16))
                }
            }
            if (parsed.sid != 0x76 || (data.getOrNull(1)?.toInt()?.and(0xFF)) != 0x06) {
                return PushResult.Ignored
            }

            val dataLength = message[3].toInt() and 0xFF
            if (!multipart && dataLength < 0xFF) {
                val payload = data.copyOfRange(2, data.size)
                chunks.add(payload)
                total += payload.size
                submessages = 1
                done = true
                return PushResult.Complete(submessages, total, merge())
            }
            if (data.size < 4) return PushResult.Error("немає лічильника multipart")

            multipart = true
            val counter = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
            if (counter != expectedCounter) {
                // Дубль підкадра (ретрансляція VU): підтверджуємо ще раз без додавання даних.
                if (expectedCounter > 1 && counter == expectedCounter - 1) {
                    return PushResult.Continue(submessages, total, buildAck(expectedCounter))
                }
                return PushResult.Error("лічильник: очікувалось $expectedCounter, отримано $counter")
            }
            val payload = data.copyOfRange(4, data.size)
            chunks.add(payload)
            total += payload.size
            submessages += 1

            if (dataLength < 0xFF) {
                done = true
                return PushResult.Complete(submessages, total, merge())
            }
            if (counter == 0xFFFF) return PushResult.Error("переповнення лічильника")

            expectedCounter = counter + 1
            return PushResult.Continue(submessages, total, buildAck(expectedCounter))
        }

        private fun merge(): ByteArray {
            val out = ByteArray(total)
            var off = 0
            for (c in chunks) {
                System.arraycopy(c, 0, out, off, c.size)
                off += c.size
            }
            return out
        }
    }

    /** Перевіряє TLV-структуру даних картки: записи [заголовок 5Б][дані]. */
    fun validateTlv(payload: ByteArray): TlvResult {
        var offset = 0
        var count = 0
        while (offset < payload.size) {
            if (payload.size - offset < 5) return TlvResult(false, count, "обірваний заголовок")
            val length = ((payload[offset + 3].toInt() and 0xFF) shl 8) or (payload[offset + 4].toInt() and 0xFF)
            if (length == 0xFFFF) return TlvResult(false, count, "зарезервована довжина FFFF")
            if (offset + 5 + length > payload.size) return TlvResult(false, count, "обірване значення")
            count += 1
            offset += 5 + length
            if (count > 5000) return TlvResult(false, count, "забагато об'єктів")
        }
        return TlvResult(offset == payload.size, count, if (offset == payload.size) null else "довжина")
    }

    data class TlvResult(val valid: Boolean, val count: Int, val reason: String?)

    /**
     * Толерантна валідація: приймає і стандартний DDP TLV ([FID:2][type:1][LEN:2], 5 Б),
     * і застарілий формат [FID:2][LEN:2] (4 Б). Дані валідні, якщо ХОЧА БИ один
     * формат читається чисто до кінця потоку. Повертає результат того формату,
     * який пройшов (пріоритет — 5-байтний стандарт Додатку 11).
     */
    fun validateTlvLenient(payload: ByteArray): TlvResult {
        val five = validateTlv(payload)
        if (five.valid) return five
        val four = validateTlv4(payload)
        if (four.valid) return four
        return five
    }

    /** Варіант validateTlv для 4-байтного заголовка [FID:2][LEN:2]. */
    fun validateTlv4(payload: ByteArray): TlvResult {
        var offset = 0
        var count = 0
        while (offset < payload.size) {
            if (payload.size - offset < 4) return TlvResult(false, count, "обірваний заголовок")
            val length = ((payload[offset + 2].toInt() and 0xFF) shl 8) or (payload[offset + 3].toInt() and 0xFF)
            if (length == 0xFFFF) return TlvResult(false, count, "зарезервована довжина FFFF")
            if (offset + 4 + length > payload.size) return TlvResult(false, count, "обірване значення")
            count += 1
            offset += 4 + length
            if (count > 5000) return TlvResult(false, count, "забагато об'єктів")
        }
        return TlvResult(offset == payload.size, count, if (offset == payload.size) null else "довжина")
    }
}
