package org.openclaw.musebridge

import android.content.Context
import org.json.JSONObject

/** Persists only an E2E-encrypted reply envelope while delivery/ack is pending. */
internal class RelayBridgeJournal(context: Context) {
    data class PendingReply(
        val requestEnvelopeId: String,
        val requestId: String,
        val responseEnvelope: RelayCrypto.Envelope,
    )

    private val prefs = context.getSharedPreferences("muse_relay_journal", Context.MODE_PRIVATE)
    private val secretBox = BridgeSecretBox()

    @Synchronized
    fun save(pending: PendingReply) {
        val plaintext = JSONObject()
            .put("requestEnvelopeId", pending.requestEnvelopeId)
            .put("requestId", pending.requestId)
            .put("responseEnvelope", pending.responseEnvelope.toJson())
            .toString().toByteArray(Charsets.UTF_8)
        val encrypted = secretBox.encrypt(plaintext, "relay-pending-v1".toByteArray())
        check(prefs.edit()
            .putString("iv", java.util.Base64.getEncoder().encodeToString(encrypted.first))
            .putString("ciphertext", java.util.Base64.getEncoder().encodeToString(encrypted.second))
            .commit()) { "Could not persist pending relay reply" }
    }

    @Synchronized
    fun load(): PendingReply? {
        val iv = prefs.getString("iv", null)
        val ciphertext = prefs.getString("ciphertext", null)
        if (iv == null && ciphertext == null) return null
        require(iv != null && ciphertext != null) { "Pending relay reply is incomplete" }
        val plaintext = secretBox.decrypt(
            java.util.Base64.getDecoder().decode(iv),
            java.util.Base64.getDecoder().decode(ciphertext),
            "relay-pending-v1".toByteArray()
        )
        val json = JSONObject(String(plaintext, Charsets.UTF_8))
        return PendingReply(
            requestEnvelopeId = json.getString("requestEnvelopeId"),
            requestId = json.getString("requestId"),
            responseEnvelope = RelayCrypto.Envelope.fromJson(json.getJSONObject("responseEnvelope")),
        )
    }

    @Synchronized
    fun clear() { check(prefs.edit().clear().commit()) { "Could not clear pending relay reply" } }
}

/** App-private replay marker; stores IDs only, never message text. Expiry-bounded with clock sanity. */
internal class RelayRequestReplayStore(context: Context) {
    private val prefs = context.getSharedPreferences("muse_relay_replay", Context.MODE_PRIVATE)

    @Synchronized
    fun contains(requestId: String): Boolean = markers()[requestId]?.let { it > System.currentTimeMillis() } == true

    @Synchronized
    fun markProcessed(requestId: String, now: Long = System.currentTimeMillis()): Boolean {
        check(now >= prefs.getLong("last_checked", 0L)) { "Clock moved backwards" }
        val values = markers(now)
        val added = ReplayMarkers.add(values, requestId, now)
        val encoded = JSONObject()
        values.forEach { (id, expiry) -> encoded.put(id, expiry) }
        check(prefs.edit().putString("processed_v2", encoded.toString())
            .putLong("last_checked", now).remove("processed").commit()) { "Could not persist request replay marker" }
        return added
    }

    private fun markers(now: Long = System.currentTimeMillis()): MutableMap<String, Long> {
        val stored = JSONObject(prefs.getString("processed_v2", "{}")!!)
        val values = mutableMapOf<String, Long>()
        for (key in stored.keys()) values[key] = stored.getLong(key)
        prefs.getStringSet("processed", emptySet()).orEmpty().forEach {
            values[it] = maxOf(values[it] ?: 0L, now + ReplayMarkers.RETENTION_MS)
        }
        return values
    }
}

internal object ReplayMarkers {
    const val RETENTION_MS = 7L * 24 * 60 * 60 * 1000 + 5 * 60 * 1000
    private const val CAPACITY = 4096

    fun add(values: MutableMap<String, Long>, requestId: String, now: Long): Boolean {
        values.entries.removeAll { it.value <= now }
        if (values.containsKey(requestId)) return false
        check(values.size < CAPACITY) { "Replay protection capacity reached" }
        values[requestId] = Math.addExact(now, RETENTION_MS)
        return true
    }
}
