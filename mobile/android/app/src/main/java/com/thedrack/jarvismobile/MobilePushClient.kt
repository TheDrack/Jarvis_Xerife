package com.thedrack.jarvismobile

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class MobilePushEvent(val eventId: String, val eventType: String, val title: String, val text: String)

object MobilePushClient {
    private val refreshLock = Any()

    /**
     * [failure] distingue o que antes virava tudo "sem conexão":
     * "timeout", "rede", "endereco_invalido" ou "sem_sessao".
     * code 0 = nem chegou a ter resposta HTTP.
     */
    internal data class HttpResult(val code: Int, val body: String, val failure: String? = null)

    fun registerCurrentDevice(context: Context, deviceId: String) {
        if (deviceId.isBlank()) return
        request(context, "/v1/mobile/push/register", "POST", JSONObject().put("device_id", deviceId).toString())
    }

    fun fetchPendingEvents(context: Context): List<MobilePushEvent> {
        val result = request(context, "/v1/mobile/push/events/pending", "GET", null) ?: return emptyList()
        return try {
            val events = JSONObject(result.body).optJSONArray("events") ?: return emptyList()
            (0 until events.length()).mapNotNull { index -> parseEvent(events.optJSONObject(index) ?: return@mapNotNull null) }
        } catch (_: Exception) { emptyList() }
    }

    private fun parseEvent(root: JSONObject): MobilePushEvent? {
        return try {
            val payload = root.optJSONObject("payload") ?: return null
            val eventId = root.optString("event_id")
            val eventType = root.optString("event_type")
            if (eventId.isBlank() || eventType !in setOf("speak", "notification")) return null
            val parameters = payload.optJSONObject("parameters") ?: return null
            if (payload.optString("action") != eventType) return null
            val text = parameters.optString("text").trim()
            val title = parameters.optString("title", "Jarvis").trim().ifBlank { "Jarvis" }
            if (text.isBlank() || text.length > 1000 || title.length > 80) return null
            MobilePushEvent(eventId, eventType, title, text)
        } catch (_: Exception) { null }
    }

    fun fetchEvent(context: Context, eventId: String): MobilePushEvent? {
        val result = request(context, "/v1/mobile/push/events/$eventId", "GET", null) ?: return null
        return parseEvent(JSONObject(result.body).put("event_id", eventId))
    }

    fun acknowledge(context: Context, eventId: String): Boolean =
        request(context, "/v1/mobile/push/events/$eventId/ack", "POST", null) != null

    fun revokeDeviceNow(context: Context): Boolean {
        val prefs = context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
        val deviceId = prefs.getString("bridge_device_id", null) ?: return false
        return request(context, "/v1/mobile/push/revoke", "POST", JSONObject().put("device_id", deviceId).toString()) != null
    }

    private fun request(
        context: Context,
        path: String,
        method: String,
        body: String?
    ): HttpResult? = authenticatedRequest(context, path, method, body)?.takeIf { it.code in 200..299 }

    /**
     * Chamada autenticada que devolve o status HTTP mesmo em erro (o chat mostra a mensagem do servidor).
     * Renova a sessão uma vez em 401.
     */
    internal fun authenticatedRequest(
        context: Context,
        path: String,
        method: String,
        body: String?,
        readTimeoutMs: Int = 8000
    ): HttpResult? {
        val detailed = authenticatedRequestDetailed(context, path, method, body, readTimeoutMs)
        return detailed.takeIf { it.failure == null }
    }

    /**
     * Como [authenticatedRequest], mas nunca devolve null: a classe da
     * falha vem em [HttpResult.failure] para a voz dizer o erro certo
     * (timeout do agente não é falta de conexão).
     */
    internal fun authenticatedRequestDetailed(
        context: Context,
        path: String,
        method: String,
        body: String?,
        readTimeoutMs: Int = 8000
    ): HttpResult {
        val vault = TokenVault(context)
        var accessToken = vault.read() ?: refreshAccessToken(context)
            ?: return HttpResult(0, "", "sem_sessao")
        var result = perform(context, path, method, body, accessToken, readTimeoutMs)
        if (result.code == 401) {
            accessToken = refreshAccessToken(context, accessToken)
                ?: return HttpResult(401, result.body, "sem_sessao")
            result = perform(context, path, method, body, accessToken, readTimeoutMs)
        }
        return result
    }

    /** GET sem autenticação (ex.: /v1/status). */
    internal fun publicGet(context: Context, path: String): HttpResult? =
        perform(context, path, "GET", null, null).takeIf { it.failure == null }

    /**
     * Single-flight refresh shared by the Activity, push client, and foreground bridge.
     * If another caller already rotated the token, reuse the newer access token instead
     * of replaying the old refresh token (which correctly revokes its token family).
     */
    internal fun refreshAccessToken(
        context: Context,
        rejectedAccessToken: String? = null
    ): String? = synchronized(refreshLock) {
        val vault = TokenVault(context)
        val latestAccess = vault.read()
        if (
            !rejectedAccessToken.isNullOrBlank() &&
            !latestAccess.isNullOrBlank() &&
            latestAccess != rejectedAccessToken
        ) {
            return@synchronized latestAccess
        }

        val refreshToken = vault.readRefreshToken() ?: return@synchronized null
        val prefs = context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
        val deviceId = prefs.getString("bridge_device_id", null) ?: return@synchronized null
        val body = JSONObject().put("refresh_token", refreshToken).put("device_id", deviceId).toString()
        val result = perform(context, "/v1/mobile/session/refresh", "POST", body, null)
        if (result.failure != null) return@synchronized null
        if (result.code !in 200..299) return@synchronized null
        try {
            val payload = JSONObject(result.body)
            val access = payload.optString("access_token")
            val replacement = payload.optString("refresh_token")
            if (access.isBlank() || replacement.isBlank()) return@synchronized null
            vault.save(access, replacement)
            access
        } catch (_: Exception) {
            null
        }
    }

    private fun perform(
        context: Context,
        path: String,
        method: String,
        body: String?,
        accessToken: String?,
        readTimeoutMs: Int = 8000
    ): HttpResult {
        val prefs = context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
        val baseUrl = (prefs.getString("api_base_url", BuildConfig.DEFAULT_API_BASE_URL)
            ?: BuildConfig.DEFAULT_API_BASE_URL).trimEnd('/')
        if (!baseUrl.startsWith("https://")) return HttpResult(0, "", "endereco_invalido")
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(baseUrl + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 8000
                readTimeout = readTimeoutMs
                setRequestProperty("Accept", "application/json")
                if (!accessToken.isNullOrBlank()) setRequestProperty("Authorization", "Bearer $accessToken")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
            }
            if (body != null) connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            HttpResult(code, response)
        } catch (error: java.net.SocketTimeoutException) {
            HttpResult(0, "", "timeout")
        } catch (_: Exception) {
            HttpResult(0, "", "rede")
        } finally {
            connection?.disconnect()
        }
    }
}
