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
            // dsUiFix48: свіже зчитування — доба зчитування = поточна доба пристрою
            val info = CardParser.parse(transfer.payload, System.currentTimeMillis() / 1000L)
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

    /** Орієнтовний обсяг повної картки водія — для відсотків прогресу. */
    const val ESTIMATED_TOTAL_BYTES = 67_500L

    private val progressRegex = Regex("(\\d+) блоків, (\\d+) Б")

    /** Кількість байтів із повідомлення прогресу («Отримано 120 блоків, 15400 Б…») або null. */
    fun progressBytes(msg: String): Long? {
        val m = progressRegex.find(msg) ?: return null
        return m.groupValues[2].toLongOrNull()
    }

    /** Компактний підпис прогресу для маленького поля: «Блок 120 • 15,4 КБ • 23%». */
    fun progressLabel(msg: String): String {
        val m = progressRegex.find(msg) ?: return msg
        val blocks = m.groupValues[1]
        val bytes = m.groupValues[2].toLong()
        val kb = bytes / 1024.0
        val pct = (bytes * 100 / ESTIMATED_TOTAL_BYTES).toInt().coerceIn(0, 100)
        return String.format("Блок %s • %.1f КБ • %d%%", blocks, kb, pct)
    }
}
