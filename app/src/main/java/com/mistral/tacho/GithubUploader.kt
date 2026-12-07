package com.mistral.tacho

import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Вивантаження діагностичних файлів (.ddd, лог) у ПРИВАТНИЙ репозиторій через GitHub Contents API.
 * dsUiFix41: дані діагностики йдуть в окрему гілку diag — main лишається чистим для сирців.
 * Гілку diag створено автоматично від HEAD main, якщо її ще немає.
 * Публічна тека не задіяна: файли доступні лише тим, хто має доступ до репозиторію (dsUiFix40).
 */
object GithubUploader {
    const val OWNER = "aispedvt-a11y"
    const val REPO = "mistral"
    const val BRANCH = "diag"

    private fun open(method: String, url: String, token: String?): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 15000
        conn.readTimeout = 60000
        if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        return conn
    }

    private fun sendBody(conn: HttpURLConnection, json: String) {
        conn.setRequestProperty("Content-Type", "application/json")
        conn.doOutput = true
        val body = json.toByteArray(Charsets.UTF_8)
        conn.setFixedLengthStreamingMode(body.size)
        conn.outputStream.use { it.write(body) }
    }

    private fun readError(conn: HttpURLConnection): String = try {
        conn.errorStream?.readBytes()?.toString(Charsets.UTF_8)?.take(300) ?: ""
    } catch (_: Exception) {
        ""
    }

    /**
     * Гілка diag має існувати до PUT contents (dsUiFix41): якщо її немає —
     * створюємо від HEAD main. 422 «already exists» вважаємо успіхом (гонка двох вивантажень).
     */
    private fun ensureBranch(token: String): String? {
        val probe = open("GET", "https://api.github.com/repos/$OWNER/$REPO/branches/$BRANCH", token)
        try {
            val code = probe.responseCode
            if (code in 200..299) return null
            if (code != 404) return "HTTP $code ${readError(probe)}"
        } finally {
            probe.disconnect()
        }
        val ref = open("GET", "https://api.github.com/repos/$OWNER/$REPO/git/ref/heads/main", token)
        val sha = try {
            if (ref.responseCode !in 200..299) return "HTTP ${ref.responseCode} ${readError(ref)}"
            JSONObject(ref.inputStream.readBytes().toString(Charsets.UTF_8))
                .getJSONObject("object").getString("sha")
        } finally {
            ref.disconnect()
        }
        val create = open("POST", "https://api.github.com/repos/$OWNER/$REPO/git/refs", token)
        try {
            sendBody(create, JSONObject().put("ref", "refs/heads/$BRANCH").put("sha", sha).toString())
            val code = create.responseCode
            if (code in 200..299 || code == 422) return null
            return "HTTP $code ${readError(create)}"
        } finally {
            create.disconnect()
        }
    }

    /**
     * PUT /repos/{owner}/{repo}/contents/{path} у гілку diag (dsUiFix41).
     * Повертає "OK" або короткий опис помилки (HTTP-код + уривок відповіді).
     */
    fun upload(token: String, path: String, bytes: ByteArray, message: String): String {
        val ensure = ensureBranch(token)
        if (ensure != null) return ensure
        val conn = open("PUT", "https://api.github.com/repos/$OWNER/$REPO/contents/$path", token)
        try {
            sendBody(
                conn,
                JSONObject()
                    .put("message", message)
                    .put("branch", BRANCH)
                    .put("content", Base64.encodeToString(bytes, Base64.NO_WRAP))
                    .toString()
            )
            val code = conn.responseCode
            if (code in 200..299) return "OK"
            return "HTTP $code ${readError(conn)}"
        } finally {
            conn.disconnect()
        }
    }
}
