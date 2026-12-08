package com.mistral.tacho.tacho

import java.util.Calendar

/**
 * Парсер .ddd (злитий payload зчитування картки) за Регламентом (ЄС) 2016/799, Додаток 1.
 *
 * Структура .ddd: послідовність елементарних файлів [FID:2][LEN:2][дані:LEN] (big endian).
 *
 * EF 0504 Driver Activity Data (вимоги 266/343) — кільцевий буфер денних записів:
 *   вказівник на найстаріший запис (2Б), вказівник на найновіший (2Б), записи
 * Кожен денний запис:
 *   довжина попереднього (2Б), довжина цього (2Б), дата/час TimeReal (4Б unix)
 *   лічильник днів (2Б), пробіг за день (2Б), слова ActivityChangeInfo (по 2Б × N)
 * Слово ActivityChangeInfo (big endian): s c p aa ttttttttttt
 *   s (біт15): 0 водій, 1 співводій; c (біт14): екіпаж; p (біт13): 0 карта вставлена, 1 даних немає
 *   aa (біти 12-11): 00 відпочинок, 01 доступний, 10 робота, 11 водіння
 *   t (біти 10-0): хвилина доби від 00:00 (абсолютний час зміни активності)
 */
object CardParser {

    const val FID_IDENTIFICATION = 0x0002
    const val FID_DRIVING_LICENCE = 0x0520
    const val FID_CARD_DOWNLOAD = 0x050e
    const val FID_DRIVER_ACTIVITY = 0x0504
    /** EF Places: записи про завантаження/розвантаження/кордони (Gen2 — 0506, альтернативний — 050b). */
    const val FID_PLACES = 0x0506
    const val FID_PLACES_ALT = 0x050b
    /** EF 0523 CardBorderCrossings (G2v2): автоматичні перетини кордонів з GNSS. */
    const val FID_BORDER_CROSSINGS = 0x0523

    data class DailyActivity(
        val day: Int,
        val month: Int,
        val year: Int,
        val drivingMinutes: Int,
        val availableMinutes: Int,
        val workMinutes: Int,
        val restMinutes: Int,
        /** Пробіг за день, км (з EF 0504). */
        val distanceKm: Int,
        /** 1440 хвилин: 0 відпочинок, 1 доступний, 2 робота, 3 водіння, -1 немає даних. */
        val timeline: IntArray,
        /** Хвилини без карти з явними словами-змінами активності = слід ручного впису. */
        val manualMinutes: Int = 0
    )

    /**
     * Запис EF Places Gen2 (Reg. 2016/799 + G2v2): 21 байт —
     * [TimeReal:4][entryType:1][nation:1][region:1][odometer:3][TimeReal2:4][GNSS/автентифікація:7].
     * Час — UTC; одометр — км (модуль 1 000 000); nation — NationNumeric.
     * entryType: 0 = початок роботи, 1 = кінець роботи, 2 = завантаження, 3 = розвантаження.
     * Перевірено на реальній картці (фаза 2, крок 21): маршрут PL/F/SLO/I/D збігається з поїздками.
     */
    data class PlaceRecord(
        val entryEpochSec: Long,
        val entryType: Int,
        val nationCode: Int,
        /** Короткий код країни (D, F, PL...). */
        val nation: String,
        val region: Int,
        val odometerKm: Int,
        /** GNSS з Gen2-записів (Reg. 2016/799 GeoCoordinates), градуси, або null. */
        val gnssLat: Double? = null,
        val gnssLon: Double? = null
    )

    /** Автоматичне перетинання кордону (EF 0523, Smart Tacho G2v2): [left:1][right:1][time:4][acc:1][lat:3][lon:3][odo:3]. */
    data class BorderCrossing(
        val epochSec: Long,
        /** Код країни ДО перетину. */
        val nationLeft: String,
        /** Код країни ПІСЛЯ перетину. */
        val nationRight: String,
        val odometerKm: Int,
        val gnssLat: Double?,
        val gnssLon: Double?
    )

    /** EF 0522 Specific Conditions: 1 = OUT OF SCOPE початок, 2 = кінець, 3 = пором/поїзд початок, 4 = кінець. */
    data class SpecificCondition(
        val epochSec: Long,
        val type: Int
    )

    /** Запис EF 0502 (події) / EF 0503 (несправності): 24 Б — [type:1][begin:4][end:4][nation:1][codePage:1][plate:13]. */
    data class EventFaultRecord(
        /** 0 = подія, 1 = несправність. */
        val kind: Int,
        val type: Int,
        val beginEpochSec: Long,
        val endEpochSec: Long,
        val nationCode: Int,
        /** Короткий код країни (PL, D...). */
        val nation: String,
        val plate: String
    )

