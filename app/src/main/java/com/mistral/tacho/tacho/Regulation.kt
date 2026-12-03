package com.mistral.tacho.tacho

import kotlin.math.max

/**
 * Розрахунок стану водія за Регламентом (ЄС) 561/2006 з того, що реально відомо:
 *  - LIVE-канал тахографа: F902 швидкість, F923 безперервне водіння, F925 накопичена перерва,
 *    F99A денне водіння, F99B тижневе водіння (DTCO-KN 7631K віддає всі ці DID);
 *  - дані картки (.ddd) — тижнева/двотижнева статистика, подовжені дні, скорочені відпочинки.
 * Чесно: немає даних — null, і в notes пишемо, чого саме не вистачає.
 */
object Regulation {

    enum class Mode { DRIVING, PAUSE, REST, UNKNOWN }

    // Ліміти Регламенту 561/2006 (хвилини)
    const val CONTINUOUS_LIMIT = 270          // 4:30 безперервного водіння
    const val BREAK_FULL = 45                 // повна перерва 45 хв
    const val BREAK_FIRST = 15                // перша частина схеми 15+30
    const val DAILY_STD = 540                 // 9:00 стандартна денна норма
    const val DAILY_EXT = 600                 // 10:00 подовжений день (двічі на тиждень)
    const val WEEKLY = 3360                   // 56:00
    const val TWO_WEEK = 5400                 // 90:00
    const val REST_REDUCED = 540              // 9:00 скорочений добовий відпочинок
    const val REST_FULL = 660                 // 11:00 повний добовий відпочинок
    const val WEEKLY_REST = 2700              // 45:00 тижневий відпочинок

    data class Status(
        val mode: Mode,
        val modeTitle: String,
        val modeHint: String,
        /** Великий текст-відлік у hero-блоці. */
        val countdownText: String,
        /** true — відлік тривожний (червоний). */
        val countdownAlert: Boolean,
        // Безперервне водіння
        val continuousUsedMin: Int?,
        val continuousLeftMin: Int?,
        // Пауза (стоїмо)
        val pauseElapsedMin: Int?,
        val breakTier15Done: Boolean,
        val breakTier45Done: Boolean,
        val nextBreakTierLeftMin: Int?,
        // Ліміти
        val dailyUsedMin: Int?,
        val dailyLimitMin: Int,
        val dailyLeftMin: Int?,
        val dailyExtensionUsed: Int?,   // 0..2
        val weeklyUsedMin: Int?,
        val weeklyLeftMin: Int?,
        val twoWeekUsedMin: Int?,
        val twoWeekLeftMin: Int?,
        // Відпочинок
        val restElapsedMin: Int?,
        val restTo9Min: Int?,
        val restTo11Min: Int?,
        // Варіанти дій зараз
        val options: List<String>,
        // Бюлетень чесності
        val notes: List<String>
    )

    fun hm(min: Int): String = String.format("%d:%02d", min / 60, min % 60)

