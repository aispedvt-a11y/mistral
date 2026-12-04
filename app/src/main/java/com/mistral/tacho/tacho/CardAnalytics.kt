package com.mistral.tacho.tacho

import java.util.Calendar
import java.util.TimeZone

/**
 * Аналітика режиму праці/відпочинку з добових записів картки (Рег. 561/2006).
 * Добові записи картки зберігаються в UTC, тому перед підрахунком вони
 * реконструюються в локальні дні пристрою: локальна доба (наприклад для
 * України UTC+2/+3) охоплює UTC 21:00 попереднього дня .. 20:59 поточного.
 * Без цього зсуву нічне водіння після локальної півночі ділиться між двома
 * UTC-записами, і дні з понад 9 год водіння (десятки) та відпочинки
 * рахуються неправильно.
 */
object CardAnalytics {

    data class Stats(
        /** Водіння за поточний тиждень (Пн-Нд), хв. */
        val weekDrivingMin: Int,
        /** Водіння за минулий тиждень, хв. */
        val prevWeekDrivingMin: Int,
        /** Два тижні разом, хв (ліміт 90 год). */
        val twoWeekMin: Int,
        /** Використані подовжені дні (>9 год водіння) цього тижня (макс 2). */
        val extendedDaysUsed: Int,
        /** Скорочені добові відпочинки (9..11 год) після останнього тижневого (макс 3). */
        val reducedRestsUsed: Int,
        /** Поточний (незавершений) відпочинок: хвилина доби початку, або null. */
        val restStartMinute: Int?,
        /** Скільки хвилин триває поточний відпочинок «зараз» (оцінка за годинником). */
        val restElapsedMin: Int?,
        /** Останній завершений міждобовий відпочинок, хв. */
        val lastRestMin: Int?,
        /** Дата (key) останнього запису картки. */
        val lastDayKey: Int?,
        /** Хвилина доби, з якої почалася зміна сьогодні (перший non-rest хвилинний запис), або null. */
        val shiftStartMinOfDay: Int?
    )

    /**
     * Локальний день, склеєний з UTC-записів картки за часовим поясом пристрою.
     */
    data class LocalDay(
        /** Дата локального дня у форматі yyyyMMdd. */
        val key: Int,
        /** 1440 хв: 0 відпочинок, 1 доступний, 2 робота, 3 водіння, -1 немає даних. */
        val timeline: IntArray,
        val drivingMinutes: Int,
        val workMinutes: Int,
        val availableMinutes: Int,
        val restMinutes: Int
    )

    private fun dayKey(y: Int, m: Int, d: Int) = y * 10000 + m * 100 + d

    private fun formatKey(key: Int): String =
        String.format("%02d.%02d.%04d", key / 10000, (key / 100) % 100, key % 10000)

    private fun calendarOf(key: Int): Calendar {
        val c = Calendar.getInstance()
        c.clear()
        c.firstDayOfWeek = Calendar.MONDAY
        c.set(key / 10000, (key / 100) % 100 - 1, key % 100)
        return c
    }

    private fun weekId(cal: Calendar): Long {
        val c = cal.clone() as Calendar
        c.firstDayOfWeek = Calendar.MONDAY
        val year = c.get(Calendar.YEAR)
        val week = c.get(Calendar.WEEK_OF_YEAR)
        // Близько нового року WEEK_OF_YEAR може належати сусідньому року.
        val weekYear = if (week >= 52 && c.get(Calendar.MONTH) == Calendar.JANUARY) year - 1
        else if (week == 1 && c.get(Calendar.MONTH) == Calendar.DECEMBER) year + 1
        else year
        return weekYear * 100L + week
    }

    /** Початок UTC-доби key у хвилинах від епохи. */
    private fun dayStartEpochMinUtc(key: Int): Long {
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        c.clear()
        c.set(key / 10000, (key / 100) % 100 - 1, key % 100, 0, 0, 0)
        return c.timeInMillis / 60000L
    }

    private fun keyOfEpochDay(epochDay: Long): Int {
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        c.clear()
        c.timeInMillis = epochDay * 86_400_000L
        return c.get(Calendar.YEAR) * 10000 + (c.get(Calendar.MONTH) + 1) * 100 +
            c.get(Calendar.DAY_OF_MONTH)
    }

