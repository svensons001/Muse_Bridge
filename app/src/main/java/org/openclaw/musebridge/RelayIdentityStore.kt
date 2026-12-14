package org.openclaw.musebridge

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.net.URI
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Endpoint identity whose private key is held encrypted at rest in AndroidKeyStore-backed storage. */
data class RelayIdentity(val id: String, val publicKey: java.security.PublicKey, val privateKey: java.security.PrivateKey) {
    fun publicKeyPem(): String {
        val encoded = java.util.Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(publicKey.encoded)
        return "-----BEGIN PUBLIC KEY-----\n$encoded\n-----END PUBLIC KEY-----\n"
    }
}

/** Keeps endpoint private material and relay credentials encrypted at rest with AndroidKeyStore AES-GCM. */
class RelayIdentityStore(context: Context) {

    private val prefs = context.getSharedPreferences("muse_relay_identity", Context.MODE_PRIVATE)
    private val secretBox = BridgeSecretBox()

    @Synchronized
    fun getOrCreate(): RelayIdentity {
        val publicB64 = prefs.getString("public_spki", null)
        val encryptedPrivate = prefs.getString("private_pkcs8", null)
        val ivB64 = prefs.getString("private_iv", null)
        if (publicB64 != null || encryptedPrivate != null || ivB64 != null) {
            require(publicB64 != null && encryptedPrivate != null && ivB64 != null) { "Stored relay identity is incomplete; refusing silent key rotation." }
            val publicKey = KeyFactory.getInstance("RSA").generatePublic(
                X509EncodedKeySpec(java.util.Base64.getDecoder().decode(publicB64))
            )
            val pkcs8 = secretBox.decrypt(
                java.util.Base64.getDecoder().decode(ivB64),
                java.util.Base64.getDecoder().decode(encryptedPrivate),
                "relay-private-v1".toByteArray()
            )
            val privateKey = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
            return RelayIdentity(RelayCrypto.endpointId(publicKey), publicKey, privateKey)
        }
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()
        val encrypted = secretBox.encrypt(pair.private.encoded, "relay-private-v1".toByteArray())
        check(prefs.edit()
            .putString("public_spki", java.util.Base64.getEncoder().encodeToString(pair.public.encoded))
            .putString("private_iv", java.util.Base64.getEncoder().encodeToString(encrypted.first))
            .putString("private_pkcs8", java.util.Base64.getEncoder().encodeToString(encrypted.second))
            .commit()) { "Could not persist relay identity" }
        return RelayIdentity(RelayCrypto.endpointId(pair.public), pair.public, pair.private)
    }

    private fun pem(label: String, bytes: ByteArray): String {
        val encoded = java.util.Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(bytes)
        return "-----BEGIN $label-----\n$encoded\n-----END $label-----\n"
    }
}

data class RelayPhoneConfig(
    val relayUrl: String,
    val relayToken: String,
    val openClawPublicKeyPem: String,
)

/** Stores sensitive relay configuration as one authenticated ciphertext; no raw token is written to preferences. */
class RelayPhoneConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("muse_relay_config", Context.MODE_PRIVATE)
    private val secretBox = BridgeSecretBox()

    fun load(): RelayPhoneConfig? {
        val iv = prefs.getString("iv", null)
        val ciphertext = prefs.getString("ciphertext", null)
        if (iv == null && ciphertext == null) return null
        require(iv != null && ciphertext != null) { "Stored relay configuration is incomplete." }
        return runCatching {
            val plaintext = secretBox.decrypt(
                java.util.Base64.getDecoder().decode(iv),
                java.util.Base64.getDecoder().decode(ciphertext),
                "relay-config-v1".toByteArray()
            )
            val json = JSONObject(String(plaintext, Charsets.UTF_8))
            RelayPhoneConfig(json.getString("relayUrl"), json.getString("relayToken"), json.getString("openClawPublicKeyPem"))
        }.getOrElse { throw IllegalStateException("Stored relay configuration cannot be decrypted; re-pair the phone.", it) }
    }

    fun save(config: RelayPhoneConfig) {
        validateRelayUrl(config.relayUrl)
        require(config.relayUrl.length <= 2_048) { "Relay URL is too long" }
        require(config.relayToken.isNotBlank() && config.relayToken.length <= 512) { "Invalid relay credential" }
        val peer = RelayCrypto.publicKeyFromPem(config.openClawPublicKeyPem)
        RelayCrypto.endpointId(peer)
        val plaintext = JSONObject()
            .put("relayUrl", config.relayUrl.trimEnd('/'))
            .put("relayToken", config.relayToken)
            .put("openClawPublicKeyPem", config.openClawPublicKeyPem)
            .toString().toByteArray(Charsets.UTF_8)
        val encrypted = secretBox.encrypt(plaintext, "relay-config-v1".toByteArray())
        check(prefs.edit()
            .putString("iv", java.util.Base64.getEncoder().encodeToString(encrypted.first))
            .putString("ciphertext", java.util.Base64.getEncoder().encodeToString(encrypted.second))
            .commit()) { "Could not persist relay configuration" }
    }

    fun clear() { check(prefs.edit().clear().commit()) { "Could not clear relay configuration" } }

    private fun validateRelayUrl(value: String) {
        val uri = URI(value)
        val host = uri.host?.lowercase() ?: throw IllegalArgumentException("Relay URL must include a host")
        require(uri.scheme == "https" && uri.userInfo == null && uri.query == null && uri.fragment == null) {
            "Phone relay must use HTTPS and must not embed credentials or query values"
        }
    }

    companion object {
        fun endpointIdFromPem(pem: String): String = RelayCrypto.endpointId(RelayCrypto.publicKeyFromPem(pem))
    }
}

internal class BridgeSecretBox {
    private val alias = "org.openclaw.musebridge.secretbox.v1"

    fun encrypt(plaintext: ByteArray, aad: ByteArray): Pair<ByteArray, ByteArray> {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(aad)
        return cipher.iv to cipher.doFinal(plaintext)
    }

    fun decrypt(iv: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray {
        require(iv.size == 12) { "Invalid AES-GCM nonce" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(
            alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build())
        return generator.generateKey()
    }
}
