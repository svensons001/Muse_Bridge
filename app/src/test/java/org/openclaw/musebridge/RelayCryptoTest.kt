package org.openclaw.musebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyPairGenerator

private class FakeRelayConnection(url: URL, private val status: Int, private val response: String) : HttpURLConnection(url) {
    val sentBody = ByteArrayOutputStream()
    override fun connect() = Unit
    override fun disconnect() = Unit
    override fun usingProxy() = false
    override fun getResponseCode(): Int = status
    override fun getInputStream() = ByteArrayInputStream(response.toByteArray(Charsets.UTF_8))
    override fun getOutputStream() = sentBody
}

class RelayCryptoTest {
    private fun identity() = KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()

    @Test
    fun signedEncryptedEnvelopeRoundTrips() {
        val sender = identity()
        val recipient = identity()
        val body = """{"v":1,"type":"muse_request","requestId":"req-1","prompt":"Return exactly: relay works"}"""
        val envelope = RelayCrypto.seal(sender.public, sender.private, recipient.public, body, now = 1_800_000_000_000L)
        assertEquals(RelayCrypto.endpointId(sender.public), envelope.sender)
        assertEquals(RelayCrypto.endpointId(recipient.public), envelope.recipient)
        assertEquals(body, RelayCrypto.open(envelope, sender.public, recipient.public, recipient.private, now = 1_800_000_001_000L))
        val decoded = RelayCrypto.Envelope.fromJson(envelope.toJson())
        assertEquals(body, RelayCrypto.open(decoded, sender.public, recipient.public, recipient.private, now = 1_800_000_001_000L))
    }

    @Test
    fun tamperedMetadataAndWrongPeerAreRejected() {
        val sender = identity()
        val recipient = identity()
        val other = identity()
        val envelope = RelayCrypto.seal(sender.public, sender.private, recipient.public, """{"type":"muse_request"}""", now = 1_800_000_000_000L)
        assertThrows(IllegalArgumentException::class.java) {
            RelayCrypto.open(envelope.copy(recipient = RelayCrypto.endpointId(other.public)), sender.public, recipient.public, recipient.private, now = 1_800_000_001_000L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            RelayCrypto.open(envelope, other.public, recipient.public, recipient.private, now = 1_800_000_001_000L)
        }
    }

    private fun fixture(): org.json.JSONObject {
        val stream = javaClass.classLoader!!.getResourceAsStream("muse-relay-envelope-v1.json")
            ?: error("missing shared cross-runtime vector")
        return stream.bufferedReader().use { org.json.JSONObject(it.readText()) }
    }

    private fun publicKey(pem: String) = java.security.KeyFactory.getInstance("RSA").generatePublic(
        java.security.spec.X509EncodedKeySpec(java.util.Base64.getDecoder().decode(pem
            .replace("-----BEGIN PUBLIC KEY-----", "").replace("-----END PUBLIC KEY-----", "").replace("\\s".toRegex(), "")))
    )

    private fun privateKey(pem: String) = java.security.KeyFactory.getInstance("RSA").generatePrivate(
        java.security.spec.PKCS8EncodedKeySpec(java.util.Base64.getDecoder().decode(pem
            .replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "").replace("\\s".toRegex(), "")))
    )

