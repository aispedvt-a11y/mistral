package com.mistral.tacho

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Перевірка оновлень і завантаження нового APK з гілки доставлення.
 * Порівнюємо ETag (sha блоба) з тим, що бачили минулого разу.
 * dsUiFix42: при першій перевірці звіряємо мітку релізу з часом ВСТАНОВЛЕННЯ APK
 * (lastUpdateTime), інакше свіжий реліз «поглинається» першим запуском.
 */
object AppUpdater {
    const val APK_URL =
        "https://github.com/aispedvt-a11y/AIsped-taho/releases/download/latest/app-debug.apk"

    private const val RELEASE_API =
        "https://api.github.com/repos/aispedvt-a11y/AIsped-taho/releases/tags/latest"

    private const val PREFS = "app_update"
    private const val KEY_ETAG = "latest_etag"
    private const val KEY_OFFERED = "offered_etag"

    fun knownETag(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ETAG, null)

    fun saveKnownETag(context: Context, etag: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ETAG, etag).apply()
    }

    /** dsUiFix42: реліз, для якого оновлення вже пропонували (щоб не качати повторно). */
    fun offeredETag(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_OFFERED, null)

    fun saveOfferedETag(context: Context, etag: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_OFFERED, etag).apply()
    }

    /** dsUiFix42: час встановлення поточного APK (epoch мс), або null якщо невідомо. */
    fun installedAt(context: Context): Long? = try {
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    } catch (_: Exception) {
        null
    }

    /** dsUiFix42: ISO-мітку релізу ("2026-12-07T22:44:17Z") → epoch мс, або null. */
    fun releaseEpochMs(iso: String): Long? = try {
        java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.parse(iso)?.time
    } catch (_: Exception) {
        null
    }

    /**
     * Токен свіжого APK (asset updated_at з GitHub API) або null.
     * API не редіректить — на відміну від HEAD releases/download, який ламав перевірку.
     */
    suspend fun latestETag(): String? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "MistralTacho")
            }
            if (conn.responseCode == 200) {
                val body = conn.inputStream.use { it.readBytes().decodeToString() }
                Regex("\"updated_at\"\\s*:\\s*\"([^\"]+)\"").findAll(body)
                    .mapNotNull { it.groupValues.getOrNull(1) }
                    .maxOrNull()
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    fun updateAvailable(context: Context, latest: String?): Boolean =
        latest != null && latest != knownETag(context)

    suspend fun enqueueDownload(context: Context): Long = withContext(Dispatchers.IO) {
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val req = DownloadManager.Request(Uri.parse(APK_URL)).apply {
            setTitle("Mistral Tacho — нова версія")
            setDescription("Оновлення застосунку")
            setMimeType("application/vnd.android.package-archive")
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "mistral-tacho-update.apk")
            setAllowedOverMetered(true)
        }
        dm.enqueue(req)
    }

    /** Чекає завершення завантаження; повертає content:// URI або null. */
    suspend fun awaitDownload(context: Context, id: Long): Uri? = withContext(Dispatchers.IO) {
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        repeat(600) {
            val q = DownloadManager.Query().setFilterById(id)
            dm.query(q)?.use { c ->
                if (c.moveToFirst()) {
                    when (c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                        DownloadManager.STATUS_SUCCESSFUL -> return@withContext dm.getUriForDownloadedFile(id)
                        DownloadManager.STATUS_FAILED -> return@withContext null
                    }
                }
            }
            Thread.sleep(1_000)
        }
        null
    }

    fun installIntent(uri: Uri): Intent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
        setDataAndType(uri, "application/vnd.android.package-archive")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