    /**
     * Реконструкція локальних днів: кожна хвилина UTC-таймлайна зсувається на
     * поточний офсет часового поясу пристрою (з урахуванням літнього часу) і
     * потрапляє у відповідний локальний день.
     */
    fun localDays(dailies: List<CardParser.DailyActivity>): List<LocalDay> {
        if (dailies.isEmpty()) return emptyList()
        val zone = TimeZone.getDefault()
        class Acc(val key: Int) {
            val timeline = IntArray(1440) { -1 }
        }
        val map = LinkedHashMap<Long, Acc>()
        for (d in dailies.sortedBy { it.year * 10000 + it.month * 100 + it.day }) {
            val base = dayStartEpochMinUtc(dayKey(d.year, d.month, d.day))
            for (m in 0 until 1440) {
                val abs = base + m
                val localMin = abs + zone.getOffset(abs * 60000L) / 60000
                val epochDay = Math.floorDiv(localMin, 1440L)
                val minute = Math.floorMod(localMin, 1440L).toInt()
                val acc = map.getOrPut(epochDay) { Acc(keyOfEpochDay(epochDay)) }
                acc.timeline[minute] = d.timeline[m]
            }
        }
        return map.values.sortedBy { it.key }.map { acc ->
            var dr = 0; var wk = 0; var av = 0; var rs = 0
            for (t in acc.timeline) when (t) {
                3 -> dr++
                2 -> wk++
                1 -> av++
                0 -> rs++
            }
            LocalDay(acc.key, acc.timeline, dr, wk, av, rs)
        }
    }

    /** Останній локальний день з даними картки (для показу «хронології сьогодні»). */
    fun latestLocalDay(dailies: List<CardParser.DailyActivity>): LocalDay? =
        localDays(dailies).lastOrNull()

    fun formatDayKey(key: Int): String = formatKey(key)

    /** Чи є в таймлайні ділянка rest тривалістю >= minLen хв, що повністю закінчується до beforeMinute. */
    private fun hasRestRunBefore(tl: IntArray, beforeMinute: Int, minLen: Int): Boolean {
        var start = -1
        for (m in 0 until beforeMinute) {
            if (tl[m] == 0) {
                if (start < 0) start = m
            } else {
                if (start >= 0 && m - start >= minLen) return true
                start = -1
            }
        }
        return start >= 0 && beforeMinute - start >= minLen
    }

    fun trailingRest(tl: IntArray): Int {
        var i = 1439; var n = 0
        while (i >= 0 && tl[i] == 0) { n++; i-- }
        return n
    }

    fun leadingRest(tl: IntArray): Int {
        var i = 0; var n = 0
        while (i < 1440 && tl[i] == 0) { n++; i++ }
        return n
    }

    /**
     * Аналітика з прив'язкою до періоду даних картки (а не до «сьогодні»):
     * імпортований старий файл показує статистику свого тижня, а не нулі.
     */
    fun analyze(dailies: List<CardParser.DailyActivity>): Stats {
        val locals = localDays(dailies)
        if (locals.isEmpty()) return Stats(0, 0, 0, 0, 0, null, null, null, null, null)
        return analyze(dailies, calendarOf(locals.last().key))
    }

