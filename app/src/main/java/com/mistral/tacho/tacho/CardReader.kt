package com.mistral.tacho.tacho

import com.mistral.tacho.ble.TachographLink
import kotlinx.coroutines.delay

/**
 * Завантаження даних картки водія (слот 1) з тахографа через DDP-сесію:
 * StartCommunication → StartDiagnosticSession → RequestUpload →
 * Transfer (TREP 06, з ACK) → TransferExit → StopCommunication.
 */
class CardReader(private val link: TachographLink) {

    companion object {
        private const val FIRST_PACKET_TIMEOUT_MS = 90_000L

    /**
     * Очікування наступного підкадра під час передачі. DTCO під час читання картки
     * паузами анімує дисплей і готує наступний блок — пауза може перевищувати хвилину,
     * тому між підкадрами чекаємо довше + ретранслюємо останній ACK за DDP_027.
     */
    private const val SUBMESSAGE_IDLE_TIMEOUT_MS = 45_000L

        /** P2 max за регламентом (Додаток 7): стільки VU має відповісти на запит. */
        private const val P2_TIMEOUT_MS = 5_000L

        /**
         * RequestUpload на DTCO-KN 7631K відповідає значно пізніше P2: запит приймається
         * (анімація на дисплеї, кредит повертається), але відповідь йде пізніше 5 с.
         * Робочий зразок (tachoextract) чекає 30 с і НЕ перепрошує запит — повторні
         * RequestUpload обривають підготовку передачѓ на боці VU («аварія трансмісії 12»).
         */
        private const val UPLOAD_RESPONSE_TIMEOUT_MS = 30_000L

        /** Пауза після StartCommunication: тахограф може бути зайнятий підготовкою завантаження. */
        private const val SESSION_SETTLE_MS = 1_000L

        /** P3 min: мінімальна пауза між повторними передачами (DDP_027). */
        private const val RETRY_GAP_MS = 300L

        /** Щонайбільше 3 передачі одного запиту (DDP_027). */
        private const val MAX_TRANSMISSIONS = 3
    }

    data class CardTransfer(val payload: ByteArray, val submessages: Int, val tlvObjects: Int)

    suspend fun downloadDriverCard(
        onProgress: (String) -> Unit = {},
        onFile: (cumulativePayload: ByteArray, fileNo: Int) -> Unit = { _, _ -> }
    ): CardTransfer {
        // Під час активної передачі TREP 06 кредити поповнюємо СИНХРОННО після кожного ACK:
        // фоновий writeCredit (до 2 с на завантаженому лінку) затримував ACK за P2-таймер (5 с),
        // і тахограф закривав передачу (обрив на блоці 00 ED, ~59 КБ).
        link.synchronousCreditTopUp = true
        try {
            return downloadDriverCardInner(onProgress, onFile)
        } finally {
            link.synchronousCreditTopUp = false
        }
    }