    /** Запис EF 0505 Vehicles Used (згрупований за бортовим номером). */
    data class VehicleUse(
        val firstUseEpochSec: Long,
        val lastUseEpochSec: Long,
        val nationCode: Int,
        /** Короткий код країни реєстрації (PL, D...). */
        val nation: String,
        val plate: String,
        val vin: String,
        val odoBeginKm: Int,
        /** -1 = поїздка ще триває (odometer = 0xFFFFFF). */
        val odoEndKm: Int
    ) {
        val inProgress: Boolean get() = odoEndKm < 0
    }

    data class CardInfo(
        val holderSurname: String?,
        val holderFirstNames: String?,
        val licenceAuthority: String?,
        val lastDownloadEpochSec: Long?,
        val dailyActivities: List<DailyActivity>,
        val fileCount: Int,
        val places: List<PlaceRecord> = emptyList(),
        val specificConditions: List<SpecificCondition> = emptyList(),
        val events: List<EventFaultRecord> = emptyList(),
        val faults: List<EventFaultRecord> = emptyList(),
        val vehicles: List<VehicleUse> = emptyList(),
        val borderCrossings: List<BorderCrossing> = emptyList()
    ) {
        val fullName: String?
            get() = listOfNotNull(holderFirstNames, holderSurname)
                .filter { it.isNotBlank() }
                .joinToString(" ")
                .ifBlank { null }
    }

    /** Розрізає злитий payload на EF-файли з повторною синхронізацією при збоях. */
    /**
     * .ddd = TLV-послідність елементарних файлів.
     * Стандартний заголовок (Reg. 2016/799, див. еталонні проєкти): [FID:2][suffix:1][LEN:2].
     * Автоматично визначаємо формат: обидва варіанти (5 б / 4 б) пробуємо парсити,
     * обираємо той, що читається чисто до кінця потоку з правдоподібними FID.
     */
    fun splitFiles(data: ByteArray): Map<Int, ByteArray> {
        val byFive = parseTlvStream(data, headerLen = 5)
        val byFour = parseTlvStream(data, headerLen = 4)
        return when {
            byFive.second -> byFive.first
            byFour.second -> byFour.first
            byFive.first.size >= byFour.first.size -> byFive.first
            else -> byFour.first
        }
    }

    /** Повертає (файли, чисто-до-кінця). Блоки даних (suffix 0x00) мають пріоритет над підписами. */
    private fun parseTlvStream(data: ByteArray, headerLen: Int): Pair<Map<Int, ByteArray>, Boolean> {
        val files = HashMap<Int, ByteArray>()
        var i = 0
        var resyncs = 0
        while (i + headerLen <= data.size) {
            val fid = be16(data, i)
            val len = if (headerLen == 5) be16(data, i + 3) else be16(data, i + 2)
            if (len > 0 && i + headerLen + len <= data.size && isPlausibleFid(fid)) {
                val type = if (headerLen == 5) data[i + 2].toInt() and 0xFF else 0
                val existing = files[fid]
                if (existing == null || type == 0x00) {
                    files[fid] = data.copyOfRange(i + headerLen, i + headerLen + len)
                }
                i += headerLen + len
            } else {
                i += 1
                resyncs++
                if (resyncs > data.size) return files to false
            }
        }
        return files to (i == data.size && files.isNotEmpty())
    }

    private fun isPlausibleFid(fid: Int): Boolean = when (fid) {
        0x0002, 0x0501, 0x0502, 0x0503, 0x0504, 0x0505, 0x0506, 0x0507,
        0x0508, 0x0509, 0x050e, 0x0520, 0x0521, 0x0522, 0x0523 -> true
        else -> false
    }

    /**
     * Номер картки з payload .ddd: шукає в EF 0520/0002 ASCII-послідовність
     * «літера типу (D/C/V/U) + щонайменше 12 цифр» (CardNumber за Регламентом).
     */
    fun extractCardNumber(data: ByteArray): String? {
        val files = splitFiles(data)
        for (fid in intArrayOf(FID_DRIVING_LICENCE, FID_IDENTIFICATION)) {
            val ef = files[fid] ?: continue
            val n = scanCardNumber(ef)
            if (n != null) return n
        }
        return null
    }

    private fun scanCardNumber(ef: ByteArray): String? {
        var i = 0
        while (i < ef.size) {
            val c = ef[i].toInt() and 0xFF
            if (c == 0x44 || c == 0x43 || c == 0x56 || c == 0x55) {
                var j = i + 1
                while (j < ef.size && (ef[j].toInt() and 0xFF) in 0x30..0x39) j++
                val digits = j - i - 1
                if (digits in 12..15) {
                    val s = String(ef, i, j - i, Charsets.US_ASCII)
                    if (s.all { it.isLetterOrDigit() }) return s
                }
            }
            i++
        }
        return null
    }

