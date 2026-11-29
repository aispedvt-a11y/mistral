package com.mistral.tacho.tacho

import java.util.concurrent.TimeUnit

object DrivingTimeCalculator {

    data class Remaining(
        val dailyDrivingLeftMinutes: Int,
        val weeklyDrivingLeftMinutes: Int,
        val untilBreakMinutes: Int,
        val untilDailyRestMinutes: Int
    )

    const val DAILY_DRIVING_LIMIT_MIN = 9 * 60
    const val DAILY_DRIVING_MAX_MIN = 10 * 60
    const val WEEKLY_DRIVING_LIMIT_MIN = 56 * 60
    const val TWO_WEEK_DRIVING_LIMIT_MIN = 90 * 60
    const val CONTINUOUS_DRIVE_LIMIT_MIN = 4 * 60 + 30
    const val BREAK_DURATION_MIN = 45
    const val DAILY_REST_LIMIT_MIN = 11 * 60
    const val REDUCED_DAILY_REST_MIN = 9 * 60
    const val DAILY_WORK_SPAN_MIN = 13 * 60
    const val DAILY_WORK_SPAN_MAX_MIN = 15 * 60

    fun remaining(
        dailyDrivingSoFarMinutes: Int,
        weeklyDrivingSoFarMinutes: Int,
        minutesSinceLastBreak: Int,
        spanMinutes: Int
    ): Remaining = Remaining(
        dailyDrivingLeftMinutes = (DAILY_DRIVING_LIMIT_MIN - dailyDrivingSoFarMinutes).coerceAtLeast(0),
        weeklyDrivingLeftMinutes = (WEEKLY_DRIVING_LIMIT_MIN - weeklyDrivingSoFarMinutes).coerceAtLeast(0),
        untilBreakMinutes = (CONTINUOUS_DRIVE_LIMIT_MIN - minutesSinceLastBreak).coerceAtLeast(0),
        untilDailyRestMinutes = (DAILY_WORK_SPAN_MIN - spanMinutes).coerceAtLeast(0)
    )

    fun formatMinutes(minutes: Int): String {
        if (minutes >= 24 * 60) {
            val days = minutes / (24 * 60)
            val hours = (minutes % (24 * 60)) / 60
            return "%d д %d год".format(days, hours)
        }
        return "%d год %02d хв".format(minutes / 60, minutes % 60)
    }

    fun minutesOf(ms: Long): Int = TimeUnit.MILLISECONDS.toMinutes(ms).toInt()
}
