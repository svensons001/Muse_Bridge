package org.openclaw.musebridge

import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec
import java.security.spec.MGF1ParameterSpec

/** OC-CHAT envelope v1. Relay metadata is signed; message body is E2E encrypted. */
object RelayCrypto {
    private const val RSA_TRANSFORMATION = "RSA/ECB/OAEPPadding"
    private const val MAX_PLAINTEXT_BYTES = 32 * 1024
    private const val MAX_TTL_MS = 7L * 24 * 60 * 60 * 1000
    private val random = SecureRandom()

    data class Envelope(
        val version: Int,
        val id: String,
        val sender: String,
        val recipient: String,
        val createdAt: Long,
        val expiresAt: Long,
        val payload: String,
        val signature: String,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("version", version)
            .put("id", id)
            .put("sender", sender)
            .put("recipient", recipient)
            .put("createdAt", createdAt)
            .put("expiresAt", expiresAt)
            .put("payload", payload)
            .put("signature", signature)

        companion object {
            fun fromJson(json: JSONObject) = Envelope(
                version = json.getInt("version"),
                id = json.getString("id"),
                sender = json.getString("sender"),
                recipient = json.getString("recipient"),
                createdAt = json.getLong("createdAt"),
                expiresAt = json.getLong("expiresAt"),
                payload = json.getString("payload"),
                signature = json.getString("signature"),
            )
        }
    }

    fun publicKeyFromPem(pem: String): PublicKey {
        val der = pem.replace(Regex("-----BEGIN [^-]+-----|-----END [^-]+-----|\\s"), "")
        return java.security.KeyFactory.getInstance("RSA").generatePublic(
            java.security.spec.X509EncodedKeySpec(java.util.Base64.getDecoder().decode(der))
        )
    }

    fun endpointId(publicKey: PublicKey): String {
        require(publicKey.algorithm.equals("RSA", ignoreCase = true)) { "endpoint_key_must_be_rsa_3072" }
        val rsa = publicKey as? java.security.interfaces.RSAPublicKey
            ?: throw IllegalArgumentException("endpoint_key_must_be_rsa_3072")
        require(rsa.modulus.bitLength() == 3072) { "endpoint_key_must_be_rsa_3072" }
        return MessageDigest.getInstance("SHA-256").digest(publicKey.encoded)
            .take(12).joinToString("") { "%02x".format(it) }
    }