    /**
     * dsUiFix48: readTimeSec - epoch-секунди моменту зчитування цієї карточки.
     * Доба, в яку відбулось зчитування, вважається «незавершеною» незалежно від того,
     * якого числа її парсять (збережену картку перечитують з CardStore і наступного дня).
     * 0 = час зчитування невідомий (стара поведінка dsUiFix45 - «незавершена» = сьогоднішня доба).
     */
    fun parse(data: ByteArray, readTimeSec: Long = 0L): CardInfo {
        val files = splitFiles(data)
        var surname: String? = null
        var firstNames: String? = null
        var authority: String? = null
        var lastDownload: Long? = null

        // Імена: ген1 — EF 0002 Identification (прізвище@0, ім'я@36);
        //        ген2 — EF 0002 це чіп, а імена в EF 0520 Identification (прізвище@65, ім'я@101).
        files[FID_IDENTIFICATION]?.let { ef ->
            if (ef.size >= 72) {
                surname = decodeName(ef, 0, 36)?.takeIf { plausibleText(it) }
                firstNames = decodeName(ef, 36, 36)?.takeIf { plausibleText(it) }
            }
        }
        files[FID_DRIVING_LICENCE]?.let { ef ->
            if (surname == null && ef.size >= 137) {
                surname = decodeName(ef, 65, 36)?.takeIf { plausibleText(it) }
                firstNames = firstNames ?: decodeName(ef, 101, 36)?.takeIf { plausibleText(it) }
            }
            if (authority == null) {
                // Орган видачі: ген2 Identification @17; варіанти для інших розкладок — @0 / @14.
                for (off in intArrayOf(17, 0, 14)) {
                    if (ef.size >= off + 36) {
                        val t = decodeName(ef, off, 36)?.takeIf { plausibleText(it) }
                        if (t != null) {
                            authority = t
                            break
                        }
                    }
                }
            }
        }
        files[0x0521]?.let { ef ->
            // Ген2 EF 0521 Driver Licence Info: орган видачі @0 (36 Б).
            if (authority == null && ef.size >= 36) {
                authority = decodeName(ef, 0, 36)?.takeIf { plausibleText(it) }
            }
        }
        files[FID_CARD_DOWNLOAD]?.let { ef ->
            // EF 050e Card_Download: LastCardDownload — TimeReal 4Б (unix).
            if (ef.size >= 4) lastDownload = epochSec(ef, 0).takeIf { it > 631152000L }
        }
        val dailies = files[FID_DRIVER_ACTIVITY]?.let { parseDailyActivities(it, readTimeSec) } ?: emptyList()
        val places = parsePlaces(data)
        val specificConditions = parseSpecificConditions(data)
        val events = parseEventFaults(data, kind = 0)
        val faults = parseEventFaults(data, kind = 1)
        val vehicles = parseVehicles(data)
        val borderCrossings = parseBorderCrossings(data)

        if (lastDownload == null && dailies.isNotEmpty()) {
            // Немає EF 050e — беремо дату найсвіжішого денного запису.
            val newest = dailies.maxByOrNull { it.year * 10000 + it.month * 100 + it.day }!!
            val c = Calendar.getInstance()
            c.clear()
            c.set(newest.year, newest.month - 1, newest.day, 23, 59, 0)
            lastDownload = c.timeInMillis / 1000
        }
        return CardInfo(
            surname, firstNames, authority, lastDownload, dailies, files.size, places,
            specificConditions, events, faults, vehicles, borderCrossings
        )
    }

    /**
     * EF Places (Reg. 2016/799): заголовок 4 Б (лічильник + вказівник кільцевого буфера),
     * далі записи по 10 Б. Читаємо всі слоти, відкидаємо порожні (нульові), сортуємо за часом.
     */
    private fun parsePlaces(data: ByteArray): List<PlaceRecord> {
        val blocks = collectPlaceBlocks(data)
        if (blocks.isEmpty()) return emptyList()
        var best: List<PlaceRecord> = emptyList()
        for ((gen2, block) in blocks.sortedBy { if (it.first) 0 else 1 }) {
            val recs = if (gen2) parseGen2Places(block) else parseGen1Places(block)
            if (recs.size > best.size) {
                best = recs.sortedBy { it.entryEpochSec }
            }
        }
        return best
    }

