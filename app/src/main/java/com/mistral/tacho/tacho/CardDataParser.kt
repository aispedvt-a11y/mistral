package com.mistral.tacho.tacho

object CardDataParser {

    enum class Activity(val label: String) {
        REST("Відпочинок"),
        AVAILABILITY("Доступність"),
        WORK("Інша робота"),
        DRIVING("Керування"),
        UNKNOWN("Невідомо")
    }

    data class Parsed(
        val cardNumber: String,
        val holderName: String,
        val cardValidUntil: String,
        val currentActivity: Activity,
        val dailyDrivingMinutes: Int
    )

    fun parse(files: Map<Int, ByteArray>): Parsed {
        val id = files[0x0521] ?: ByteArray(0)
        val usage = files[0x0523] ?: ByteArray(0)
        val days = files[0x0527] ?: ByteArray(0)

        return Parsed(
            cardNumber = extractAscii(id, 2, 20),
            holderName = extractHolderName(id),
            cardValidUntil = extractDatef(id, 32),
            currentActivity = parseCurrentActivity(usage),
            dailyDrivingMinutes = parseDailyDriving(days)
        )
    }

    private fun extractAscii(data: ByteArray, from: Int, to: Int): String {
        if (data.size < to) return "—"
        val sb = StringBuilder()
        for (i in from until to) {
            val b = data[i].toInt() and 0xFF
            if (b == 0x00 || b == 0x20 || b == 0xFF) {
                if (sb.isNotEmpty()) break
                continue
            }
            sb.append(b.toChar())
        }
        return sb.toString().trim().ifEmpty { "—" }
    }

    private fun extractHolderName(id: ByteArray): String {
        if (id.size < 3 * RECORD_IDENTIFICATION) return "—"
        val first = extractAscii(id, RECORD_IDENTIFICATION, RECORD_IDENTIFICATION + 36)
        val second = extractAscii(id, 2 * RECORD_IDENTIFICATION, 2 * RECORD_IDENTIFICATION + 36)
        return listOf(first, second).filter { it != "—" }.joinToString(" ").ifEmpty { "—" }
    }

    private fun extractDatef(data: ByteArray, from: Int): String {
        if (data.size < from + 4) return "—"
        val y = ((data[from].toInt() and 0xFF) shl 8) or (data[from + 1].toInt() and 0xFF)
        val m = data[from + 2].toInt() and 0xFF
        val d = data[from + 3].toInt() and 0xFF
        return if (y in 1980..2100 && m in 1..12 && d in 1..31) "%04d-%02d-%02d".format(y, m, d) else "—"
    }

    fun parseCurrentActivity(usage: ByteArray): Activity {
        if (usage.isEmpty()) return Activity.UNKNOWN
        val v = usage[0].toInt() and 0xFF
        return if (v in 0..3) Activity.entries[v] else Activity.UNKNOWN
    }

    private fun parseDailyDriving(days: ByteArray): Int {
        val recordSize = 24
        var total = 0
        var offset = 0
        while (offset + recordSize <= days.size) {
            val km = ((days[offset + 6].toInt() and 0xFF) shl 24) or
                ((days[offset + 7].toInt() and 0xFF) shl 16) or
                ((days[offset + 8].toInt() and 0xFF) shl 8) or
                (days[offset + 9].toInt() and 0xFF)
            if (km > 0) total += km / 60
            offset += recordSize
        }
        return total
    }

    const val RECORD_IDENTIFICATION = 40
}
