package org.openclaw.musebridge

import android.content.Context
import java.util.UUID

/**
 * Sends one bounded user_message envelope to the paired OpenClaw endpoint
 * through the encrypted relay. Shared by the manual composer and the
 * automatic Muse-intent forwarder. Calls back on a worker thread result.
 */
class ClowyOutbox(context: Context) {
    private val appContext = context.applicationContext
    private val identityStore = RelayIdentityStore(appContext)
    private val configStore = RelayPhoneConfigStore(appContext)

    fun send(text: String, onResult: (Result<Unit>) -> Unit) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > 8000) {
            onResult(Result.failure(IllegalArgumentException("Nachricht leer oder zu lang (max. 8000 Zeichen).")))
            return
        }
        val config = runCatching { configStore.load() }.getOrNull()
        if (config == null) {
            onResult(Result.failure(IllegalStateException("Keine Relay-Konfiguration gespeichert – bitte zuerst einrichten.")))
            return
        }
        Thread {
            val result = runCatching {
                val identity = identityStore.getOrCreate()
                val recipient = RelayCrypto.publicKeyFromPem(config.openClawPublicKeyPem)
                val messageJson = org.json.JSONObject()
                    .put("v", 1)
                    .put("type", "user_message")
                    .put("messageId", UUID.randomUUID().toString())
                    .put("text", trimmed)
                    .toString()
                val envelope = RelayCrypto.seal(identity.publicKey, identity.privateKey, recipient, messageJson)
                RelayHttpClient(config.relayUrl, config.relayToken).postEnvelope(envelope)
            }
            onResult(result)
        }.start()
    }
}
