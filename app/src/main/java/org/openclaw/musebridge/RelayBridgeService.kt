package org.openclaw.musebridge

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** User-started foreground long-poll client. Handles one encrypted Muse request at a time. */
class RelayBridgeService : Service() {
    companion object {
        const val ACTION_STATUS = "org.openclaw.musebridge.RELAY_STATUS"
        const val EXTRA_STATUS = "status"
        private const val CHANNEL_ID = "muse_relay_bridge"
        private const val NOTIFICATION_ID = 4217
        private const val REQUEST_TIMEOUT_MS = 90_000L
        private val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val stopping = AtomicBoolean(false)
    private val workerStarted = AtomicBoolean(false)
    @Volatile private var startupAllowed = true
    @Volatile private var client: RelayHttpClient? = null
    private val identityStore by lazy { RelayIdentityStore(applicationContext) }
    private val configStore by lazy { RelayPhoneConfigStore(applicationContext) }
    private val journal by lazy { RelayBridgeJournal(applicationContext) }
    private val replay by lazy { RelayRequestReplayStore(applicationContext) }
    @Volatile private var activeRequestId: String? = null
    @Volatile private var activeAnswer: String? = null
    @Volatile private var activeError: String? = null
    @Volatile private var activeLatch: CountDownLatch? = null

    private val accessibilityResults = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != MuseAccessibilityService.ACTION_REMOTE_RESULT) return
            val requestId = intent.getStringExtra(MuseAccessibilityService.EXTRA_REQUEST_ID) ?: return
            if (requestId != activeRequestId) return
            activeAnswer = intent.getStringExtra(MuseAccessibilityService.EXTRA_TEXT)
            activeError = intent.getStringExtra(MuseAccessibilityService.EXTRA_ERROR)
            activeLatch?.countDown()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            startupAllowed = false
            stopSelf()
            return
        }
        startForeground(NOTIFICATION_ID, notification("Relay wartet auf verschlüsselte Anfragen"))
        val filter = IntentFilter(MuseAccessibilityService.ACTION_REMOTE_RESULT)
        ContextCompat.registerReceiver(this, accessibilityResults, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!startupAllowed) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!stopping.get() && workerStarted.compareAndSet(false, true)) worker.execute { runBridge() }
        return START_NOT_STICKY
    }

    private fun runBridge() {
        var stage = "ACCESSIBILITY"
        try {
            require(accessibilityEnabled()) { "Muse Accessibility is not enabled" }
            stage = "CONFIG"
            val config = configStore.load() ?: throw IllegalStateException("Relay configuration is missing")
            stage = "PHONE_IDENTITY"
            val identity = identityStore.getOrCreate()
            val phoneId = identity.id
            stage = "PEER_IDENTITY"
            val openClawPublicKey = RelayCrypto.publicKeyFromPem(config.openClawPublicKeyPem)
            val openClawId = RelayCrypto.endpointId(openClawPublicKey)
            require(openClawId != phoneId) { "Peer identities must differ" }
            stage = "RELAY_CLIENT"
            val client = RelayHttpClient(config.relayUrl, config.relayToken)
            synchronized(this) {
                if (stopping.get()) return
                this.client = client
            }
            stage = "NOTIFICATION"
            updateNotification("Relay aktiv · Muse muss im Vordergrund sein")
            publishStatus("Relay aktiv. Warte auf eine autorisierte OpenClaw-Anfrage.")

            var delayMs = 1_000L
            while (!stopping.get()) {
                try {
                    deliverPending(client, phoneId)
                    val envelopes = client.pollInbox(phoneId, waitMs = 20_000)
                    for (envelope in envelopes) {
                        if (stopping.get()) break
                        processEnvelope(client, identity, openClawPublicKey, openClawId, phoneId, envelope)
                    }
                    delayMs = 1_000L
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } catch (error: Exception) {
                    publishStatus("Relay-Diagnose: ${safeFailureClass(error)}; erneuter Versuch folgt.")
                    try { Thread.sleep(delayMs) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
                    delayMs = (delayMs * 2).coerceAtMost(30_000L)
                }
            }
        } catch (error: Exception) {
            publishStatus("Relay-Startdiagnose ($stage): ${safeFailureClass(error)}.")
            stopSelf()
        }
    }

    /** Expose only a bounded failure category or HTTP status, never an exception message. */
    private fun safeFailureClass(error: Exception): String = when (error) {
        is RelayHttpStatusException -> "HTTP_${error.statusCode}"
        is UnknownHostException -> "DNS"
        is SSLException -> "TLS"
        is SocketTimeoutException -> "TIMEOUT"
        is ConnectException -> "CONNECT"
        is IOException -> "NETWORK_IO"
        else -> "PROCESSING"
    }

    private fun processEnvelope(
        client: RelayHttpClient,
        identity: RelayIdentity,
        openClawPublicKey: java.security.PublicKey,
        openClawId: String,
        phoneId: String,
        envelope: RelayCrypto.Envelope,
    ) {
        if (envelope.recipient != phoneId || envelope.sender != openClawId) {
            client.acknowledge(phoneId, listOf(envelope.id))
            return
        }
        val message = runCatching {
            JSONObject(RelayCrypto.open(envelope, openClawPublicKey, identity.publicKey, identity.privateKey))
        }.getOrElse {
            client.acknowledge(phoneId, listOf(envelope.id))
            return
        }
        val requestId = message.optString("requestId")
        val prompt = message.optString("prompt")
        if (message.optInt("v") != 1 || message.optString("type") != "muse_request" ||
            !UUID.matches(requestId) || prompt.isBlank() || prompt.length > 8_000) {
            client.acknowledge(phoneId, listOf(envelope.id))
            return
        }
        if (!MuseAccessibilityService.REMOTE_AUTOMATION_AVAILABLE) {
            client.acknowledge(phoneId, listOf(envelope.id))
            publishStatus("Muse-Fernsteuerung ist deaktiviert; Anfrage wurde ohne Ausführung verworfen.")
            return
        }
        // Persist before touching Muse so queue redelivery cannot send the prompt twice after a crash.
        if (!replay.markProcessed(requestId)) {
            client.acknowledge(phoneId, listOf(envelope.id))
            return
        }
        val answer = requestMuse(requestId, prompt) ?: run {
            client.acknowledge(phoneId, listOf(envelope.id))
            publishStatus("Muse-Anfrage konnte nicht bestätigt werden; nicht erneut gesendet.")
            return
        }
        val response = RelayCrypto.seal(
            senderPublicKey = identity.publicKey,
            senderPrivateKey = identity.privateKey,
            recipientPublicKey = openClawPublicKey,
            messageJson = JSONObject().put("v", 1).put("type", "muse_response")
                .put("requestId", requestId).put("reply", answer).toString(),
        )
        journal.save(RelayBridgeJournal.PendingReply(envelope.id, requestId, response))
        deliverPending(client, phoneId)
        publishStatus("Muse-Antwort verschlüsselt an OpenClaw zurückgegeben.")
    }

    private fun requestMuse(requestId: String, prompt: String): String? {
        val latch = CountDownLatch(1)
        activeAnswer = null
        activeError = null
        activeRequestId = requestId
        activeLatch = latch
        sendBroadcast(Intent(MuseAccessibilityService.ACTION_SUBMIT_PROMPT)
            .setPackage(packageName)
            .putExtra(MuseAccessibilityService.EXTRA_REQUEST_ID, requestId)
            .putExtra(MuseAccessibilityService.EXTRA_PROMPT, prompt))
        return try {
            if (!latch.await(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS) || stopping.get()) null
            else activeAnswer?.takeIf { activeError == null && it.isNotBlank() }
        } finally {
            activeRequestId = null
            activeAnswer = null
            activeError = null
            activeLatch = null
        }
    }

    private fun deliverPending(client: RelayHttpClient, phoneId: String) {
        val pending = journal.load() ?: return
        if (pending.responseEnvelope.expiresAt <= System.currentTimeMillis()) {
            client.acknowledge(phoneId, listOf(pending.requestEnvelopeId))
            journal.clear()
            publishStatus("Ausstehende Antwort ist abgelaufen und wurde verworfen.")
            return
        }
        client.postEnvelope(pending.responseEnvelope)
        client.acknowledge(phoneId, listOf(pending.requestEnvelopeId))
        journal.clear()
    }

    private fun accessibilityEnabled(): Boolean {
        if (Settings.Secure.getInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) return false
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val expected = ComponentName(this, MuseAccessibilityService::class.java).flattenToString()
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Muse Bridge Relay", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun notification(text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Muse Bridge")
            .setContentText(text)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
    }

    private fun publishStatus(status: String) {
        sendBroadcast(Intent(ACTION_STATUS).setPackage(packageName).putExtra(EXTRA_STATUS, status))
    }

    override fun onDestroy() {
        synchronized(this) {
            stopping.set(true)
            client?.cancel()
        }
        activeLatch?.countDown()
        worker.shutdownNow()
        runCatching { unregisterReceiver(accessibilityResults) }
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        publishStatus("Relay wurde wegen des Android-Zeitlimits gestoppt.")
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
