package com.mistral.tacho

/**
 * Спільний процесний лог: усі екрани і BLE-рівень пишуть сюди,
 * вивантажується в logs/latest.log завжди повністю. Раніше кожна Activity
 * перезаписувала link.logger і частина RX-рядків губилася.
 */
object AppLog {
    private const val MAX_LINES = 4000
    private val lines = ArrayDeque<String>()

    @Synchronized
    fun log(message: String) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())
        lines.addLast("[" + stamp + "] " + message)
        while (lines.size > MAX_LINES) lines.removeFirst()
    }

    @Synchronized
    fun dump(): String {
        val sb = StringBuilder()
        for (l in lines) {
            sb.append(l).append('\n')
        }
        return sb.toString()
    }

    @Synchronized
    fun clear() = lines.clear()
}