    /** Gen2: 2-байтовий заголовок + записи по 21 байт, фаза 2 (перевірено на реальній картці). */
    private fun parseGen2Places(block: ByteArray): List<PlaceRecord> {
        val recs = ArrayList<PlaceRecord>()
        var i = 2
        while (i + 21 <= block.size) {
            val rec = decodePlace(block, i, gen2 = true)
            if (rec != null) recs.add(rec)
            i += 21
        }
        return recs
    }

    /** Gen1: 4-байтовий заголовок + записи по 10 байт (старі картки). */
    private fun parseGen1Places(block: ByteArray): List<PlaceRecord> {
        val recs = ArrayList<PlaceRecord>()
        var i = 4
        while (i + 10 <= block.size) {
            val rec = decodePlace(block, i, gen2 = false)
            if (rec != null) recs.add(rec)
            i += 10
        }
        return recs
    }

    private fun decodePlace(block: ByteArray, i: Int, gen2: Boolean): PlaceRecord? {
        val ts = u32(block, i)
        val et = (block[i + 4].toInt() and 0xFF)
        val nat = (block[i + 5].toInt() and 0xFF)
        val reg = (block[i + 6].toInt() and 0xFF)
        val odo = be24(block, i + 7)
        var lat: Double? = null
        var lon: Double? = null
        if (gen2 && i + 21 <= block.size) {
            // GeoCoordinates у PlaceAuthRecord Gen2: offset +15..+20 (lat:3, lon:3)
            lat = decodeGeoCoord(be24(block, i + 15))
            lon = decodeGeoCoord(be24(block, i + 18))
        }
        val valid = ts in 946684800L..(System.currentTimeMillis() / 1000 + 172800L) &&
            et <= 3 && odo in 0..999999 && nat != 0
        return if (valid) PlaceRecord(ts, et, nat, nationNames[nat] ?: "", reg, odo, lat, lon) else null
    }

    /** Signed 24-біт у 1/1000 градуса (Reg. 2016/799 GNSS) → градуси.
     *  Масштаб перевірено на реальній картці: 52.203N 9.519E, 51.023N 16.552E тощо — збігається з маршрутом. */
    private fun decodeGeoCoord(raw3: Int): Double? {
        if (raw3 == 0x7FFFFF || raw3 == 0xFFFFFF || raw3 == 0) return null
        val signed = if (raw3 and 0x800000 != 0) raw3 - 0x1000000 else raw3
        val deg = signed / 1000.0
        return if (deg < -180.0 || deg > 180.0) null else deg
    }

    /**
     * EF 0523 CardBorderCrossings (G2v2): заголовок 2 Б + записи по 17 Б (16 Б — рідкісний варіант).
     * Зберігає всі перетини з реальними даними; на Gen1/G2v1 картках файлу нема — повертає порожньо.
     */
    private fun parseBorderCrossings(data: ByteArray): List<BorderCrossing> {
        val blocks = collectTlvBlocks(data, setOf(FID_BORDER_CROSSINGS))
        if (blocks.isEmpty()) return emptyList()
        val limit = System.currentTimeMillis() / 1000 + 172800L
        val out = ArrayList<BorderCrossing>()
        for ((_, payload) in blocks) {
            if (payload.size < 18) continue
            val body = payload.size - 2
            val recLen = when {
                body % 17 == 0 -> 17
                body % 16 == 0 -> 16
                else -> continue
            }
            var i = 2
            while (i + recLen <= payload.size) {
                val natL = (payload[i].toInt() and 0xFF)
                val natR = (payload[i + 1].toInt() and 0xFF)
                val ts = u32(payload, i + 2)
                val lat = decodeGeoCoord(be24(payload, i + 7))
                val lon = decodeGeoCoord(be24(payload, i + 10))
                val odo = be24(payload, i + 13)
                if (natL > 0 && natR > 0 && ts >= 1546300800L && ts <= limit) {
                    out.add(
                        BorderCrossing(
                            ts, nationNames[natL] ?: "$natL", nationNames[natR] ?: "$natR",
                            if (odo <= 999999) odo else 0, lat, lon
                        )
                    )
                }
                i += recLen
            }
        }
        return out.sortedBy { it.epochSec }
    }

    /** Збирає блоки EF Places з TLV-потоку: (чи Gen2, payload). */
    private fun collectPlaceBlocks(data: ByteArray): List<Pair<Boolean, ByteArray>> {
        val out = ArrayList<Pair<Boolean, ByteArray>>()
        var i = 0
        while (i + 5 <= data.size) {
            val fid = be16(data, i)
            val type = (data[i + 2].toInt() and 0xFF)
            val len = be16(data, i + 3)
            if (len > 0 && i + 5 + len <= data.size &&
                (fid == FID_PLACES || fid == FID_PLACES_ALT) && (type == 0x00 || type == 0x02)
            ) {
                out.add((type == 0x02) to data.copyOfRange(i + 5, i + 5 + len))
                i += 5 + len
            } else {
                i += 1
            }
        }
        return out
    }