    private suspend fun downloadDriverCardInner(
        onProgress: (String) -> Unit,
        onFile: (cumulativePayload: ByteArray, fileNo: Int) -> Unit
    ): CardTransfer {
        onProgress("Крок 1/6: StartCommunication…")
        val start = requirePositive("StartCommunication", link.sendSimple(Ddp.START_COMMUNICATION, 0x81), 0x81)
        val startParams = start.data
        if (!(startParams.size >= 3 &&
                (startParams[0].toInt() and 0xFF) == 0xC1 &&
                (startParams[1].toInt() and 0xFF) == 0xEA &&
                (startParams[2].toInt() and 0xFF) == 0x8F)
        ) {
            throw IllegalStateException("StartCommunication: параметри не C1 EA 8F")
        }

        // Після позитивної відповіді на StartCommunication тахограф може бути зайнятий підготовкою
        // завантаження («анімація» на дисплеї) і тимчасово ігнорувати запити. Даємо йому час.
        delay(SESSION_SETTLE_MS)

        // Регламент (Додаток 7, DDP_027): якщо відповіді немає протягом P2 max, IDE повторює
        // той самий запит — щонайбільше 3 передачі загалом, з паузою ≥ P3 min між ними.
        onProgress("Крок 2/6: діагностична сесія…")
        val session = try {
            requirePositive(
                "StartDiagnosticSession",
                sendWithRetries("StartDiagnosticSession", Ddp.START_DIAGNOSTIC_SESSION, 0x10, onProgress),
                0x10
            )
        } catch (e: IllegalStateException) {
            // Діагностична проба: якщо VU відповість хоча б NRC — він живий, і код підкаже причину.
            val probe = link.sendSimple(Ddp.REQUEST_UPLOAD, 0x35, timeoutMs = P2_TIMEOUT_MS)
            val probeInfo = when {
                probe == null -> "проба RequestUpload теж без відповіді (VU ігнорує все після StartCommunication)"
                probe.negative -> "проба RequestUpload: NRC 0x" + (probe.nrc ?: 0).toString(16) + " — VU живий!"
                else -> "проба RequestUpload: несподівана позитивна відповідь — VU живий!"
            }
            throw IllegalStateException(
                "Діагностична сесія не встановлюється (${e.message}); $probeInfo. «Аварія 12» = «збій під час завантаження». " +
                    "Перевірте: рівно ОДНА картка водія в слоті 1 (дві картки = передача не відбувається), " +
                    "другий слот порожній, без сервісної/компанійської картки, запалювання увімкнене.",
                e
            )
        }
        if (!(session.data.size >= 2 &&
                (session.data[0].toInt() and 0xFF) == 0x50 &&
                (session.data[1].toInt() and 0xFF) == 0x81)
        ) {
            throw IllegalStateException("StartDiagnosticSession: параметр не 81")
        }

        onProgress("Крок 3/6: запит на завантаження (чекаємо до 30 с, не перериваємо)…")
        // Один запит і довге очікування: повторні RequestUpload обривають підготовку
        // передачі на боці VU і приводять до блокування "аварія трансмісії 12".
        val uploadResult = requirePositive(
            "RequestUpload",
            sendWithRetries(
                "RequestUpload",
                Ddp.REQUEST_UPLOAD,
                0x35,
                onProgress,
                timeoutMs = UPLOAD_RESPONSE_TIMEOUT_MS,
                maxAttempts = 1
            ),
            0x35
        )
        if (!(uploadResult.data.size >= 3 &&
                (uploadResult.data[0].toInt() and 0xFF) == 0x75 &&
                (uploadResult.data[1].toInt() and 0xFF) == 0x00 &&
                (uploadResult.data[2].toInt() and 0xFF) == 0xFF)
        ) {
            throw IllegalStateException("RequestUpload: параметри не 75 00 FF")
        }

        onProgress("Крок 4/6: передача даних картки (слот 1)…")
        val transfer = receiveCardTransfer(onProgress, onFile)

        onProgress("Крок 5/6: завершення передачі…")
        try {
            requirePositive("TransferExit", link.sendSimple(Ddp.TRANSFER_EXIT, 0x37), 0x37)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            onProgress("Попередження: TransferExit не підтверджено (${e.message}) — дані вже збережено")
        }

        onProgress("Крок 6/6: закриття каналу…")
        try {
            requirePositive("StopCommunication", link.sendSimple(Ddp.STOP_COMMUNICATION, 0x82), 0x82)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            onProgress("Попередження: StopCommunication не підтверджено (${e.message}) — дані вже збережено")
        }

        // Толерантно: DTCO 4.1 віддає 5-байтний TLV ([FID][type][LEN]), частина прошивок —
        // 4-байтний ([FID][LEN]). Дані валідні, якщо хоча б один формат читається чисто.
        val tlv = Ddp.validateTlvLenient(transfer.payload)
        if (!tlv.valid) {
            onProgress("Попередження: TLV-валідація не пройшла (${tlv.reason}) — сирі дані збережено, експорт доступний")
            return CardTransfer(transfer.payload, transfer.submessages, -1)
        }
        return CardTransfer(transfer.payload, transfer.submessages, tlv.count)
    }

