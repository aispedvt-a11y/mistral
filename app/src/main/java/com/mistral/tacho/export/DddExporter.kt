package com.mistral.tacho.export

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Зберігає зчитані дані картки (payload DDP-передачі) у файл .ddd
 * з офіційним європейським найменуванням:
 *   C_YYYYMMDD_HHMM_SURNAME_CARDNUM.DDD
 * Прізвище транслітерується кирилиця→латиниця, не-[A-Z0-9] символи викидаються.
 */
object DddExporter {

    private val cyrToLat = mapOf(
        'а' to "a", 'б' to "b", 'в' to "v", 'г' to "h", 'ґ' to "g", 'д' to "d", 'е' to "e",
        'є' to "ie", 'ж' to "zh", 'з' to "z", 'и' to "y", 'і' to "i", 'ї' to "i", 'й' to "i",
        'к' to "k", 'л' to "l", 'м' to "m", 'н' to "n", 'о' to "o", 'п' to "p", 'р' to "r",
        'с' to "s", 'т' to "t", 'у' to "u", 'ф' to "f", 'х' to "kh", 'ц' to "ts", 'ч' to "ch",
        'ш' to "sh", 'щ' to "shch", 'ь' to "", 'ю' to "iu", 'я' to "ia",
        'ы' to "y", 'э' to "e", 'ъ' to "", 'ё' to "e"
    )

    /** Прізвище → великими латиницями (наприклад, «Ковальчук» → KOVALCHUK). */
    fun transliterate(s: String): String {
        val sb = StringBuilder()
        for (ch in s.lowercase(Locale.US)) {
            when {
                cyrToLat.containsKey(ch) -> sb.append(cyrToLat[ch])
                ch in 'a'..'z' || ch in '0'..'9' -> sb.append(ch)
                else -> {}
            }
        }
        return sb.toString().uppercase(Locale.US).take(20)
    }

    /** Офіційне ім'я файлу: C_YYYYMMDD_HHMM_SURNAME_CARDNUM.DDD. */
    fun officialFileName(cardNumber: String?, surname: String?, at: Date = Date()): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(at)
        val sur = surname?.let { transliterate(it) }?.takeIf { it.isNotBlank() }
        val no = cardNumber
            ?.filter { it.isLetterOrDigit() }
            ?.uppercase(Locale.US)
            ?.takeIf { it.isNotEmpty() }
        return if (sur != null && no != null) "C_${stamp}_${sur}_${no}.ddd"
        else if (no != null) "C_${stamp}_X_${no}.ddd"
        else if (sur != null) "C_${stamp}_${sur}.ddd"
        else "driver_card_$stamp.ddd"
    }

    suspend fun save(
        context: Context,
        content: ByteArray,
        cardNumber: String? = null,
        surname: String? = null
    ): String {
        val fileName = officialFileName(cardNumber, surname)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Не вдалося створити файл у Downloads")
            resolver.openOutputStream(uri)?.use { it.write(content) }
                ?: throw IllegalStateException("Не вдалося відкрити потік запису")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return "Downloads/$fileName"
        } else {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            val file = File(dir, fileName)
            file.writeBytes(content)
            return file.absolutePath
        }
    }
}