    @Test
    fun opensNodeGeneratedFixedInteropVectorAndEmitsAndroidEnvelope() {
        val vector = fixture()
        val sender = vector.getJSONObject("sender")
        val recipient = vector.getJSONObject("recipient")
        val senderPublic = publicKey(sender.getString("publicKey"))
        assertEquals(sender.getString("id"), RelayCrypto.endpointId(RelayCrypto.publicKeyFromPem(sender.getString("publicKey"))))
        val senderPrivate = privateKey(sender.getString("privateKey"))
        val recipientPublic = publicKey(recipient.getString("publicKey"))
        val recipientPrivate = privateKey(recipient.getString("privateKey"))
        val envelope = RelayCrypto.Envelope.fromJson(vector.getJSONObject("envelope"))

        val opened = org.json.JSONObject(RelayCrypto.open(
            envelope, senderPublic, recipientPublic, recipientPrivate, now = 1_800_000_005_000L
        ))
        val expected = vector.getJSONObject("message")
        assertEquals(expected.getInt("v"), opened.getInt("v"))
        assertEquals(expected.getString("type"), opened.getString("type"))
        assertEquals(expected.getString("requestId"), opened.getString("requestId"))
        assertEquals(expected.getString("prompt"), opened.getString("prompt"))

        val response = """{"v":1,"type":"muse_response","requestId":"interop-vector-2","reply":"Android to Node verified"}"""
        val androidEnvelope = RelayCrypto.seal(
            senderPublic, senderPrivate, recipientPublic, response, now = System.currentTimeMillis()
        )
        val artifact = org.json.JSONObject()
            .put("senderPublicKey", sender.getString("publicKey"))
            .put("recipientPrivateKey", recipient.getString("privateKey"))
            .put("expectedBody", response)
            .put("envelope", androidEnvelope.toJson())
        val output = java.io.File("build/relay-envelope-from-android.json")
        output.parentFile?.mkdirs()
        output.writeText(artifact.toString())
    }

    @Test
    fun relayHttpClientRejectsInsecureUrlAndAcceptsHttpsConfiguration() {
        assertThrows(IllegalArgumentException::class.java) {
            RelayHttpClient("http://example.test", "test-token")
        }
        RelayHttpClient("https://relay.example.test", "test-token")
    }

    @Test
    fun cancelledRelayClientDoesNotStartNewRequests() {
        val client = RelayHttpClient("https://relay.example.test", "test-token")
        client.cancel()
        assertThrows(IllegalStateException::class.java) {
            client.pollInbox("0123456789abcdef01234567", waitMs = 0)
        }
    }

    @Test
    fun relayHttpClientUsesScopedBearerOnOpaquePostPollAndAck() {
        val sender = identity()
        val recipient = identity()
        val envelope = RelayCrypto.seal(
            sender.public, sender.private, recipient.public,
            """{"v":1,"type":"muse_request","requestId":"req-1","prompt":"test"}""",
        )
        val responses = ArrayDeque(
            listOf(
                202 to """{"accepted":true,"id":"${envelope.id}"}""",
                200 to """{"envelopes":[],"next":null}""",
                200 to """{"acknowledged":1}""",
            )
        )
        val connections = mutableListOf<FakeRelayConnection>()
        val client = RelayHttpClient("https://relay.example.test", "device-scoped-token", connectionFactory = { url ->
            val (status, body) = responses.removeFirst()
            FakeRelayConnection(url, status, body).also(connections::add)
        })

        client.postEnvelope(envelope)
        assertTrue(client.pollInbox(RelayCrypto.endpointId(recipient.public), waitMs = 20_000).isEmpty())
        client.acknowledge(RelayCrypto.endpointId(recipient.public), listOf(envelope.id))

        assertEquals(3, connections.size)
        assertEquals("POST", connections[0].requestMethod)
        assertEquals("/v1/envelopes", connections[0].url.path)
        assertEquals("Bearer device-scoped-token", connections[0].getRequestProperty("Authorization"))
        assertEquals(envelope.id, org.json.JSONObject(connections[0].sentBody.toString("UTF-8")).getString("id"))
        assertEquals("GET", connections[1].requestMethod)
        assertEquals("/v1/inbox/${RelayCrypto.endpointId(recipient.public)}", connections[1].url.path)
        assertTrue(connections[1].url.query.contains("waitMs=20000"))
        assertTrue(connections[1].url.query.contains("limit=1"))
        assertEquals("POST", connections[2].requestMethod)
        assertTrue(connections[2].url.path.endsWith("/ack"))
        assertTrue(connections.all { !it.instanceFollowRedirects })
    }

    @Test
    fun expiredEnvelopeIsRejectedBeforeDecryption() {
        val sender = identity()
        val recipient = identity()
        val envelope = RelayCrypto.seal(sender.public, sender.private, recipient.public, """{"type":"muse_request"}""", now = 1_800_000_000_000L, ttlMs = 1_000L)
        assertThrows(IllegalArgumentException::class.java) {
            RelayCrypto.open(envelope, sender.public, recipient.public, recipient.private, now = 1_800_000_001_000L)
        }
    }
}
