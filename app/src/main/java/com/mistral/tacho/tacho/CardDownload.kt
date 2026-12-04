package com.mistral.tacho.tacho

import android.bluetooth.BluetoothDevice
import android.content.Context
import com.mistral.tacho.CardStore
import com.mistral.tacho.ble.TachographLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Повний перевірений цикл зчитування картки водія — спільний для головного екрана
 * («Стан водія») і екрана «Зв'язок»:
 *   1) пробудження сесії (TesterPresent) з повторами й перепідключеннями;
 *   2) коректне закриття LIVE-каналу (кредит 0xFF) + gate швидкості для першого зчитування;
 *   3) пауза-сетл і свіже підключення до сервісу завантаження;
 *   4) DDP-сесія TREP 06 поза Main-потоком, сирі байти зберігаються на диск ОДРАЗУ
 *      (файл за файлом і часткові дані при обриві), потім розбір .ddl у CardStore.
 */
object CardDownload {

    /** Обов'язкова пауза-сетл між закриттям LIVE-каналу і новим підключенням. */
    const val LIVE_TO_DOWNLOAD_SETTLE_MS = 5_000L

    suspend fun download(
        context: Context,
        link: TachographLink,
        device: BluetoothDevice,
        log: (String) -> Unit,
        progress: (String) -> Unit
    ): CardReader.CardTransfer {
        log("Розбудження сесії (TesterPresent)…")
        if (!link.isConnected) {
            log("Відновлення з'єднання (канал: діагностика (LIVE))…")
            link.connect(device, TachographLink.Channel.DIAGNOSTICS)
        }
        for (attempt in 1..3) {
            try {
                LiveReader(link).wakeAndAssertStationary(assertStationarity = false)
                break
            } catch (e: IllegalStateException) {
                val transient = e.message?.let {
                    it.contains("ТАЙМАУТ") || it.contains("не відповів")
                } == true
                log("Пробудження: спроба $attempt з 3 не вдалася (${e.message})")
                if (!transient || attempt == 3) throw e
                try {
                    link.disconnectQuietly()
                } catch (_: Exception) {
                }
                delay(TachographLink.RECONNECT_PAUSE_MS)
                log("Повторне підключення (канал: діагностика (LIVE))…")
                link.connect(device, TachographLink.Channel.DIAGNOSTICS)
            }
        }

        if (CardStore.hasSavedCard(context)) {
            log("Перевірку швидкості пропущено — попереднє зчитування картки вже завершене")
        } else {
            LiveReader(link).gateCardRead { msg -> log(msg) }
        }

        log("Закриття LIVE-каналу…")
        link.closeFlowControl()
        delay(LIVE_TO_DOWNLOAD_SETTLE_MS)

        log("Підключення (канал: завантаження)…")
        link.connect(device, TachographLink.Channel.DOWNLOAD)

        val transfer = withContext(Dispatchers.Default) {
            CardReader(link).downloadDriverCard(
                onProgress = { msg ->
                    progress(msg)
                    log(msg)
                },
                onFile = { cumulative, fileNo ->
                    CardStore.save(context, cumulative)
                    log("Сирі дані збережено (файл $fileNo, ${cumulative.size} Б)")
                },
                onPartial = { bytes, fileNo ->
                    CardStore.savePartial(context, bytes)
                    log("Часткові дані збережено (last_card.ddd.partial, файл $fileNo, ${bytes.size} Б)")
                }
            )
        }
        withContext(Dispatchers.IO) { CardStore.save(context, transfer.payload) }
        log("Картку зчитано: ${transfer.payload.size} Б, блоків: ${transfer.submessages}, об'єктів: ${transfer.tlvObjects}")

        try {
            val info = CardParser.parse(transfer.payload)
            CardStore.info = info
            log(
                "Картка: ${info.fullName ?: "?"}, файлів: ${info.fileCount}, " +
                    "добових записів: ${info.dailyActivities.size}"
            )
            CardParser.latestDaily(info.dailyActivities)?.let { d ->
                log(
                    String.format(
                        "День %02d.%02d: водіння %d хв, відпочинок %d хв",
                        d.day, d.month, d.drivingMinutes, d.restMinutes
                    )
                )
            }
        } catch (e: Exception) {
            log("Розбір .ddd не вдався: ${e.message}")
        }
        return transfer
    }

    private val progressRegex = Regex("(\\d+) блоків, (\\d+) Б")

    /** Компактний підпис прогресу для маленького поля: «Блок 120 • 15,4 КБ». */
    fun progressLabel(msg: String): String {
        val m = progressRegex.find(msg) ?: return msg
        val blocks = m.groupValues[1]
        val kb = m.groupValues[2].toLong() / 1024.0
        return String.format("Блок %s • %.1f КБ", blocks, kb)
    }
}
