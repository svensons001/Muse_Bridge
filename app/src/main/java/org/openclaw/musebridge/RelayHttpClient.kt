package org.openclaw.musebridge

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Safe status-only response diagnostic; never contains response body or request credentials. */
class RelayHttpStatusException(val statusCode: Int) : java.io.IOException("Relay HTTP $statusCode")

/** Small authenticated client for the OC_CHAT opaque-envelope relay. Call from a worker thread. */
class RelayHttpClient(
    relayUrl: String,
    private val bearerToken: String,
    private val connectTimeoutMs: Int = 10_000,
    private val connectionFactory: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    private val baseUrl = relayUrl.trimEnd('/')
    private var cancelled = false
    private var activeConnection: HttpURLConnection? = null

    init {
        val parsed = URL(baseUrl)
        require(parsed.protocol == "https") { "Phone relay requires HTTPS" }
        require(parsed.userInfo == null && parsed.query == null && parsed.ref == null) { "Relay URL must not embed credentials or query values" }
        require(bearerToken.isNotBlank() && bearerToken.length <= 512) { "Relay credential is missing or invalid" }
    }

    fun postEnvelope(envelope: RelayCrypto.Envelope) {
        val response = request("/v1/envelopes", "POST", envelope.toJson().toString(), readTimeoutMs = 15_000)
        require(response.optBoolean("accepted")) { "Relay did not accept the Muse request" }
    }

    fun pollInbox(recipientId: String, after: String? = null, waitMs: Int = 20_000): List<RelayCrypto.Envelope> {
        require(recipientId.matches(Regex("[a-f0-9]{24}"))) { "Invalid endpoint id" }
        require(waitMs in 0..25_000) { "Invalid long-poll duration" }
        val query = buildString {
            append("?limit=1&waitMs=").append(waitMs)
            if (!after.isNullOrBlank()) append("&after=").append(java.net.URLEncoder.encode(after, Charsets.UTF_8.name()))
        }
        val response = request("/v1/inbox/$recipientId$query", "GET", readTimeoutMs = waitMs + 7_000)
        val rows = response.optJSONArray("envelopes") ?: JSONArray()
        return (0 until rows.length()).map { RelayCrypto.Envelope.fromJson(rows.getJSONObject(it)) }
    }

    fun acknowledge(recipientId: String, ids: List<String>) {
        require(recipientId.matches(Regex("[a-f0-9]{24}"))) { "Invalid endpoint id" }
        require(ids.size <= 100 && ids.all { it.length in 1..128 }) { "Invalid acknowledgement list" }
        request("/v1/inbox/$recipientId/ack", "POST", JSONObject().put("ids", JSONArray(ids)).toString(), readTimeoutMs = 15_000)
    }

    @Synchronized
    fun cancel() {
        cancelled = true
        activeConnection?.disconnect()
    }

    private fun request(path: String, method: String, body: String? = null, readTimeoutMs: Int): JSONObject {
        val connection = synchronized(this) {
            check(!cancelled) { "Relay client stopped" }
            connectionFactory(URL(baseUrl + path)).also { activeConnection = it }
        }
        try {
            connection.apply {
                requestMethod = method
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                useCaches = false
            setRequestProperty("Authorization", "Bearer $bearerToken")
                setRequestProperty("Accept", "application/json")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (body != null) connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= 512 * 1024) { "Relay response exceeded size limit" }
                    output.write(buffer, 0, count)
                }
                String(output.toByteArray(), Charsets.UTF_8)
            }.orEmpty()
            if (status !in 200..299) throw RelayHttpStatusException(status)
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            connection.disconnect()
            synchronized(this) {
                if (activeConnection === connection) activeConnection = null
            }
        }
    }
}