    /** Збирає блоки даних (type 0x00/0x02) заданих FID з TLV-потоку: (type, payload). */
    private fun collectTlvBlocks(data: ByteArray, fids: Set<Int>): List<Pair<Int, ByteArray>> {
        val out = ArrayList<Pair<Int, ByteArray>>()
        var i = 0
        while (i + 5 <= data.size) {
            val fid = be16(data, i)
            val type = (data[i + 2].toInt() and 0xFF)
            val len = be16(data, i + 3)
            if (len > 0 && i + 5 + len <= data.size &&
                fid in fids && (type == 0x00 || type == 0x02)
            ) {
                out.add(type to data.copyOfRange(i + 5, i + 5 + len))
                i += 5 + len
            } else {
                i += 1
            }
        }
        return out
    }

    /**
     * EF 0522 Specific Conditions: записи по 5 Б [TimeReal:4][type:1].
     * Gen1 — без заголовка (280 Б = 56 × 5); Gen2 — 2 Б вказівник + записи (562 = 2 + 112 × 5).
     * Перевірено на реальній картці.
     */
    fun parseSpecificConditions(data: ByteArray): List<SpecificCondition> {
        val blocks = collectTlvBlocks(data, setOf(0x0522))
        if (blocks.isEmpty()) return emptyList()
        var best = emptyList<SpecificCondition>()
        for ((type, block) in blocks.sortedBy { if (it.first == 0x02) 0 else 1 }) {
            val parsed = decodeFiveByteConditions(block, gen2 = type == 0x02)
            if (parsed.size > best.size) best = parsed
        }
        return best.sortedBy { it.epochSec }.distinctBy { it.epochSec * 10 + it.type }
    }

    private fun decodeFiveByteConditions(block: ByteArray, gen2: Boolean): List<SpecificCondition> {
        val out = ArrayList<SpecificCondition>()
        val hdr = if (gen2 && block.size >= 2 && (block.size - 2) % 5 == 0) 2 else 0
        val limit = System.currentTimeMillis() / 1000 + 172800L
        var i = hdr
        while (i + 5 <= block.size) {
            val ts = u32(block, i)
            val t = block[i + 4].toInt() and 0xFF
            if (ts in 946684800L..limit && t in 1..4) {
                out.add(SpecificCondition(ts, t))
            }
            i += 5
        }
        return out
    }

    /**
     * EF 0502 (події, kind = 0) та EF 0503 (несправності, kind = 1).
     * Записи по 24 Б; кількість слотів залежить від покоління/груп (Gen1 події: 6 × 12,
     * несправності: 2 × 24), тому читаємо весь блок і відкидаємо порожні слоти.
     * Перевірено на реальній картці (1152 Б = 48 × 24 без заголовка).
     */
    fun parseEventFaults(data: ByteArray, kind: Int): List<EventFaultRecord> {
        val fids = if (kind == 0) setOf(0x0502) else setOf(0x0503)
        val blocks = collectTlvBlocks(data, fids)
        if (blocks.isEmpty()) return emptyList()
        var best = emptyList<EventFaultRecord>()
        for ((type, block) in blocks) {
            val parsed = decodeEventFaultBlock(block, kind, gen2 = type == 0x02)
            if (parsed.size > best.size) best = parsed
        }
        return best.sortedBy { it.beginEpochSec }
    }

    private fun decodeEventFaultBlock(block: ByteArray, kind: Int, gen2: Boolean): List<EventFaultRecord> {
        val out = ArrayList<EventFaultRecord>()
        val hdr = when {
            block.size % 24 == 0 -> 0
            block.size >= 2 && (block.size - 2) % 24 == 0 -> 2
            else -> return out
        }
        val limit = System.currentTimeMillis() / 1000 + 172800L
        var i = hdr
        while (i + 24 <= block.size) {
            val type = block[i].toInt() and 0xFF
            val begin = u32(block, i + 1)
            val end = u32(block, i + 5)
            if (type !in 1..0xFE && begin !in 946684800L..limit) {
                i += 24
                continue
            }
            if (type in 1..0xFE && begin in 946684800L..limit) {
                val nat = block[i + 9].toInt() and 0xFF
                out.add(
                    EventFaultRecord(
                        kind, type, begin, end, nat,
                        nationNames[nat] ?: "", trimAscii(block, i + 11, 13)
                    )
                )
            }
            i += 24
        }
        return out
    }