    fun analyze(dailies: List<CardParser.DailyActivity>, now: Calendar): Stats {
        val locals = localDays(dailies)
        if (locals.isEmpty()) return Stats(0, 0, 0, 0, 0, null, null, null, null, null)
        val nowWeek = weekId(now)
        val prevWeekCal = (now.clone() as Calendar).apply { add(Calendar.WEEK_OF_YEAR, -1) }
        val prevWeek = weekId(prevWeekCal)

        var weekDriving = 0
        var prevWeekDriving = 0
        var extendedDays = 0

        // Відпочинки між сусідніми локальними днями (безперервний rest через північ).
        data class Rest(
            val key: Int,
            val minutes: Int,
            val startMinOfDay: Int?,
            val prevTimeline: IntArray?,
            val ownTimeline: IntArray?,
            val trailingLen: Int
        )
        val rests = ArrayList<Rest>()

        for (i in locals.indices) {
            val d = locals[i]
            val wid = weekId(calendarOf(d.key))
            if (wid == nowWeek) {
                weekDriving += d.drivingMinutes
                if (d.drivingMinutes > 540) extendedDays++
            } else if (wid == prevWeek) {
                prevWeekDriving += d.drivingMinutes
            }
            if (i > 0) {
                val prev = locals[i - 1]
                val diffDays =
                    ((calendarOf(d.key).timeInMillis - calendarOf(prev.key).timeInMillis) / 86_400_000L).toInt()
                if (diffDays == 1) {
                    val r = trailingRest(prev.timeline) + leadingRest(d.timeline)
                    if (r > 0) rests.add(Rest(d.key, r, null, prev.timeline, null, trailingRest(prev.timeline)))
                }
            }
        }

        // Відпочинки всередині доби (не через північ): суцільні ділянки rest >= 540 хв.
        // Ділянки, що торкаються 00:00/23:59, пропускаємо — їх вже враховано вище
        // разом із сусіднім локальним днем.
        for (i in locals.indices) {
            val d = locals[i]
            var start = -1
            for (m in 0 until 1440) {
                if (d.timeline[m] == 0) {
                    if (start < 0) start = m
                } else {
                    if (start > 0 && m - start >= 540) {
                        rests.add(
                            Rest(
                                d.key, m - start, start,
                                if (i > 0) locals[i - 1].timeline else null, d.timeline, 0
                            )
                        )
                    }
                    start = -1
                }
            }
        }
        rests.sortBy { it.key }

        // Скорочені відпочинки: тільки після останнього тижневого відпочинку (>=45 год).
        var reducedRests = 0
        for (r in rests) {
            if (r.minutes >= 1440) {
                reducedRests = 0 // тижневий відпочинок (45 год або скорочений 24 год) — лічильник скидається
            } else if (r.minutes >= 540 && r.minutes < 660) {
                // Спліт-відпочинок 3:00 + 9:00 = повний добовий відпочинок (ст. 8.2) — дев'ятку НЕ витрачає.
                val isSplit = if (r.startMinOfDay != null) {
                    (r.ownTimeline != null && hasRestRunBefore(r.ownTimeline, r.startMinOfDay, 180)) ||
                        (r.prevTimeline != null && hasRestRunBefore(r.prevTimeline, 1440, 180))
                } else {
                    r.prevTimeline != null && r.trailingLen > 0 &&
                        hasRestRunBefore(r.prevTimeline, 1440 - r.trailingLen, 180)
                }
                if (!isSplit) reducedRests++ // скорочений добовий відпочинок: 9:00..10:59
            }
        }

        // Поточний (триваючий) відпочинок: останній локальний запис = сьогодні або вчора.
        val nowKey = dayKey(now.get(Calendar.YEAR), now.get(Calendar.MONTH) + 1, now.get(Calendar.DAY_OF_MONTH))
        val last = locals.last()
        val lastKey = last.key
        val nowMinOfDay = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)

        var restStart: Int? = null
        var restElapsed: Int? = null
        val lastTrail = trailingRest(last.timeline)
        if (lastTrail > 0) {
            if (lastKey == nowKey) {
                // Відпочинок почався сьогодні.
                val start = 1440 - lastTrail
                if (nowMinOfDay >= start) {
                    restStart = start
                    restElapsed = nowMinOfDay - start
                } else {
                    restStart = start
                }
            } else {
                val diff = ((calendarOf(nowKey).timeInMillis - calendarOf(lastKey).timeInMillis) / 86_400_000L).toInt()
                if (diff == 1) {
                    // Відпочинок почався вчора і триває досі.
                    restStart = 0
                    restElapsed = lastTrail + nowMinOfDay
                }
            }
        }

        // Зміна сьогодні: перша хвилина доби з активністю (не rest) за даними картки.
        var shiftStartMin: Int? = null
        if (lastKey == nowKey) {
            var m = 0
            while (m < 1440 && last.timeline[m] == 0) m++
            if (m < 1440) shiftStartMin = m
        }

        val lastRest = rests.lastOrNull()?.minutes

        return Stats(
            weekDrivingMin = weekDriving,
            prevWeekDrivingMin = prevWeekDriving,
            twoWeekMin = weekDriving + prevWeekDriving,
            extendedDaysUsed = extendedDays,
            reducedRestsUsed = reducedRests,
            restStartMinute = restStart,
            restElapsedMin = restElapsed,
            lastRestMin = lastRest,
            lastDayKey = lastKey,
            shiftStartMinOfDay = shiftStartMin
        )
    }
}