    fun seal(
        senderPublicKey: PublicKey,
        senderPrivateKey: PrivateKey,
        recipientPublicKey: PublicKey,
        messageJson: String,
        now: Long = System.currentTimeMillis(),
        ttlMs: Long = 120_000L,
    ): Envelope {
        require(ttlMs in 1..MAX_TTL_MS) { "invalid_expiry" }
        val sender = endpointId(senderPublicKey)
        val recipient = endpointId(recipientPublicKey)
        val plaintext = messageJson.toByteArray(StandardCharsets.UTF_8)
        require(plaintext.isNotEmpty() && plaintext.size <= MAX_PLAINTEXT_BYTES) { "plaintext_too_large" }

        val aesKey = ByteArray(32).also(random::nextBytes)
        val nonce = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, nonce))
        val encrypted = cipher.doFinal(plaintext) // ciphertext followed by 16-byte GCM tag

        val wrapped = Cipher.getInstance(RSA_TRANSFORMATION)
        wrapped.init(Cipher.ENCRYPT_MODE, recipientPublicKey, oaepSha256())
        val keyCiphertext = wrapped.doFinal(aesKey)

        val payloadJson = JSONObject()
            .put("v", 1)
            .put("alg", "RSA-OAEP-256+A256GCM")
            .put("ek", encode(keyCiphertext))
            .put("iv", encode(nonce))
            .put("ct", encode(encrypted))
            .toString()
        val unsigned = Envelope(
            version = 1,
            id = UUID.randomUUID().toString().lowercase(),
            sender = sender,
            recipient = recipient,
            createdAt = now,
            expiresAt = now + ttlMs,
            payload = encode(payloadJson.toByteArray(StandardCharsets.UTF_8)),
            signature = "",
        )
        return unsigned.copy(signature = sign(canonical(unsigned), senderPrivateKey))
    }

    fun open(
        envelope: Envelope,
        expectedSenderPublicKey: PublicKey,
        expectedRecipientPublicKey: PublicKey,
        recipientPrivateKey: PrivateKey,
        now: Long = System.currentTimeMillis(),
    ): String {
        val senderId = endpointId(expectedSenderPublicKey)
        val recipientId = endpointId(expectedRecipientPublicKey)
        require(envelope.version == 1) { "unsupported_envelope_version" }
        require(envelope.sender == senderId && envelope.recipient == recipientId) { "unexpected_endpoint" }
        require(envelope.createdAt <= now + 5 * 60 * 1000 && envelope.expiresAt > now &&
            envelope.expiresAt > envelope.createdAt && envelope.expiresAt - envelope.createdAt <= MAX_TTL_MS) {
            "invalid_expiry"
        }
        require(verify(canonical(envelope), envelope.signature, expectedSenderPublicKey)) { "invalid_signature" }

        val payload = JSONObject(String(decode(envelope.payload), StandardCharsets.UTF_8))
        require(payload.getInt("v") == 1 && payload.getString("alg") == "RSA-OAEP-256+A256GCM") {
            "invalid_ciphertext_envelope"
        }
        val wrappedKey = decode(payload.getString("ek"))
        val nonce = decode(payload.getString("iv"))
        val ciphertextAndTag = decode(payload.getString("ct"))
        require(nonce.size == 12 && ciphertextAndTag.size in 16..(MAX_PLAINTEXT_BYTES + 16)) {
            "invalid_ciphertext_size"
        }
        val unwrap = Cipher.getInstance(RSA_TRANSFORMATION)
        unwrap.init(Cipher.DECRYPT_MODE, recipientPrivateKey, oaepSha256())
        val aesKey = unwrap.doFinal(wrappedKey)
        require(aesKey.size == 32) { "invalid_ciphertext_size" }
        val decrypt = Cipher.getInstance("AES/GCM/NoPadding")
        decrypt.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, nonce))
        val cleartext = decrypt.doFinal(ciphertextAndTag)
        require(cleartext.isNotEmpty() && cleartext.size <= MAX_PLAINTEXT_BYTES) { "plaintext_too_large" }
        return String(cleartext, StandardCharsets.UTF_8)
    }

    private fun canonical(e: Envelope): ByteArray = listOf(
        "OC-CHAT-ENVELOPE/1",
        "version=${e.version}",
        "id=${e.id}",
        "sender=${e.sender}",
        "recipient=${e.recipient}",
        "createdAt=${e.createdAt}",
        "expiresAt=${e.expiresAt}",
        "payload=${e.payload}",
    ).joinToString("\n").toByteArray(StandardCharsets.UTF_8)

    private fun sign(data: ByteArray, key: PrivateKey): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(Signature.getInstance("SHA256withRSA").run {
            initSign(key)
            update(data)
            sign()
        })

    private fun verify(data: ByteArray, signature: String, key: PublicKey): Boolean = runCatching {
        Signature.getInstance("SHA256withRSA").run {
            initVerify(key)
            update(data)
            verify(decode(signature))
        }
    }.getOrDefault(false)

    private fun oaepSha256() = OAEPParameterSpec(
        "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT
    )

    private fun encode(value: ByteArray): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(value)

    private fun decode(value: String): ByteArray {
        require(value.isNotEmpty() && value.matches(Regex("[A-Za-z0-9_-]+"))) { "invalid_base64url" }
        val decoded = java.util.Base64.getUrlDecoder().decode(value)
        require(encode(decoded) == value) { "non_canonical_base64url" }
        return decoded
    }
}
