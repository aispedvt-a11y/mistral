package com.mistral.tacho.tacho

/**
 * UDS-допоміжні засоби для LIVE-сесії через сервіс Diagnostics.
 * Байт-коди взяті з польового перевіреного еталона (TachoCommand):
 * TesterPresent 3E 00, ReadDataByIdentifier 22 DID, RHMI DIDs F9xx.
 */
object Uds {

    /** RHMI-ідентифікатори даних (DID). */
    object Dids {
        const val TACHOGRAPH_VEHICLE_SPEED = 0xF902
        const val DRIVER_1_WORKING_STATE = 0xF903
        const val DRIVER_1_CONTINUOUS_DRIVING = 0xF923
        const val DRIVER_1_CUMULATIVE_BREAK = 0xF925
        const val DRIVER_1_CURRENT_DAILY_DRIVING = 0xF99A
        const val DRIVER_1_CURRENT_WEEKLY_DRIVING = 0xF99B
    }

    fun testerPresent(): ByteArray = byteArrayOf(0x3E, 0x00)

    fun readDid(did: Int): ByteArray =
        byteArrayOf(0x22, ((did shr 8) and 0xFF).toByte(), (did and 0xFF).toByte())

    /** Перевірка, що UDS-відповідність відповідає запиту (правила еталона). */
    fun matchesResponse(response: ByteArray, request: ByteArray): Boolean {
        if (response.isEmpty() || request.isEmpty()) return false
        val r = response.map { it.toInt() and 0xFF }
        val q = request.map { it.toInt() and 0xFF }
        val sid = q[0]
        if (r[0] == 0x7F) return r.size > 1 && r[1] == sid
        return when (sid) {
            0x22 -> r[0] == 0x62 && r.size > 2 && r[1] == q[1] && r[2] == q[2]
            0x31 -> r[0] == 0x71 && r.size > 3 && r[1] == q[1] && r[2] == q[2] && r[3] == q[3]
            0x3E -> r[0] == 0x7E && r.size > 1 && r[1] == q[1]
            0x10 -> r[0] == 0x50 && r.size > 1 && r[1] == q[1]
            else -> r[0] == ((sid + 0x40) and 0xFF)
        }
    }

    data class SpeedCheck(val valid: Boolean, val stationary: Boolean, val payload: List<Int>)

    /**
     * Відповідь на READ DID F902 (сирий UDS, без ITS-заголовка):
     * [62 F9 02 hi lo], 00 00 = стоїть. Швидкість у 1/256 км/год.
     */
    fun classifySpeed(response: ByteArray): SpeedCheck {
        val b = response.map { it.toInt() and 0xFF }
        if (b.size < 5 || b[0] != 0x62 || b[1] != 0xF9 || b[2] != 0x02) {
            return SpeedCheck(valid = false, stationary = false, payload = emptyList())
        }
        val payload = b.drop(3)
        return SpeedCheck(
            valid = payload.size == 2,
            stationary = payload.size == 2 && payload[0] == 0x00 && payload[1] == 0x00,
            payload = payload
        )
    }

    /** Швидкість з 2-байтового payload у 1/256 км/год. */
    fun speedKmh(payload: List<Int>): Double {
        if (payload.size != 2) return 0.0
        val raw = ((payload[0] and 0xFF) shl 8) or (payload[1] and 0xFF)
        return raw / 256.0
    }

    data class WorkingState(val valid: Boolean, val activity: String, val code: Int)

    /** Відповідь на READ DID F903 (сирий UDS): [62 F9 03 state], нижні 3 біти — режим. */
    fun parseWorkingState(response: ByteArray): WorkingState {
        val b = response.map { it.toInt() and 0xFF }
        if (b.size < 4 || b[0] != 0x62 || b[1] != 0xF9 || b[2] != 0x03) {
            return WorkingState(valid = false, activity = "unknown", code = -1)
        }
        val stateByte = b[3]
        if ((stateByte and 0xF8) != 0) return WorkingState(valid = false, activity = "unknown", code = -1)
        val code = stateByte and 0x07
        val activity = when (code) {
            0 -> "rest"
            1 -> "available"
            2 -> "work"
            3 -> "drive"
            else -> "unknown"
        }
        return WorkingState(valid = code <= 3, activity = activity, code = code)
    }

    /** Відповідь на READ DID F9xx (сирий UDS, хвилини): [62 hi lo v_hi v_lo]. */
    fun parseMinutes(response: ByteArray, did: Int): Int? {
        val b = response.map { it.toInt() and 0xFF }
        val hi = (did shr 8) and 0xFF
        val lo = did and 0xFF
        if (b.size < 5 || b[0] != 0x62 || b[1] != hi || b[2] != lo) return null
        val raw = ((b[3] and 0xFF) shl 8) or (b[4] and 0xFF)
        if (raw > 64255) return null
        return raw
    }

    /** Людський підпис режиму роботи українською. */
    fun activityLabel(activity: String): String = when (activity) {
        "rest" -> "відпочинок"
        "available" -> "доступний"
        "work" -> "робота"
        "drive" -> "водіння"
        else -> "невідомо"
    }
}