    /**
     * EF 0505 Vehicles Used: 2 Б вказівник на найновіший запис + записи по 31 Б (Gen1)
     * або 48 Б (Gen2, + VIN 17 Б): [odoBegin:3][odoEnd:3][firstUse:4][lastUse:4][nation:1]
     * [verification:1][plate:13][extra:2][VIN:17?]. Записи йдуть блоками за ТЗ, тому після
     * читання сортуємо за firstUse і групуємо за бортовим номером. Перевірено на реальній картці.
     */
    fun parseVehicles(data: ByteArray): List<VehicleUse> {
        val blocks = collectTlvBlocks(data, setOf(0x0505))
        if (blocks.isEmpty()) return emptyList()
        var best = emptyList<VehicleUse>()
        for ((type, block) in blocks) {
            val parsed = decodeVehicleBlock(block, gen2 = type == 0x02)
            if (parsed.size > best.size) best = parsed
        }
        return groupVehicles(best)
    }

    private fun decodeVehicleBlock(block: ByteArray, gen2: Boolean): List<VehicleUse> {
        val recLen = if (gen2) 48 else 31
        val out = ArrayList<VehicleUse>()
        for (hdr in intArrayOf(2, 0)) {
            val body = block.size - hdr
            if (body < recLen || body % recLen != 0) continue
            val limit = System.currentTimeMillis() / 1000 + 172800L
            var i = hdr
            while (i + recLen <= block.size) {
                val odoBegin = be24(block, i)
                val odoEnd = be24(block, i + 3)
                val firstUse = u32(block, i + 6)
                val lastUse = u32(block, i + 10)
                val nat = block[i + 14].toInt() and 0xFF
                if (firstUse in 946684800L..limit && lastUse in firstUse..limit + 31536000L) {
                    val vin = if (gen2) trimAscii(block, i + 31, 17) else ""
                    out.add(
                        VehicleUse(
                            firstUse, lastUse, nat, nationNames[nat] ?: "",
                            trimAscii(block, i + 16, 13), vin, odoBegin,
                            if (odoEnd == 0xFFFFFF) -1 else odoEnd
                        )
                    )
                }
                i += recLen
            }
            if (out.isNotEmpty()) break
        }
        return out
    }

    /** Злиття записів одного ТЗ (кільцевий буфер містить по кілька рядків на ТЗ). */
    private fun groupVehicles(recs: List<VehicleUse>): List<VehicleUse> {
        if (recs.isEmpty()) return recs
        val sorted = recs.sortedBy { it.firstUseEpochSec }
        val out = ArrayList<VehicleUse>()
        var cur: VehicleUse? = null
        var curVin = ""
        var curEnd = -1
        fun flush() {
            cur?.let { out.add(it.copy(vin = curVin, odoEndKm = curEnd)) }
        }
        for (r in sorted) {
            val prev = cur
            if (prev == null || prev.plate != r.plate) {
                flush()
                cur = r
                curVin = r.vin
                curEnd = r.odoEndKm
            } else {
                cur = prev.copy(lastUseEpochSec = maxOf(prev.lastUseEpochSec, r.lastUseEpochSec))
                if (curVin.isEmpty()) curVin = r.vin
                curEnd = r.odoEndKm
            }
        }
        flush()
        return out.sortedBy { it.lastUseEpochSec }
    }

    private fun be24(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 16) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            (data[offset + 2].toInt() and 0xFF)

    private fun trimAscii(data: ByteArray, offset: Int, len: Int): String {
        val sb = StringBuilder(len)
        for (k in offset until offset + len) {
            val v = data[k].toInt() and 0xFF
            if (v in 0x20..0x7E) sb.append(v.toChar())
        }
        return sb.toString().trim().ifEmpty { "" }
    }

    /** NationNumeric → короткий код країни (Reg. 2016/799, Appendix 2). */
    val nationNames: Map<Int, String> = mapOf(
        0x01 to "A", 0x02 to "AL", 0x03 to "ARM", 0x04 to "AND", 0x05 to "AZ",
        0x06 to "B", 0x07 to "BG", 0x08 to "BIH", 0x09 to "BY", 0x0A to "CH",
        0x0B to "CY", 0x0C to "CZ", 0x0D to "D", 0x0E to "DK", 0x0F to "E",
        0x10 to "EST", 0x11 to "F", 0x12 to "FIN", 0x13 to "FL", 0x14 to "FR",
        0x15 to "UK", 0x16 to "GE", 0x17 to "GR", 0x18 to "H", 0x19 to "HR",
        0x1A to "I", 0x1B to "IRL", 0x1C to "IS", 0x1D to "KZ", 0x1E to "L",
        0x1F to "LT", 0x20 to "LV", 0x21 to "M", 0x22 to "MC", 0x23 to "MD",
        0x24 to "MK", 0x25 to "N", 0x26 to "NL", 0x27 to "P", 0x28 to "PL",
        0x29 to "RO", 0x2A to "RSM", 0x2B to "RUS", 0x2C to "S", 0x2D to "SK",
        0x2E to "SLO", 0x2F to "TM", 0x30 to "TR", 0x31 to "UA", 0x32 to "V",
        0x33 to "YU", 0xFD to "UA"
    )