    fun compute(
        live: LiveReader.LiveState?,
        speedKmh: Double?,
        stats: CardAnalytics.Stats?,
        cardCurrent: Boolean,
        cardDailyUsedMin: Int? = null
    ): Status {
        val notes = ArrayList<String>()
        val moving = speedKmh != null && speedKmh > 0.5

        val cont = live?.continuousMinutes
        val liveBreak = live?.breakMinutes
        val liveDaily = live?.dailyMinutes
        val liveWeekly = live?.weeklyMinutes

        // --- Джерела денних/тижневих сум: LIVE є найсвіжішим, картка — запасним ---
        val dailyUsed = liveDaily ?: cardDailyUsedMin?.takeIf { cardCurrent }
        val weeklyUsed = liveWeekly ?: stats?.weekDrivingMin?.takeIf { cardCurrent }
        val extendedUsed = stats?.extendedDaysUsed
        val reducedUsed = stats?.reducedRestsUsed

        val dailyExtensionAvailable = extendedUsed != null && extendedUsed < 2
        val dailyLimit = if (dailyExtensionAvailable) DAILY_EXT else DAILY_STD

        val weeklyLeft = weeklyUsed?.let { max(0, WEEKLY - it) }
        // Два тижні = минулий тиждень (тільки з картки — він завершений) +
        // поточний тиждень (живий F99B; запасний — свіжа картка).
        val cardStats = stats
        val twoWeekUsed = if (cardStats != null) {
            (liveWeekly ?: cardStats.weekDrivingMin.takeIf { cardCurrent })
                ?.let { cur -> cardStats.prevWeekDrivingMin + cur }
        } else null
        val twoWeekLeft = twoWeekUsed?.let { max(0, TWO_WEEK - it) }
        val prevWeekFromCard = cardStats?.prevWeekDrivingMin ?: 0
        if (twoWeekUsed != null && liveWeekly != null && prevWeekFromCard > 0) {
            notes.add("Два тижні: живий F99B + минулий тиждень з картки (${hm(prevWeekFromCard)}).")
        }

        // --- Пауза: F925 (накопичена перерва) — найсвіжіше; таймлайн картки — запасний ---
        val pauseElapsed = if (!moving) (liveBreak ?: stats?.restElapsedMin?.takeIf { cardCurrent }) else null

        // --- Визначення режиму ---
        val mode = when {
            speedKmh == null -> Mode.UNKNOWN
            moving -> Mode.DRIVING
            pauseElapsed != null && pauseElapsed >= REST_REDUCED -> Mode.REST
            pauseElapsed != null -> Mode.PAUSE
            else -> Mode.PAUSE
        }

        val restTo9 = pauseElapsed?.let { max(0, REST_REDUCED - it) }
        val restTo11 = pauseElapsed?.let { max(0, REST_FULL - it) }

        // --- Hero-відлік ---
        var countdownText = "—"
        var countdownAlert = false
        var modeTitle = "СТАН НЕВІДОМИЙ"
        var modeHint = "Тахограф не відповів — натисніть «Оновити»"

        when (mode) {
            Mode.DRIVING -> {
                modeTitle = "ЇЗДА"
                val left = cont?.let { max(0, CONTINUOUS_LIMIT - it) }
                countdownText = left?.let { hm(it) } ?: "—"
                countdownAlert = left != null && left <= 30
                modeHint = when {
                    left == null -> "Безперервне водіння невідоме (F923 не відповів)"
                    left <= 0 -> "4:30 вичерпано — ОБОВ'ЯЗКОВА ПЕРЕРВА ЗАРАЗ"
                    left <= 15 -> "Критично мало до перерви 45 хв — плануйте зупинку"
                    else -> "до обов'язкової перерви 45 хв"
                }
            }
            Mode.PAUSE -> {
                val p = pauseElapsed ?: 0
                modeTitle = if (p >= BREAK_FIRST) "ПАУЗА — ПЕРЕРВА ЙДЕ" else "ПАУЗА"
                countdownText = hm(p)
                val tier = when {
                    p >= BREAK_FULL -> "✓ Повна перерва 45 хв виконана — лічильник 4:30 скинуто"
                    p >= BREAK_FIRST -> "✓ 15 хв виконано (перша частина 15+30); до повних 45 хв лишилось ${BREAK_FULL - p} хв"
                    else -> "до короткої перерви 15 хв лишилось ${BREAK_FIRST - p} хв (схема 15+30)"
                }
                modeHint = tier
            }
            Mode.REST -> {
                val p = pauseElapsed ?: 0
                modeTitle = "ВІДПОЧИНОК"
                countdownText = hm(p)
                modeHint = when {
                    p >= REST_FULL -> "✓ Повний добовий відпочинок 11:00 виконаний"
                    p >= REST_REDUCED -> "✓ Скорочений 9:00 виконаний; до повного 11:00 лишилось ${REST_FULL - p} хв"
                    else -> "тривалість відпочинку"
                }
            }
            Mode.UNKNOWN -> {}
        }

        // --- Варіанти (чесно, з того що відомо) ---
        val options = ArrayList<String>()
        when (mode) {
            Mode.DRIVING -> {
                cont?.let { c ->
                    val left = max(0, CONTINUOUS_LIMIT - c)
                    options.add("Їзда: безперервне водіння ${hm(c)} з 4:30.")
                    if (left > 0) {
                        options.add("До перерви лишилось ${hm(left)} — перерва 45 хв підряд, або 15+30 хв двома частинами.")
                    } else {
                        options.add("РУХ ДАЛІ — ПОРУШЕННЯ: потрібна перерва 45 хв (або 15+30).")
                    }
                } ?: options.add("Безперервне водіння невідоме — натисніть «Оновити».")
                dailyUsed?.let { d ->
                    val dLeft = max(0, dailyLimit - d)
                    options.add("День: ${hm(d)} з ${hm(dailyLimit)} — лишилось ${hm(dLeft)}.")
                    if (dailyExtensionAvailable) {
                        options.add("Доступне подовження до 10:00 (використано ${extendedUsed}/2 цього тижня).")
                    } else if (extendedUsed != null) {
                        options.add("Подовжені дні 10:00 вичерпано (2/2) — сьогодні межа 9:00.")
                    } else Unit
                } ?: notes.add("Денне водіння невідоме: F99A не відповів, свіжої картки немає.")
                weeklyUsed?.let { w ->
                    options.add("Тиждень: ${hm(w)} з 56:00 — лишилось ${hm(weeklyLeft ?: 0)}.")
                } ?: notes.add("Тижневе водіння невідоме: F99B не відповів, свіжої картки немає.")
                twoWeekUsed?.let { tw ->
                    options.add("Два тижні: ${hm(tw)} з 90:00 — лишилось ${hm(twoWeekLeft ?: 0)}.")
                }
                if (cardCurrent && stats != null && reducedUsed != null && reducedUsed >= 3) {
                    notes.add("Скорочені відпочинки вичерпано (3/3) — наступний добовий відпочинок лише повний 11:00.")
                }
            }
            Mode.PAUSE, Mode.REST -> {
                val p = pauseElapsed
                if (p == null) {
                    options.add("Тривалість паузи невідома: F925 не відповів, а дані картки не за сьогодні.")
                    notes.add("Потрібне свіже зчитування/імпорт .ddd АБО відповідь F925 — тоді пауза рахується точно.")
                } else {
                    if (p < BREAK_FULL) {
                        options.add("Пауза ${hm(p)}: стоїте — час зараховується як перерва.")
                        if (p < BREAK_FIRST) {
                            options.add("Варіант А: стояти ще ${BREAK_FIRST - p} хв → зарахується 15 хв (перша частина 15+30).")
                        } else {
                            options.add("✓ 15 хв зараховано. Варіант Б: стояти ще ${BREAK_FULL - p} хв → повна перерва, лічильник 4:30 обнулиться.")
                        }
                        val cLeft = cont?.let { max(0, CONTINUOUS_LIMIT - it) }
                        if (cLeft != null && cLeft <= 15 && p < BREAK_FIRST) {
                            options.add("УВАГА: до вичерпання 4:30 лишилось ${hm(cLeft)} — не встигнете, зупиняйтесь на повні 45 хв.")
                        }
                    } else {
                        options.add("✓ Перерва 45 хв виконана — після виїзду доступні знову 4:30 безперервного водіння.")
                    }
                    restTo9?.let { r9 ->
                        if (r9 > 0) options.add("До скороченого добового відпочинку 9:00 — ще ${hm(r9)}.")
                        else options.add("✓ Добовий відпочинок 9:00 виконаний (скорочений).")
                    }
                    restTo11?.let { r11 ->
                        if (r11 > 0) options.add("До повного добового відпочинку 11:00 — ще ${hm(r11)}.")
                        else options.add("✓ Добовий відпочинок 11:00 виконаний.")
                    }
                    if (reducedUsed != null && reducedUsed >= 3 && (restTo9 ?: 0) > 0) {
                        options.add("Скорочені відпочинки вичерпано (3/3) — сьогодні обов'язкові повні 11:00.")
                    }
                    dailyUsed?.let { d ->
                        val dLeft = max(0, dailyLimit - d)
                        options.add("Після паузи доступно водіння: ${hm(dLeft)} (день), ${hm(weeklyLeft ?: 0)} (тиждень).")
                    }
                }
            }
            Mode.UNKNOWN -> {
                options.add("Стан невідомий — тахограф не відповів на запит швидкості.")
                notes.add("Перевірте: запалювання увімкнено, Bluetooth увімкнено, тахограф у зоні досяжності. Потім «Оновити».")
            }
        }
        if (stats != null && !cardCurrent) {
            notes.add("Дані картки станом на останнє зчитування — тижневі суми можуть бути занижені.")
        }
        if (liveBreak == null && !moving) {
            notes.add("F925 (перерва) не відповів — паузу рахуємо за таймлайном картки, якщо він за сьогодні.")
        }

        return Status(
            mode = mode,
            modeTitle = modeTitle,
            modeHint = modeHint,
            countdownText = countdownText,
            countdownAlert = countdownAlert,
            continuousUsedMin = cont,
            continuousLeftMin = cont?.let { max(0, CONTINUOUS_LIMIT - it) },
            pauseElapsedMin = pauseElapsed,
            breakTier15Done = pauseElapsed != null && pauseElapsed >= BREAK_FIRST,
            breakTier45Done = pauseElapsed != null && pauseElapsed >= BREAK_FULL,
            nextBreakTierLeftMin = pauseElapsed?.let {
                when {
                    it >= BREAK_FULL -> 0
                    it >= BREAK_FIRST -> BREAK_FULL - it
                    else -> BREAK_FIRST - it
                }
            },
            dailyUsedMin = dailyUsed,
            dailyLimitMin = dailyLimit,
            dailyLeftMin = dailyUsed?.let { max(0, dailyLimit - it) },
            dailyExtensionUsed = extendedUsed,
            weeklyUsedMin = weeklyUsed,
            weeklyLeftMin = weeklyLeft,
            twoWeekUsedMin = twoWeekUsed,
            twoWeekLeftMin = twoWeekLeft,
            restElapsedMin = pauseElapsed,
            restTo9Min = restTo9,
            restTo11Min = restTo11,
            options = options.toList(),
            notes = notes
        )
    }
}
