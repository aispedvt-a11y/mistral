package com.mistral.tacho.tacho

import com.mistral.tacho.ble.TachographLink
import kotlinx.coroutines.delay

/**
 * LIVE-сесія через сервіс Diagnostics (канал DIAGNOSTICS):
 * TesterPresent -> пауза -> перевірка нерухомості (DID F902) ->
 * читання стану водія та залишків хвилин (DID F903, F923, F925, F99A, F99B).
 * Польовий перевірений порядок перед зчитуванням картки.
 */
class LiveReader(private val link: TachographLink) {

    /** DID, які цей тахограф мовчки ігнорує — пам'ять лише на одну LIVE-сесію. */
    /** DID, які цей тахограф мовчки ігнорує — памӆть на весь процес застосунку. */
    private val silentDids get() = Companion.SILENT_DIDS

    data class LiveState(
        val activity: String?,
        val continuousMinutes: Int?,
        val breakMinutes: Int?,
        val dailyMinutes: Int?,
        val weeklyMinutes: Int?
    )

    /**
     * Обов'язкова перевірка, що транспортний засіб стоїть (0 км/год).
     * Кидає виключення, якщо тахограф не підтвердив швидкість або рухається.
     */
    suspend fun assertStationary() {
        val response = link.sendUds(Uds.readDid(Uds.Dids.TACHOGRAPH_VEHICLE_SPEED))
            ?: throw IllegalStateException("Перевірка нерухомості: ТАЙМАУТ (тахограф не відповів на DID F902)")
        val speed = Uds.classifySpeed(response)
        if (!speed.valid) {
            throw IllegalStateException("Перевірка нерухомості: швидкість не підтверджено")
        }
        if (!speed.stationary) {
            val kmh = Uds.speedKmh(speed.payload)
            throw IllegalStateException(
                String.format(
                    "Транспортний засіб не стоїть (%.1f км/год) — зчитування можливе лише коли він нерухомий",
                    kmh
                )
            )
        }
    }

    /**
     * М'який гейт перед зчитуванням картки: повертає false, тільки якщо транспорт точно рухається.
     * Таймаут або неповна відповідь F902 зчитування не блокують.
     */
    suspend fun gateCardRead(onProgress: (String) -> Unit = {}): Boolean {
        val response = link.sendUds(Uds.readDid(Uds.Dids.TACHOGRAPH_VEHICLE_SPEED))
        if (response == null) {
            onProgress("Попередження: швидкість не підтверджено (F902 без відповіді) — зчитування картки продовжено")
            return true
        }
        val speed = Uds.classifySpeed(response)
        if (!speed.valid) {
            onProgress("Попередження: швидкість не підтверджено — зчитування картки продовжено")
            return true
        }
        if (!speed.stationary) {
            onProgress(
                String.format(
                    "Транспорт рухається (%.1f км/год) — зчитування картки не почато",
                    Uds.speedKmh(speed.payload)
                )
            )
            return false
        }
        onProgress("Нерухомість підтверджено (0 км/год) — починаю зчитування картки")
        return true
    }

    /**
     * Розбудження UDS-сесії перед зчитуванням картки: сесія тахографа
     * самозакривається через кілька секунд бездіяльності (таймер S3),
     * тому без свіжого TesterPresent запити мовчать (таймаут).
     */
    suspend fun wakeAndAssertStationary(assertStationarity: Boolean = true) {
        val tp = link.sendUds(Uds.testerPresent())
            ?: throw IllegalStateException("Розбудження сесії: ТАЙМАУТ (TesterPresent не відповів)")
        if (tp.isEmpty() || (tp[0].toInt() and 0xFF) != 0x7E) {
            throw IllegalStateException("Розбудження сесії: негативна відповідь TesterPresent")
        }
        delay(SETTLE_AFTER_TESTER_PRESENT_MS)
        if (assertStationarity) assertStationary()
    }

    /**
     * Повна LIVE-сесія після підключення до каналу DIAGNOSTICS.
     * TesterPresent обов'язковий: без нього тахограф не приймає подальші запити.
     */
    suspend fun readLiveState(onProgress: (String) -> Unit = {}): LiveState {
        val tp = link.sendUds(Uds.testerPresent())
            ?: throw IllegalStateException("TesterPresent: ТАЙМАУТ")
        if (tp.isEmpty() || (tp[0].toInt() and 0xFF) != 0x7E) {
            throw IllegalStateException("TesterPresent: негативна відповідь")
        }
        onProgress("TesterPresent OK — тахограф прийняв сеанс")

        delay(SETTLE_AFTER_TESTER_PRESENT_MS)

        try {
            assertStationary()
            onProgress("Нерухомість підтверджено (0 км/год)")
        } catch (e: Exception) {
            onProgress("\u041f\u0435\u0440\u0435\u0432\u0456\u0440\u043a\u0443 \u0448\u0432\u0438\u0434\u043a\u043e\u0441\u0442\u0456 \u043f\u0440\u043e\u043f\u0443\u0449\u0435\u043d\u043e (${e.message})")
        }

        // Необов'язкові дані водія. Дехто з DID цей тахограф мовчки ігнорує,
        // а кожен такий запит спалює один невідновний server-кредит, тому:
        // - DID з набору silentDids не запитуємо взагалі (пам'ять — лише на одну сесію).
        // Таймаут ОДНОГО DID пропускає лише його: цей DTCO (F903) мовчить, але
        // сусідні F923/F925/F99A/F99B відповідають — не втрачаємо їхні дані.
        var activity: String? = null
        var continuous: Int? = null
        var breakMinutes: Int? = null
        var daily: Int? = null
        var weekly: Int? = null

        val optionalDids = listOf(
            Uds.Dids.DRIVER_1_WORKING_STATE,
            Uds.Dids.DRIVER_1_CONTINUOUS_DRIVING,
            Uds.Dids.DRIVER_1_CUMULATIVE_BREAK,
            Uds.Dids.DRIVER_1_CURRENT_DAILY_DRIVING,
            Uds.Dids.DRIVER_1_CURRENT_WEEKLY_DRIVING
        )
        for (did in optionalDids) {
            if (silentDids.contains(did)) continue
            val response = link.sendUds(Uds.readDid(did))
            if (response == null) {
                // Мовчить лише ЦЕЙ DID — пропускаємо тільки його, решту все одно пробуємо.
                synchronized(silentDids) { silentDids.add(did) }
                onProgress(String.format("DID %04X: немає відповіді — пропущено", did))
                continue
            }
            when (did) {
                Uds.Dids.DRIVER_1_WORKING_STATE ->
                    Uds.parseWorkingState(response).let { if (it.valid) activity = it.activity }
                Uds.Dids.DRIVER_1_CONTINUOUS_DRIVING -> continuous = Uds.parseMinutes(response, did)
                Uds.Dids.DRIVER_1_CUMULATIVE_BREAK -> breakMinutes = Uds.parseMinutes(response, did)
                Uds.Dids.DRIVER_1_CURRENT_DAILY_DRIVING -> daily = Uds.parseMinutes(response, did)
                Uds.Dids.DRIVER_1_CURRENT_WEEKLY_DRIVING -> weekly = Uds.parseMinutes(response, did)
            }
        }

        return LiveState(activity, continuous, breakMinutes, daily, weekly)
    }

    companion object {
        private const val SETTLE_AFTER_TESTER_PRESENT_MS = 1_000L

        private val SILENT_DIDS = java.util.Collections.synchronizedSet(HashSet<Int>())

    }
}