    /**
     * EF 0504: кільцевий буфер денних записів. Йдемо від найновішого запису назад
     * через довжини записів (кожен запис містить довжину попереднього), як у еталонних парсерів.
     */
    fun parseDailyActivities(ef: ByteArray, readTimeSec: Long = 0L): List<DailyActivity> {
        val result = ArrayList<DailyActivity>()
        if (ef.size < 12) return result
        val buf = ef.copyOfRange(4, ef.size)
        if (buf.size < 12) return result

        val newestPtr = be16(ef, 2)
        val oldestPtr = be16(ef, 0)
        var pos = when {
            newestPtr in 0..(buf.size - 12) -> newestPtr
            oldestPtr in 0..(buf.size - 12) -> oldestPtr
            else -> 0
        }

        val seen = HashSet<Int>()
        var guard = 0
        while (guard++ < 400) {
            if (pos < 0 || pos + 12 > buf.size) break
            if (!seen.add(pos)) break
            val prevLen = be16(buf, pos)
            val currLen = be16(buf, pos + 2)
            if (currLen < 12 || currLen > 8192 || pos + currLen > buf.size) break
            val dateSec = u32(buf, pos + 4)
            val distanceKm = be16(buf, pos + 10)
            // dsUiFix45: «незавершена» — лише доба, що збігається зі сьогоднішньою локальною датою.
            // Найпізніший запис не підходить: після півночі це вчорашня ЗАВЕРШЕНА доба, і заливання
            // її хвоста «немає даних» стерло б реальний вечірній відпочинок (62:11, спліти 3+9).
            // dsUiFix48: орієнтир - доба МОМЕНТУ ЗЧИТУВАННЯ (readTimeSec), а не сьогоднішня дата:
            // збережену картку перечитують щодня, і «сьогоднішня дата» перестає збігатися
            // з добою зчитування - фантомний хвіст (домальована до півночі активність) повертався.
            val daily = buildDaily(dateSec, distanceKm, buf, pos + 12, currLen - 12,
                recordDayKey(dateSec) == readDayKey(readTimeSec)) ?: break
            result.add(daily)
            if (prevLen <= 0 || prevLen > buf.size) break
            pos -= prevLen
            if (pos < 0) pos += buf.size // перехід через край кільцевого буфера
        }
        result.reverse() // від найдавнішого до найновішого
        return result
    }

    /** dsUiFix45: ключ доби (yyyyMMdd) локальної дати пристрою. */
    private fun todayKey(): Int {
        val cal = Calendar.getInstance()
        return cal.get(Calendar.YEAR) * 10000 + (cal.get(Calendar.MONTH) + 1) * 100 + cal.get(Calendar.DAY_OF_MONTH)
    }

    /** dsUiFix48: ключ доби моменту зчитування; 0/невідомо -> стара поведінка (сьогоднішня доба). */
    private fun readDayKey(readTimeSec: Long): Int {
        if (readTimeSec <= 0L) return todayKey()
        val cal = Calendar.getInstance()
        cal.timeInMillis = readTimeSec * 1000L
        return cal.get(Calendar.YEAR) * 10000 + (cal.get(Calendar.MONTH) + 1) * 100 + cal.get(Calendar.DAY_OF_MONTH)
    }

    /** dsUiFix45: ключ доби (yyyyMMdd) запису за його UTC-міткою (локальна дата пристрою). */
    private fun recordDayKey(dateSec: Long): Int {
        val cal = Calendar.getInstance()
        cal.timeInMillis = dateSec * 1000
        return cal.get(Calendar.YEAR) * 10000 + (cal.get(Calendar.MONTH) + 1) * 100 + cal.get(Calendar.DAY_OF_MONTH)
    }

