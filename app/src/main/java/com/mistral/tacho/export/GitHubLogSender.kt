package com.mistral.tacho.export

import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Автоматичне надсилання логів у репозиторій (файл logs/latest.log на гілці main)
 * через GitHub Contents API. Потрібен токен з правом Contents: Read and write.
 */
object GitHubLogSender {

    private const val REPO = "aispedvt-a11y/mistral"
    private const val PATH = "logs/latest.log"
    private const val BRANCH = "main"

    /** Надсилає лог, повертає повідомлення про результат. Кидає виключення з описом помилки. */
    fun send(token: String, content: String): String {
        if (token.isBlank()) throw IllegalStateException("Токен GitHub не задано")
        val encoded = Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

        // Поточний sha файлу (для оновлення); null = файл ще не існує.
        var sha: String? = null
        try {
            val getResponse = request(
                method = "GET",
                url = "https://api.github.com/repos/$REPO/contents/$PATH?ref=$BRANCH",
                token = token,
                body = null
            )
            if (getResponse.code == 200) {
                sha = JSONObject(getResponse.body).optString("sha", null)
            }
        } catch (_: Exception) {
            // Файл може не існувати — це нормально.
        }

        val payload = JSONObject().apply {
            put(
                "message",
                "Auto log upload " + java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                    .format(java.util.Date())
            )
            put("content", encoded)
            put("branch", BRANCH)
            sha?.let { put("sha", it) }
        }

        val putResponse = request(
            method = "PUT",
            url = "https://api.github.com/repos/$REPO/contents/$PATH",
            token = token,
            body = payload.toString().toByteArray(Charsets.UTF_8)
        )
        if (putResponse.code !in 200..299) {
            throw IllegalStateException(
                "GitHub HTTP ${putResponse.code}: ${putResponse.body.take(300)}"
            )
        }
        return "$REPO/$PATH (оновлено)"
    }

    private data class Response(val code: Int, val body: String)

    private fun request(method: String, url: String, token: String, body: ByteArray?): Response {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body) }
            }
            val stream = if (connection.responseCode in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }
            val bytes = ByteArrayOutputStream().also { out -> stream?.use { it.copyTo(out) } }.toByteArray()
            return Response(connection.responseCode, String(bytes, Charsets.UTF_8))
        } finally {
            connection.disconnect()
        }
    }
}
