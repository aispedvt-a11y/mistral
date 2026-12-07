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
        val shiftStartMinOfDay: Int?,
        /** Початок поточної (відкритої) зміни в реальних епоха-хвилинах, або null. */
        val shiftStartEpochMin: Long? = null,
        /** Скільки хвилин триває поточна зміна (до «зараз»), або null. */
        val shiftDutyElapsedMin: Int? = null,
        /** Дедлайн початку тижневого відпочинку (6×24 від кінця останнього тижневого), епоха-хв. */
        val weekly144DeadlineEpochMin: Long? = null,
        /** Скільки лишилось до дедлайну 144 год, хв (може бути від'ємним = прострочено). */
        val weekly144LeftMin: Int? = null,
        /** Непогашений борг за останнім скороченим тижневим, хв (0 = нема боргу). */
        val weeklyDebtMin: Int? = null,
        /** Дата-дедлайн компенсації боргу (неділя 3-го наступного тижня). */
        val weeklyDebtDeadlineKey: Int? = null,
        /** Борг останнього скороченого тижневого ймовірно віддано. */
        val weeklyDebtRepaid: Boolean = false,
        /** Два скорочені тижневі підряд — заборонено (ст. 8.7). */
        val twoReducedWeekliesInRow: Boolean = false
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

    /** Відпочинок між днями або всередині доби: тривалість rest і rest+«невідомо». */
    data class RestEntry(
        val key: Int,
        val minutes: Int,
        val restLikeMinutes: Int,
        /** Відпочинок завершився: після нього є реальна активність у даних. */
        val finished: Boolean,
        /** Довга пауза без карти (>3 діб): відпустка/відгул з ручним вписом — не тижневий відпочинок. */
        val longPause: Boolean = false,
        /** Відпочинок переходить через північ (нічний сон), а не денна перерва. */
        val overnight: Boolean = false,
        /** Абсолютна хвилина початку в зшитому потоці (для вікон спліту 3+9 і дедлайнів). */
        val startStreamAbs: Long = 0,
        /** Абсолютна хвилина кінця (ексклюзивно) в зшитому потоці. */
        val endStreamAbs: Long = 0
    )

    private fun dayKey(y: Int, m: Int, d: Int) = y * 10000 + m * 100 + d

    private fun formatKey(key: Int): String =
        String.format("%02d.%02d.%04d", key % 100, (key / 100) % 100, key / 10000)

    private fun calendarOf(key: Int): Calendar {
        val c = Calendar.getInstance()
        c.clear()
        c.firstDayOfWeek = Calendar.MONDAY
        c.set(key / 10000, (key / 100) % 100 - 1, key % 100)
        return c
    }

    private fun mondayKeyOf(key: Int): Int {
        val c = calendarOf(key)
        c.firstDayOfWeek = Calendar.MONDAY
        val dow = c.get(Calendar.DAY_OF_WEEK)
        val diff = if (dow == Calendar.SUNDAY) -6 else Calendar.MONDAY - dow
        c.add(Calendar.DAY_OF_MONTH, diff)
        return c.get(Calendar.YEAR) * 10000 + (c.get(Calendar.MONTH) + 1) * 100 + c.get(Calendar.DAY_OF_MONTH)
    }

    private fun addDays(key: Int, days: Int): Int {
        val c = calendarOf(key)
        c.add(Calendar.DAY_OF_MONTH, days)
        return c.get(Calendar.YEAR) * 10000 + (c.get(Calendar.MONTH) + 1) * 100 + c.get(Calendar.DAY_OF_MONTH)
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

    /** 
     * Останній локальний день із реальними даними картки. Дні-«переливи» останнього UTC-запису
     * (кілька синтезованих годин після півночі, далі пусто) пропускаємо — інакше замість
     * робочого дня показується майже порожня хронологія.
     */
    fun latestLocalDay(dailies: List<CardParser.DailyActivity>): LocalDay? =
        localDays(dailies).lastOrNull { d ->
            d.timeline.any { it in 1..3 } || d.timeline[1439] != -1
        }

    fun formatDayKey(key: Int): String = formatKey(key)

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

    /** Те саме, але «невідомо» (-1, картка не вставлена) теж рахується — для виявлення тижневого відпочинку. */
    private fun trailingRestLike(tl: IntArray): Int {
        var i = 1439; var n = 0
        while (i >= 0 && (tl[i] == 0 || tl[i] == -1)) { n++; i-- }
        return n
    }

    private fun leadingRestLike(tl: IntArray): Int {
        var i = 0; var n = 0
        while (i < 1440 && (tl[i] == 0 || tl[i] == -1)) { n++; i++ }
        return n
    }

    /** Чи є після minute реальна активність (не rest і не «невідомо»). */
    private fun hasActivityAfter(tl: IntArray, minute: Int): Boolean {
        for (m in minute until 1440) {
            val t = tl[m]
            if (t != 0 && t != -1) return true
        }
        return false
    }

    /**
     * Аналітика з прив'язкою до періоду даних картки (а не до «сьогодні»):
     * імпортований старий файл показує статистику свого тижня, а не нулі.
     */
    /**
     * Усі відпочинки (між днями через північ і всередині доби) для тижневої звітності:
     * тижневі відпочинки, дев'ятки, десятки та перевірка компенсацій.
     */
    fun restEntries(dailies: List<CardParser.DailyActivity>): List<RestEntry> {
        val locals = localDays(dailies)
        val rests = ArrayList<RestEntry>()
        if (locals.isEmpty()) return rests

        // Зшита хронологія локальних хвилин: дні без записів = «невідомо» (-1), теж відпочинкоподібне.
        // Довгий вихідний (пт вечір → нд/пн) = ОДИН ланцюг, а не фрагменти по днях —
        // інакше останній фрагмент виглядає як скорочений тижневий з фіктивним боргом.
        val byDay = HashMap<Long, IntArray>()
        for (d in locals) byDay[epochDayOf(d.key)] = d.timeline
        val firstDay = epochDayOf(locals.first().key)
        val lastDay = epochDayOf(locals.last().key)

        var runStart = -1L
        var realRest = 0

        fun closeRun(absEnd: Long, finished: Boolean) {
            val len = (absEnd - runStart).toInt()
            if (len >= 180) {
                rests.add(
                    RestEntry(
                        keyOfEpochDay(Math.floorDiv(absEnd - 1, 1440L)),
                        realRest, len, finished, len > 3 * 1440,
                        Math.floorDiv(runStart, 1440L) != Math.floorDiv(absEnd - 1, 1440L),
                        runStart, absEnd
                    )
                )
            }
            runStart = -1L
        }

        for (day in firstDay..lastDay) {
            val tl = byDay[day]
            // День без записів = карта поза тахографом («невідомо», rest-подібний), а не розрив ланки:
            // тижневий відпочинок вихідних має лишатися ОДНИМ ланцюгом, інакше він розпадається на
            // фрагменти — тижневий не зараховується (дев'ятки не скидаються), а хвіст виглядає
            // фальшивою дев'яткою/неповним відпочинком (dsUiFix38).
            // dsUiFix39: якщо попередній день закінчився АКТИВНІСТЮ (rest-run ще не відкритий),
            // день без записів мусить САМ відкрити run з 00:00 — інакше весь проміжок «зникає»:
            // тижневий відпочинок не нараховується і лічильник дев'яток не скидається.
            if (tl == null) {
                if (runStart < 0) {
                    runStart = day * 1440L
                    realRest = 0
                }
                continue
            }
            for (m in 0 until 1440) {
                val abs = day * 1440L + m
                val v = tl[m]
                if (v == 0 || v == -1) {
                    if (runStart < 0) {
                        runStart = abs
                        realRest = 0
                    }
                    if (v == 0) realRest++
                } else {
                    if (runStart >= 0) closeRun(abs, true)
                }
            }
        }
        if (runStart >= 0) closeRun((lastDay + 1) * 1440L, false)
        return rests
    }

    /**
     * Зміна (24-год цикл, ст. 8): період активності між добовими відпочинками.
     * Роздільник = rest-подібний ранок ≥ 9:00 (скорочений добовий). Пауза < 9:00
     * (зокрема перша частина спліту 3+9) НЕ розриває зміну — тому зміна 21:00→10:00
     * рахується як одна, а не ріжеться о півночі.
     */
    data class ShiftEntry(
        val startEpochMin: Long,
        /** Абсолютна хвилина після останньої активності (початок закриваючого відпочинку). */
        val endEpochMin: Long,
        val finished: Boolean,
        val drivingMinutes: Int,
        val workMinutes: Int,
        /** Від початку зміни до останньої активності (тривалість робочого періоду). */
        val dutyMinutes: Int,
        val startDayKey: Int,
        val endDayKey: Int,
        /** Робота (молотки + їзда) у нічні години 00:00–04:00 цієї зміни, хв. */
        val nightWorkMin: Int = 0,
        /** Чи була в зміні активність у нічні години (умова ліміту 2002/15/EC). */
        val hasNightWork: Boolean = false
    )

    /** Зміни за 24-год циклом: будуються на тому самому зшитому потоці хвилин, що й restEntries. */
    fun shifts(dailies: List<CardParser.DailyActivity>): List<ShiftEntry> {
        val locals = localDays(dailies)
        val out = ArrayList<ShiftEntry>()
        if (locals.isEmpty()) return out
        val byDay = HashMap<Long, IntArray>()
        for (d in locals) byDay[epochDayOf(d.key)] = d.timeline
        val firstDay = epochDayOf(locals.first().key)
        val lastDay = epochDayOf(locals.last().key)

        var shStart = -1L
        var shLast = -1L
        var driving = 0
        var work = 0
        var restRun = 0
        var nightWork = 0

        fun close(finished: Boolean) {
            if (shStart >= 0 && shLast >= shStart) {
                out.add(
                    ShiftEntry(
                        shStart, shLast + 1, finished, driving, work,
                        (shLast + 1 - shStart).toInt(),
                        keyOfEpochDay(Math.floorDiv(shStart, 1440L)),
                        keyOfEpochDay(Math.floorDiv(shLast, 1440L)),
                        nightWork, nightWork > 0
                    )
                )
            }
            shStart = -1L; shLast = -1L; driving = 0; work = 0; restRun = 0; nightWork = 0
        }

        for (day in firstDay..lastDay) {
            val tl = byDay[day]
            if (tl == null) {
                close(true) // розрив даних картки: зміну не продовжуємо
                continue
            }
            for (m in 0 until 1440) {
                val abs = day * 1440L + m
                when (tl[m]) {
                    0, -1 -> {
                        restRun++
                        if (restRun >= 540) close(true)
                    }
                    else -> {
                        if (shStart < 0) shStart = abs
                        shLast = abs
                        if (tl[m] == 3) driving++
                        if (tl[m] == 2) work++
                        // Нічні години 00:00–04:00 (2002/15/EC): робота/їзда в цей період
                        if (m < 300 && (tl[m] == 2 || tl[m] == 3)) nightWork++
                        restRun = 0
                    }
                }
            }
        }
        if (shStart >= 0) close(false)
        return out
    }

    /** Доба (epoch day) у UTC — узгоджено з keyOfEpochDay, інакше restEntries зсуває дні на -1. */
    private fun epochDayOf(key: Int): Long = dayStartEpochMinUtc(key) / 1440L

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

        val rests = restEntries(dailies)
        val shiftList = shifts(dailies)

        for (d in locals) {
            val wid = weekId(calendarOf(d.key))
            if (wid == nowWeek) {
                weekDriving += d.drivingMinutes
            } else if (wid == prevWeek) {
                prevWeekDriving += d.drivingMinutes
            }
        }

        // Десятки (ст. 8.4) — за ЗМІНАМИ 24-год циклу, а не за календарними днями:
        // зміна 21:00→10:00 з 9,5 год їзди — це одна зміна з десяткою, тиждень беремо за день завершення.
        var extendedDays = 0
        for (s in shiftList) {
            if (s.drivingMinutes > 540 && weekId(calendarOf(s.endDayKey)) == nowWeek) extendedDays++
        }

        // Скорочені відпочинки: тільки після останнього тижневого відпочинку (>=45 год).
        // Тижневий відпочинок: сумарний rest/невідомо >= 24 год між змінами.
        // Незавершений відпочинок (поточний, ще триває на момент зчитування) не рахується.
        var reducedRests = 0
        for ((idx, r) in rests.withIndex()) {
            if (r.restLikeMinutes >= 1440 && r.finished) {
                reducedRests = 0 // тижневий відпочинок (45 год або скорочений 24 год) — лічильник скидається
            } else if (r.finished && r.restLikeMinutes >= 540 && r.restLikeMinutes < 660 && r.minutes >= 450) {
                // Скорочений добовий відпочинок 9:00..10:59 — витрачає одну з трьох дев'яток.
                // Кожен завершений такий відпочинок рахується, як і в тахографа: підтверджено
                // реальним .ddd (01.12 10:11 і 02.12 9:03 — скорочені; ніч 03→04.12 з карткою
                // поза тахографом VU не рахує, бо це «невідомо», а не rest).
                // Спліт 3+9 (ст. 8.2): пауза 3..9 год безпосередньо перед цим відпочинком
                // робить пару регулярним добовим відпочинком — дев'ятку НЕ списуємо.
                val prev = rests.getOrNull(idx - 1)
                val splitRest = prev != null && prev.finished &&
                    prev.restLikeMinutes >= 180 && prev.restLikeMinutes < 540 &&
                    (r.endStreamAbs - prev.startStreamAbs) <= 1440L + 60L
                if (!splitRest) reducedRests++
            }
        }

        // Поточний (триваючий) відпочинок і зміна: працюємо з абсолютними локальними хвилинами.
        // Останній локальний день може бути «переливом» останнього UTC-запису (кілька годин
        // після півночі), тому лічбу ведемо від останньої хвилини з реальними даними.
        val nowKey = dayKey(now.get(Calendar.YEAR), now.get(Calendar.MONTH) + 1, now.get(Calendar.DAY_OF_MONTH))
        val last = locals.last()
        val lastKey = last.key
        val nowMinOfDay = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        // dsUiFix39: та сама UTC-арифметика днів, що й у restEntries/shifts (локальний
        // варіант через calendarOf давав інший зсув індексу доби).
        val nowEpochDay = epochDayOf(nowKey)
        val byDay = HashMap<Long, IntArray>()
        for (d in locals) byDay[epochDayOf(d.key)] = d.timeline

        // Остання хвилина з реальними даними (t != -1).
        var lastRealAbs = -1L
        for (d in locals.asReversed()) {
            val base = epochDayOf(d.key) * 1440
            val found = (1439 downTo 0).firstOrNull { d.timeline[it] != -1 }
            if (found != null) { lastRealAbs = base + found; break }
        }

        var restStart: Int? = null
        var restElapsed: Int? = null
        if (lastRealAbs >= 0) {
            val lastRealVal = byDay[lastRealAbs / 1440]?.get((lastRealAbs % 1440).toInt())
            if (lastRealVal == 0) {
                // Ідемо назад крізь дні, поки триває суцільний rest.
                var abs = lastRealAbs
                var guard = 0
                while (guard++ < 4 * 1440) {
                    val prev = abs - 1
                    val v = byDay[prev / 1440]?.get((prev % 1440).toInt())
                    if (v == 0) abs = prev else break
                }
                val runLen = (lastRealAbs - abs + 1).toInt()
                val startDay = abs / 1440
                val startMin = (abs % 1440).toInt()
                restStart = if (startDay == nowEpochDay) startMin else 0
                val staleMin = (nowEpochDay * 1440 + nowMinOfDay - lastRealAbs).coerceAtLeast(0).toInt()
                // Дані картки можуть бути старіші за «зараз»: відпочинок вважаємо триваючим,
                // але не будуємо висновків далі ніж 2 доби від останніх даних.
                if (staleMin <= 2 * 1440) {
                    restElapsed = runLen + staleMin
                }
            }
        }

        // Зміна сьогодні: перша хвилина доби з РЕАЛЬНОЮ активністю (не rest і не «невідомо»):
        // ранкові «невідомі» хвилини (картка не вставлена) або перелив останнього запису
        // не повинні виглядати як початок зміни о 00:00/01:00.
        var shiftStartMin: Int? = null
        byDay[nowEpochDay]?.let { todayTl ->
            var m = 0
            while (m < 1440 && (todayTl[m] == 0 || todayTl[m] == -1)) m++
            if (m < 1440) shiftStartMin = m
        }

        // Відкрита зміна (24-год цикл): діє, поки триває rest-подібний ран < 9:00.
        // Пауза 45 хв чи перша частина спліту 3+9 зміну НЕ закриває — водій усе ще «на зміні».
        var shiftStartEpoch: Long? = null
        var shiftDuty: Int? = null
        val openShift = shiftList.lastOrNull { !it.finished }
        if (openShift != null && lastRealAbs >= 0) {
            var tailRest = 0
            var abs = lastRealAbs
            var guard = 0
            while (guard++ < 1440) {
                val v = byDay[abs / 1440]?.get((abs % 1440).toInt())
                if (v == null || (v != 0 && v != -1)) break
                tailRest++
                abs--
            }
            if (tailRest < 540) {
                val startReal = calendarOf(openShift.startDayKey).timeInMillis / 60000L +
                    openShift.startEpochMin % 1440L
                val endReal = calendarOf(openShift.endDayKey).timeInMillis / 60000L +
                    openShift.endEpochMin % 1440L
                val nowReal = now.timeInMillis / 60000L
                val stale = nowReal - endReal - tailRest
                if (stale in -60..(2 * 1440L)) {
                    shiftStartEpoch = startReal
                    shiftDuty = (nowReal - startReal).toInt().coerceAtLeast(0)
                }
            }
        }

        val lastRest = rests.lastOrNull()?.minutes

        val weekliesAll = rests.filter { it.finished && !it.longPause && it.restLikeMinutes >= 1440 }
        val nowRealMin = now.timeInMillis / 60000L
        var w144Deadline: Long? = null
        var w144Left: Int? = null
        weekliesAll.lastOrNull()?.let { lw ->
            val lwEndReal = calendarOf(lw.key).timeInMillis / 60000L + lw.endStreamAbs % 1440L
            w144Deadline = lwEndReal + 8640L
            w144Left = (lwEndReal + 8640L - nowRealMin).toInt()
        }

        var debtMin: Int? = null
        var debtDeadline: Int? = null
        var debtRepaid = false
        val lastReduced = weekliesAll.lastOrNull { it.restLikeMinutes < 2700 }
        if (lastReduced != null) {
            val debt = 2700 - lastReduced.restLikeMinutes
            debtMin = debt
            debtDeadline = addDays(mondayKeyOf(lastReduced.key), 27)
            debtRepaid = rests.any {
                it.finished && it.startStreamAbs > lastReduced.endStreamAbs &&
                    it.restLikeMinutes >= 540 + debt
            }
        }
        val twoReduced = weekliesAll.size >= 2 &&
            weekliesAll[weekliesAll.size - 1].restLikeMinutes < 2700 &&
            weekliesAll[weekliesAll.size - 2].restLikeMinutes < 2700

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
            shiftStartMinOfDay = shiftStartMin,
            shiftStartEpochMin = shiftStartEpoch,
            shiftDutyElapsedMin = shiftDuty,
            weekly144DeadlineEpochMin = w144Deadline,
            weekly144LeftMin = w144Left,
            weeklyDebtMin = debtMin,
            weeklyDebtDeadlineKey = debtDeadline,
            weeklyDebtRepaid = debtRepaid,
            twoReducedWeekliesInRow = twoReduced
        )
    }
}
