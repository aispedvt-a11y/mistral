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

/** Зберігає зчитані дані картки (payload DDP-передачі) у файл .ddd. */
object DddExporter {

    suspend fun save(context: Context, content: ByteArray, cardNumber: String? = null): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeNo = cardNumber?.filter { it.isLetterOrDigit() }?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
        val fileName = if (safeNo != null) "D_${safeNo}_$stamp.ddd" else "driver_card_$stamp.ddd"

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
