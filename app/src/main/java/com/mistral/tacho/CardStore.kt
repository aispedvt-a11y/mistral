package com.mistral.tacho

import android.content.Context
import com.mistral.tacho.tacho.CardParser
import java.io.File

/**
 * Єдине середовище даних картки водія: одна копія .ddd, яку заповнює і зчитування
 * з тахографа, і імпорт із файлу; зберігається на диску, тому вкладка «Стан водія»
 * показує повну аналітику одразу після відкриття.
 */
object CardStore {
    /** Остання розібрана картка (у пам'яті). */
    var info: CardParser.CardInfo? = null

    private const val FILE_NAME = "last_card.ddd"
    private const val PARTIAL_NAME = "last_card.ddd.partial"

    /**
     * Часткові дані після обриву передачі — окремий файл, щоб не
     * перезаписувати останню ПОВНУ картку.
     */
    fun savePartial(context: Context, bytes: ByteArray) {
        try {
            File(context.filesDir, PARTIAL_NAME).writeBytes(bytes)
        } catch (_: Exception) {
        }
    }

    /** Чи є вже збережена повна картка від попереднього зчитування. */
    fun hasSavedCard(context: Context): Boolean {
        return try {
            val f = File(context.filesDir, FILE_NAME)
            f.exists() && f.length() > 0
        } catch (_: Exception) {
            false
        }
    }

    /** Час останнього збереження повної картки (epoch ms) або null, якщо файлу немає. */
    fun lastSavedAt(context: Context): Long? {
        return try {
            val f = File(context.filesDir, FILE_NAME)
            if (f.exists() && f.length() > 0) f.lastModified() else null
        } catch (_: Exception) {
            null
        }
    }

    /** dsUiFix48: epoch-секунди моменту зчитування збереженої картки (для parse). */
    fun savedReadTimeSec(context: Context): Long = try {
        val f = File(context.filesDir, FILE_NAME)
        if (f.exists() && f.length() > 0) f.lastModified() / 1000L else 0L
    } catch (_: Exception) {
        0L
    }

    /** Зберегти сирі байти .ddd у внутрішню пам'ять застосунку. */
    fun save(context: Context, bytes: ByteArray) {
        try {
            File(context.filesDir, FILE_NAME).writeBytes(bytes)
        } catch (_: Exception) {
            // Сховище недоступне — не критично, дані лишаться в пам'яті.
        }
    }

    /** Сирі байти останньої повної картки (.ddd) — для експорту. */
    fun rawBytes(context: Context): ByteArray? {
        return try {
            val f = File(context.filesDir, FILE_NAME)
            if (f.exists() && f.length() > 0) f.readBytes() else null
        } catch (_: Exception) {
            null
        }
    }

    /** Відновити картку з диска при відкритті вкладки. */
    fun load(context: Context) {
        try {
            val f = File(context.filesDir, FILE_NAME)
            if (f.exists() && f.length() > 0) {
                // dsUiFix48: час зчитування = час запису файлу; інакше наступного дня
                // «незавершена» доба зчитування знову домальовувалась до півночі (dsUiFix45).
                info = CardParser.parse(f.readBytes(), savedReadTimeSec(context))
            }
        } catch (_: Exception) {
            // Пошкоджений/несумісний файл — ігноруємо, показуємо стан «не зчитано».
        }
    }
}
