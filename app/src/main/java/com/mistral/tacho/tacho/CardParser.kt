package com.mistral.tacho.tacho

import java.util.Calendar

/**
 * Парсер .ddd (злитий payload зчитування картки) за Регламентом (ЄС) 2016/799.
 *
 * Структура .ddd: послідовність елементарних файлів [FID:2][LEN:2][дані:LEN] (big endian).
 * Ключові EF (Додаток 1):
 *  - 0x0002 EF Identification: cardHolderName (Прізвище 36 + Ім'я 36), мова (2)
 *  - 0x0520 EF Driving Licence Info: орган видачі (36), нація (1), номер (13)
 *  - 0x0521 EF Card Downloading: час останнього зчитування (TimeReal, 5 Б)
 *  - 0x0504 EF Driver Activity Data: добові записи активності (28 днів)
 *
 * Добовий запис: Datef (2 Б) + послідовність activityChangeInfo (1 Б):
 *  - bit7=1: новий сегмент — тип = біти 4-5 (0 відпочинок, 1 доступний, 2 робота, 3 водіння),
 *    тривалість = ((біт6 << 4 | біти 0-3) + 1) слотів по 2 хв;
 *  - bit7=0: продовження — тривалість = біти 0-6 слотів по 2 хв.
 */
object CardParser {

    const val FID_IDENTIFICATION = 0x0002
    const val FID_DRIVING_LICENCE = 0x0520
    const val FID_CARD_DOWNLOADING = 0x0521
    const val FID_DRIVER_ACTIVITY = 0x0504

    data class DailyActivity(
        val day: Int,
        val month: Int,
        val year: Int,
        val drivingMinutes: Int,
        val availableMinutes: Int,
        val workMinutes: Int,
        val restMinutes: Int,
        /** 1440 хвилин: 0 відпочинок, 1 доступний, 2 робота, 3 водіння, -1 немає даних. */
        val timeline: IntArray
    )

    data class CardInfo(
        val holderSurname: String?,
        val holderFirstNames: String?,
        val licenceAuthority: String?,
        val lastDownloadEpochSec: Long?,
        val dailyActivities: List<DailyActivity>,
        val fileCount: Int
    ) {
        val fullName: String?
            get() = listOfNotNull(holderFirstNames, holderSurname)
                .filter { it.isNotBlank() }
                .joinToString(" ")
                .ifBlank { null }
    }

    /** Розрізає злитий payload на EF-файли з повторною синхронізацією при збоях. */
    fun splitFiles(data: ByteArray): Map<Int, ByteArray> {
        val files = HashMap<Int, ByteArray>()
        var i = 0
        var resyncs = 0
        while (i + 4 <= data.size) {
            val fid = be16(data, i)
            val len = be16(data, i + 2)
            if (len > 0 && i + 4 + len <= data.size && isPlausibleFid(fid)) {
                files[fid] = data.copyOfRange(i + 4, i + 4 + len)
                i += 4 + len
            } else {
                i += 1
                resyncs++
                if (resyncs > data.size) break
            }
        }
        return files
    }

    private fun isPlausibleFid(fid: Int): Boolean = when (fid) {
        0x0002, 0x0501, 0x0502, 0x0503, 0x0504, 0x0505, 0x0506, 0x0507,
        0x0508, 0x0509, 0x0520, 0x0521, 0x0522, 0x0523 -> true
        else -> false
    }

    fun parse(data: ByteArray): CardInfo {
        val files = splitFiles(data)
        var surname: String? = null
        var firstNames: String? = null
        var authority: String? = null
        var lastDownload: Long? = null

        files[FID_IDENTIFICATION]?.let { ef ->
            if (ef.size >= 72) {
                surname = decodeName(ef, 0, 36)
                firstNames = decodeName(ef, 36, 36)
            }
        }
        files[FID_DRIVING_LICENCE]?.let { ef ->
            // Нація (1) + номер (13) + орган видачі (36).
            if (ef.size >= 50) {
                authority = decodeName(ef, 14, 36)
            }
        }
        files[FID_CARD_DOWNLOADING]?.let { ef ->
            if (ef.size >= 5) {
                lastDownload = epochSec(ef, 0)
            }
        }
        val dailies = files[FID_DRIVER_ACTIVITY]?.let { parseDailyActivities(it) } ?: emptyList()
        return CardInfo(surname, firstNames, authority, lastDownload, dailies, files.size)
    }

    /** Добові записи EF 0504: [Datef 2Б][активність до покриття 1440 хв] × N. */
    fun parseDailyActivities(ef: ByteArray): List<DailyActivity> {
        val result = ArrayList<DailyActivity>()
        var i = 0
        while (i + 2 <= ef.size && result.size < 40) {
            val day = ((ef[i].toInt() shr 3) and 0x1F)
            val month = (((ef[i].toInt() and 0x07) shl 1) or ((ef[i + 1].toInt() shr 7) and 0x01))
            val year = 1985 + (ef[i + 1].toInt() and 0x7F)
            if (day !in 1..31 || month !in 1..12 || year !in 1985..2127) break
            i += 2

            val timeline = IntArray(1440) { -1 }
            var minute = 0
            var segments = 0
            while (minute < 1440 && i < ef.size && segments < 1000) {
                val b = ef[i].toInt() and 0xFF
                i++
                segments++
                val newActivity: Boolean
                val type: Int
                val slots: Int
                if (b and 0x80 != 0) {
                    newActivity = true
                    type = (b shr 4) and 0x03
                    slots = (((b and 0x40) shr 3) or (b and 0x0F)) + 1
                } else {
                    newActivity = false
                    type = -1
                    slots = b and 0x7F
                    if (slots == 0) break // вирівнювальний байт — кінець добового запису
                }
                val minutes = slots * 2
                repeat(minutes) {
                    if (minute < 1440) {
                        val t = if (newActivity) type
                            else if (minute > 0) timeline[minute - 1] else 0
                        timeline[minute++] = t.coerceIn(0, 3)
                    }
                }
            }
            var driving = 0; var available = 0; var work = 0; var rest = 0
            for (t in timeline) when (t) {
                3 -> driving++; 1 -> available++; 2 -> work++; 0 -> rest++
            }
            result.add(DailyActivity(day, month, year, driving, available, work, rest, timeline))
        }
        return result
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
            v in 0xC0..0xFF || v in 0xA8..0xA9 || v in 0xE0..0xFF
        }
        val charset = if (hasCyrillic) charset("windows-1251") else Charsets.ISO_8859_1
        return String(data, offset, end - offset, charset).trim()
    }

    /** TimeReal: 4 Б unix-time (BE) + 1 Б зсув. */
    private fun epochSec(data: ByteArray, offset: Int): Long {
        val t = ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)
        return t
    }

    private fun be16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
}
