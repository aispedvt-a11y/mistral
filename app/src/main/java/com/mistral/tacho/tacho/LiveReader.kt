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
    private val silentDids = HashSet<Int>()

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
     * Розбудження UDS-сесії перед зчитуванням картки: сесія тахографа
     * самозакривається через кілька секунд бездіяльності (таймер S3),
     * тому без свіжого TesterPresent запити мовчать (таймаут).
     */
    suspend fun wakeAndAssertStationary() {
        val tp = link.sendUds(Uds.testerPresent())
            ?: throw IllegalStateException("Розбудження сесії: ТАЙМАУТ (TesterPresent не відповів)")
        if (tp.isEmpty() || (tp[0].toInt() and 0xFF) != 0x7E) {
            throw IllegalStateException("Розбудження сесії: негативна відповідь TesterPresent")
        }
        delay(SETTLE_AFTER_TESTER_PRESENT_MS)
        assertStationary()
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

        assertStationary()
        onProgress("Нерухомість підтверджено (0 км/год)")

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

        probeDidSweep(onProgress)

        return LiveState(activity, continuous, breakMinutes, daily, weekly)
    }

    /**
     * Одноразова (на процес) дiагностична проба DID-дiапазонiв: F903-F906, F920-F92F, F99A-F99D.
     * Мета — зiбрати сирi вiдповiдi тахографа та зiставити їх з числами еталонного застосунку
     * (залишок перерви, денного/тижневого водiння тощо). Кожна вiдповiдь логується як hex.
     * Мовчазнi DID додаються в silentDids, пiсля чого не запитуються повторно.
     * Щоб проба не спалила server-кредити, пiсля кожного мовчазного DID поповнюємо кредит
     * запитом до F902 (швидкiсть), який на цьому тахографi завжди вiдповiдає.
     */
    suspend fun probeDidSweep(onProgress: (String) -> Unit = {}) {
        if (!SWEEP_DONE.compareAndSet(false, true)) return
        onProgress("Проба DID: F903-F906, F920-F92F, F99A-F99D (одноразово, сирi вiдповiдi)…")
        val dids = ArrayList<Int>()
        for (d in 0xF903..0xF906) dids.add(d)
        for (d in 0xF920..0xF92F) dids.add(d)
        for (d in 0xF99A..0xF99D) dids.add(d)
        for (did in dids) {
            if (silentDids.contains(did)) continue
            val response = try {
                link.sendUds(Uds.readDid(did), timeoutMs = 1_500L, deadlineMs = 2_000L)
            } catch (e: Exception) {
                onProgress(
                    String.format(
                        "Проба DID %04X: зупинено (%s)",
                        did,
                        e.message ?: e.javaClass.simpleName
                    )
                )
                return
            }
            if (response == null) {
                synchronized(silentDids) { silentDids.add(did) }
                onProgress(String.format("Проба DID %04X: мовчить", did))
                // Поповнення кредитiв: F902 вiдповiдає завжди i повертає кредит.
                try {
                    val refill = link.sendUds(
                        Uds.readDid(Uds.Dids.TACHOGRAPH_VEHICLE_SPEED),
                        timeoutMs = 2_000L,
                        deadlineMs = 3_000L
                    )
                    if (refill != null) {
                        onProgress(
                            "  кредит поповнено, F902: " +
                                refill.joinToString(" ") { String.format("%02X", it) }
                        )
                    }
                } catch (_: Exception) {
                }
            } else {
                onProgress(
                    String.format("Проба DID %04X: вiдповiдь %d Б: ", did, response.size) +
                        response.joinToString(" ") { String.format("%02X", it) }
                )
            }
        }
        onProgress("Проба DID завершена.")
    }

    companion object {
        private const val SETTLE_AFTER_TESTER_PRESENT_MS = 1_000L

        /** Проба DID виконується один раз на процес застосунку. */
        private val SWEEP_DONE = java.util.concurrent.atomic.AtomicBoolean(false)
    }
}
