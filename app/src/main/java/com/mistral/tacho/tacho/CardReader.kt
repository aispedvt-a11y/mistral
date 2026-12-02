package com.mistral.tacho.tacho

import com.mistral.tacho.ble.TachographLink

/**
 * Завантаження даних картки водія (слот 1) з тахографа через DDP-сесію:
 * StartCommunication → StartDiagnosticSession → RequestUpload →
 * Transfer (TREP 06, з ACK) → TransferExit → StopCommunication.
 */
class CardReader(private val link: TachographLink) {

    companion object {
        private const val FIRST_PACKET_TIMEOUT_MS = 90_000L
    }

    data class CardTransfer(val payload: ByteArray, val submessages: Int, val tlvObjects: Int)

    suspend fun downloadDriverCard(onProgress: (String) -> Unit = {}): CardTransfer {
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

        // Запит 0x10 81 несе біт SPRMIB (0x80) = «не надсилати позитивну відповідь» (ISO 14229).
        // Частина прошивок (зокрема DTCO-KN 7631K) сумлінно мовчить, хоча сесію встановлює.
        // Тому таймаут тут — не фатальна помилка: справжній стан сесії перевіримо RequestUpload.
        onProgress("Крок 2/6: діагностична сесія…")
        var sessionConfirmed = true
        try {
            val session = requirePositive("StartDiagnosticSession", link.sendSimple(Ddp.START_DIAGNOSTIC_SESSION, 0x10), 0x10)
            if (!(session.data.size >= 2 &&
                    (session.data[0].toInt() and 0xFF) == 0x50 &&
                    (session.data[1].toInt() and 0xFF) == 0x81)
            ) {
                throw IllegalStateException("StartDiagnosticSession: параметр не 81")
            }
        } catch (e: IllegalStateException) {
            if (e.message != "StartDiagnosticSession: TIMEOUT") throw e
            sessionConfirmed = false
            onProgress("Підтвердження сесії не надійшло (придушена відповідь) — перевіряємо сесію запитом на завантаження…")
        }

        onProgress("Крок 3/6: запит на завантаження…")
        var upload = link.sendSimple(Ddp.REQUEST_UPLOAD, 0x35)
        if (upload == null && !sessionConfirmed) {
            // Сесія, схоже, не активна: повторюємо StartDiagnosticSession і пробуємо ще раз.
            onProgress("Повтор: діагностична сесія…")
            val session2 = try {
                requirePositive("StartDiagnosticSession", link.sendSimple(Ddp.START_DIAGNOSTIC_SESSION, 0x10), 0x10)
            } catch (e: IllegalStateException) {
                throw IllegalStateException(
                    "Діагностична сесія не встановлюється (${e.message}). «Аварія 12» на тахографі = «збій під час завантаження». " +
                        "Перевірте: рівно ОДНА картка водія в слоті 1 (дві картки = передача не відбувається), запалювання увімкнене.",
                    e
                )
            }
            if (!(session2.data.size >= 2 &&
                    (session2.data[0].toInt() and 0xFF) == 0x50 &&
                    (session2.data[1].toInt() and 0xFF) == 0x81)
            ) {
                throw IllegalStateException("StartDiagnosticSession: параметр не 81")
            }
            onProgress("Повтор: запит на завантаження…")
            upload = link.sendSimple(Ddp.REQUEST_UPLOAD, 0x35)
        }
        val uploadResult = requirePositive("RequestUpload", upload, 0x35)
        if (!(uploadResult.data.size >= 3 &&
                (uploadResult.data[0].toInt() and 0xFF) == 0x75 &&
                (uploadResult.data[1].toInt() and 0xFF) == 0x00 &&
                (uploadResult.data[2].toInt() and 0xFF) == 0xFF)
        ) {
            throw IllegalStateException("RequestUpload: параметри не 75 00 FF")
        }

        onProgress("Крок 4/6: передача даних картки (слот 1)…")
        val transfer = receiveCardTransfer(onProgress)

        onProgress("Крок 5/6: завершення передачі…")
        requirePositive("TransferExit", link.sendSimple(Ddp.TRANSFER_EXIT, 0x37), 0x37)

        onProgress("Крок 6/6: закриття каналу…")
        requirePositive("StopCommunication", link.sendSimple(Ddp.STOP_COMMUNICATION, 0x82), 0x82)

        val tlv = Ddp.validateTlv(transfer.payload)
        if (!tlv.valid) {
            throw IllegalStateException("TLV-валідація даних картки не пройшла: ${tlv.reason}")
        }
        return CardTransfer(transfer.payload, transfer.submessages, tlv.count)
    }

    private suspend fun receiveCardTransfer(onProgress: (String) -> Unit): Ddp.CardAssembler.PushResult.Complete {
        val assembler = Ddp.CardAssembler()
        var lastProgress = 0
        var firstPacket = true
        while (true) {
            val message = if (firstPacket) {
                val m = link.awaitMessage(FIRST_PACKET_TIMEOUT_MS)
                    ?: throw IllegalStateException("Передача картки: FIRST_PACKET_TIMEOUT")
                firstPacket = false
                m
            } else {
                link.awaitMessage()
            }
            val result = assembler.push(message ?: throw IllegalStateException("Передача картки: TIMEOUT"))
            when (result) {
                is Ddp.CardAssembler.PushResult.Ignored -> {}
                is Ddp.CardAssembler.PushResult.Pending -> {}
                is Ddp.CardAssembler.PushResult.Error -> throw IllegalStateException("Передача картки: ${result.reason}")
                is Ddp.CardAssembler.PushResult.Continue -> {
                    if (result.submessages != lastProgress && result.submessages % 20 == 0) {
                        onProgress("Отримано ${result.submessages} блоків, ${result.total} Б…")
                        lastProgress = result.submessages
                    }
                    link.sendApp(result.nextAck)
                }
                is Ddp.CardAssembler.PushResult.Complete -> {
                    onProgress("Отримано ${result.submessages} блоків, ${result.total} Б — завершено")
                    return result
                }
            }
        }
    }

    private fun requirePositive(label: String, result: Ddp.Classified?, requestSid: Int): Ddp.Classified {
        if (result == null) throw IllegalStateException("$label: TIMEOUT")
        if (result.negative) {
            throw IllegalStateException(
                "$label: NRC 0x" + (result.nrc ?: 0).toString(16).padStart(2, '0').uppercase()
            )
        }
        if (!result.positive) throw IllegalStateException("$label: неочікувана відповідь")
        return result
    }
}