    /** Розшифровує один денний запис: дату, пробіг і хвилинну шкалу активності. */
    private fun buildDaily(
        dateSec: Long,
        distanceKm: Int,
        buf: ByteArray,
        offset: Int,
        bytesLen: Int,
        ongoingDay: Boolean = false
    ): DailyActivity? {
        if (dateSec < 631152000L || dateSec > System.currentTimeMillis() / 1000 + 172800L) return null
        val cal = Calendar.getInstance()
        cal.timeInMillis = dateSec * 1000

        val timeline = IntArray(1440) { -1 }
        val wordCount = bytesLen / 2
        if (wordCount <= 0) return null

        var prevMinute = 0
        var prevType = 0
        var prevNoCard = false
        var prevIsChange = false
        var manual = 0
        for (w in 0 until wordCount) {
            val v = be16(buf, offset + w * 2)
            // Біт 13: 1 = картка не була вставлена, дані за цей період невідомі (ст. 8)
            val noCard = ((v shr 13) and 0x01) == 1
            val type = (v shr 11) and 0x03
            val minute = (v and 0x07FF).coerceAtMost(1440)
            if (w == 0) {
                // Перше слово — статус на 00:00.
                prevType = type
                prevNoCard = noCard
                prevMinute = minute
                continue
            }
            var m = if (minute < prevMinute) prevMinute else minute
            // Хвилини без картки, обмежені словами-змінами (не початковим статусом дня),
            // — це внесені вручну дані, а не «невідомо».
            val value = when {
                !prevNoCard -> prevType
                prevIsChange -> { manual += (m - prevMinute).coerceAtLeast(0); prevType }
                else -> -1
            }
            while (prevMinute < m) {
                if (prevMinute in 0..1439) timeline[prevMinute] = value
                prevMinute++
            }
            prevType = type
            prevNoCard = noCard
            prevIsChange = true
        }
        // Остання зміна діє до півночі.
        // dsUiFix45: для поточної (незавершеної) доби хвість після останнього запису = «немає даних»,
        // щоб не домальовувати активність до півночі — інакше незавершена зміна (напр., «водіння з 09:27»)
        // виглядає як доба безперервної роботи, і день помилково фарбується червоним.
        var m = prevMinute
        if (!ongoingDay) {
            val tailValue = when {
                !prevNoCard -> prevType
                prevIsChange -> { manual += (1440 - prevMinute).coerceAtLeast(0); prevType }
                else -> -1
            }
            while (m < 1440) {
                if (timeline[m] == -1) timeline[m] = tailValue
                m++
            }
        }

        var driving = 0; var available = 0; var work = 0; var rest = 0
        for (t in timeline) when (t) {
            3 -> driving++; 1 -> available++; 2 -> work++; 0 -> rest++
        }
        return DailyActivity(
            day = cal.get(Calendar.DAY_OF_MONTH),
            month = cal.get(Calendar.MONTH) + 1,
            year = cal.get(Calendar.YEAR),
            drivingMinutes = driving,
            availableMinutes = available,
            workMinutes = work,
            restMinutes = rest,
            distanceKm = distanceKm,
            timeline = timeline,
            manualMinutes = manual
        )
    }

    /** Найсвіжіший запис дня (найбільша дата, не пізніше сьогодні). */
    fun latestDaily(dailies: List<DailyActivity>): DailyActivity? {
        if (dailies.isEmpty()) return null
        val cal = Calendar.getInstance()
        val today = cal.get(Calendar.YEAR) * 10000 + (cal.get(Calendar.MONTH) + 1) * 100 + cal.get(Calendar.DAY_OF_MONTH)
        return dailies.maxByOrNull { d ->
            val v = d.year * 10000 + d.month * 100 + d.day
            if (v <= today) v else 0
        }
    }

    private fun decodeName(data: ByteArray, offset: Int, length: Int): String? {
        var end = offset + length
        // Обрізаємо хвостові 0x00 / 0x20.
        while (end > offset && (data[end - 1] == 0x00.toByte() || data[end - 1] == 0x20.toByte())) end--
        if (end == offset) return null
        val hasCyrillic = (offset until end).any { k ->
            val v = data[k].toInt() and 0xFF
            v in 0xC0..0xFF || v in 0xA8..0xA9
        }
        val charset = if (hasCyrillic) charset("windows-1251") else Charsets.ISO_8859_1
        return String(data, offset, end - offset, charset).trim().ifEmpty { null }
    }

    /** Текст правдоподібний, якщо складається переважно з літер (відсіює бинарний сміття). */
    private fun plausibleText(s: String): Boolean {
        if (s.length < 2) return false
        val letters = s.count { it.isLetter() }
        return letters >= 2 && letters * 3 >= s.length * 2
    }

    /** TimeReal: 4 Б unix-time (BE). */
    private fun epochSec(data: ByteArray, offset: Int): Long = u32(data, offset)

    private fun u32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)

    private fun be16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
}