    private suspend fun receiveCardTransfer(
        onProgress: (String) -> Unit,
        onFile: (cumulativePayload: ByteArray, fileNo: Int) -> Unit
    ): Ddp.CardAssembler.PushResult.Complete {
        // Картка складається з ДЕКІЛЬКОХ файлів (підтверджено старими робочими реалізаціями):
        // кожен запит 36 06 <слот> передає один файл (ланцюг підкадрів 76 06), після завершення
        // ланцюга надсилаємо 36 06 знову — і так до NRC 0x12 («файлів більше немає»).
        val allChunks = ArrayList<ByteArray>()
        var totalSubmessages = 0
        var fileNo = 0
        var noMoreFiles = false
        outer@ while (!noMoreFiles) {
            fileNo++
            val assembler = Ddp.CardAssembler()
            var lastAck: ByteArray? = null
            var ackTransmissions = 1
            var firstPacket = true
            var lastProgress = 0
            if (fileNo == 1) {
                onProgress("Запит передачі даних картки (TREP 06, слот 1)…")
            } else {
                onProgress("Запит наступного файлу картки (файл $fileNo)…")
            }
            try {
                link.sendApp(Ddp.CARD_SLOT_1)
                while (true) {
                    val message = if (firstPacket) {
                        val m = link.awaitMessage(FIRST_PACKET_TIMEOUT_MS)
                            ?: throw IllegalStateException("Передача картки: FIRST_PACKET_TIMEOUT (файл $fileNo)")
                        firstPacket = false
                        m
                    } else {
                        val m = link.awaitMessage(SUBMESSAGE_IDLE_TIMEOUT_MS)
                        if (m == null) {
                            // VU замовк посеред передачі (DDP_027): повторюємо останній ACK,
                            // щоб він дошлав втрачений підкадр або продовжив передачу.
                            val ack = lastAck
                            if (ack != null && ackTransmissions < MAX_TRANSMISSIONS) {
                                ackTransmissions++
                                onProgress("Тахограф замовк — повтор останнього ACK $ackTransmissions/$MAX_TRANSMISSIONS (DDP_027)…")
                                link.topUpCreditsNow()
                                link.sendApp(ack)
                                continue
                            }
                            throw IllegalStateException("Передача картки: TIMEOUT (немає підкадрів " + SUBMESSAGE_IDLE_TIMEOUT_MS / 1000 + " с, файл $fileNo, блоків " + assembler.submessagesSoFar() + ")")
                        }
                        m
                    }
                    when (val result = assembler.push(message)) {
                        is Ddp.CardAssembler.PushResult.Ignored -> {}
                        is Ddp.CardAssembler.PushResult.Pending -> {}
                        is Ddp.CardAssembler.PushResult.Error -> {
                            if (result.reason.contains("NRC 0x12")) {
                                if (allChunks.isEmpty()) {
                                    throw IllegalStateException("Передача картки: NRC 0x12 — тахограф повідомив, що даних картки немає (перевірте, що картка вставлена у слот 1)")
                                }
                                noMoreFiles = true
                                onProgress("Файлів більше немає (NRC 0x12) — передачу завершено")
                                break@outer
                            }
                            throw IllegalStateException("Передача картки: ${result.reason}")
                        }
                        is Ddp.CardAssembler.PushResult.Continue -> {
                            if (result.submessages != lastProgress && result.submessages % 20 == 0) {
                                onProgress("Отримано ${result.submessages} блоків, ${result.total} Б…")
                                lastProgress = result.submessages
                            }
                            lastAck = result.nextAck
                            ackTransmissions = 1
                            // Порядок еталонного tachoextract: кредити — ПЕРЕД ACK.
                            link.topUpCreditsNow()
                            link.sendApp(result.nextAck)
                        }
                        is Ddp.CardAssembler.PushResult.Complete -> {
                            allChunks.add(result.payload)
                            totalSubmessages += result.submessages
                            onProgress("Файл $fileNo зчитано: ${result.payload.size} Б, блоків ${result.submessages}")
                            onFile(merge(allChunks), fileNo)
                            break
                        }
                    }
            }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (allChunks.isEmpty()) {
                    throw IllegalStateException("Передача картки: ${e.message}")
                }
                onProgress("Попередження: файл $fileNo не дочитано (${e.message}) — зберігаю зібране (${allChunks.size} ${pluralFiles(allChunks.size)})")
                noMoreFiles = true
                break@outer
            }
        }
        val merged = merge(allChunks)
        onProgress("Всього зчитано $totalSubmessages блоків, ${merged.size} Б")
        return Ddp.CardAssembler.PushResult.Complete(totalSubmessages, merged.size, merged)
    }

    /**
     * Надсилає DDP-запит з повторами за DDP_027: до 3 передач, P2 max на кожну,
     * пауза ≥ P3 min між ними. Негативна відповідь (NRC) припиняє повтори одразу —
     * її обробляє requirePositive (NRC також цінний для діагностики).
     */
    private suspend fun sendWithRetries(
        label: String,
        message: ByteArray,
        requestSid: Int,
        onProgress: (String) -> Unit,
        timeoutMs: Long = P2_TIMEOUT_MS,
        maxAttempts: Int = MAX_TRANSMISSIONS
    ): Ddp.Classified? {
        var last: Ddp.Classified? = null
        for (attempt in 1..maxAttempts) {
            if (attempt > 1) onProgress("$label: повтор $attempt/$maxAttempts (DDP_027)…")
            last = link.sendSimple(message, requestSid, timeoutMs = timeoutMs)
            if (last != null) return last
            if (attempt < maxAttempts) delay(RETRY_GAP_MS)
        }
        return null
    }

    private fun requirePositive(label: String, result: Ddp.Classified?, requestSid: Int): Ddp.Classified {
        if (result == null) throw IllegalStateException(
            if (label == "RequestUpload") "$label: TIMEOUT — тахограф не відповідає на запит передавання. "
                + "Скоріш за все після обірваної передачі ВУ заблокувано завантаження — "
                + "ВИМКНІТЬ І УВІМНІТЬ ЖИВЛЕННЯ ТАХОГРАФА (скидає стан «аварія трансмісії») і повторіть"
            else "$label: TIMEOUT")
        if (result.negative) {
            throw IllegalStateException(
                "$label: NRC 0x" + (result.nrc ?: 0).toString(16).padStart(2, '0').uppercase()
            )
        }
        if (!result.positive) throw IllegalStateException("$label: неочікувана відповідь")
        return result
    }

    private fun merge(chunks: List<ByteArray>): ByteArray {
        val out = ByteArray(chunks.sumOf { it.size })
        var off = 0
        for (c in chunks) {
            System.arraycopy(c, 0, out, off, c.size)
            off += c.size
        }
        return out
    }

    private fun pluralFiles(n: Int): String = if (n == 1) "файлу" else "файлів"
}
