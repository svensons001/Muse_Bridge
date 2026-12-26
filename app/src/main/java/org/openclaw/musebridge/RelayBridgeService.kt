package org.openclaw.musebridge

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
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
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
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
        const val ACTION_ASK = "org.openclaw.musebridge.ASK"
        const val ACTION_ASK_RESULT = "org.openclaw.musebridge.ASK_RESULT"
        const val EXTRA_ASK_PROMPT = "ask_prompt"
        const val EXTRA_ASK_ANSWER = "ask_answer"
        const val EXTRA_ASK_ERROR = "ask_error"
        const val EXTRA_STATUS = "status"
        private const val CHANNEL_ID = "muse_relay_bridge"
        private const val MUSE_PACKAGE = "com.facebook.aura"
        private const val NOTIFICATION_ID = 4217
        private const val REQUEST_TIMEOUT_MS = 90_000L
        private val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val askWorker = Executors.newSingleThreadExecutor()
    private val museMutex = Any()
    private val askInFlight = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val workerStarted = AtomicBoolean(false)
    @Volatile private var startupAllowed = true
    private val identityStore by lazy { RelayIdentityStore(applicationContext) }
    private val configStore by lazy { RelayPhoneConfigStore(applicationContext) }
    private val journal by lazy { RelayBridgeJournal(applicationContext) }
    private val replay by lazy { RelayRequestReplayStore(applicationContext) }
    @Volatile private var activeRequestId: String? = null
    @Volatile private var client: RelayHttpClient? = null
    @Volatile private var activeAnswer: String? = null
    @Volatile private var activeError: String? = null
    @Volatile private var lastDispatchError: String? = null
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
        startForeground(NOTIFICATION_ID, notification(getString(R.string.notification_waiting)))
        val filter = IntentFilter(MuseAccessibilityService.ACTION_REMOTE_RESULT)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(accessibilityResults, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(accessibilityResults, filter)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_ASK) {
            handleAsk(intent.getStringExtra(EXTRA_ASK_PROMPT).orEmpty())
            return START_STICKY
        }
        if (!startupAllowed) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!stopping.get() && workerStarted.compareAndSet(false, true)) worker.execute { runBridge() }
        // Ask the system to recreate the service after a low-memory kill.
        return START_STICKY
    }

    /**
     * Swiping the app out of recents removes the task and MIUI kills the process, so
     * START_STICKY never fires. Schedule a quick restart instead of restarting in onDestroy.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (RelayRestartScheduler.autoStartEnabled(this)) RelayRestartScheduler.schedule(applicationContext)
        super.onTaskRemoved(rootIntent)
    }

    /** Runs one ad-hoc prompt from the home-screen pill and broadcasts the result. */
    private fun handleAsk(prompt: String) {
        val text = prompt.trim()
        if (text.isEmpty() || text.length > 8_000) {
            broadcastAskResult(null, getString(R.string.ask_invalid))
            return
        }
        if (!askInFlight.compareAndSet(false, true)) {
            broadcastAskResult(null, getString(R.string.ask_busy))
            return
        }
        askWorker.execute {
            var answer: String? = null
            var error: String? = null
            try {
                answer = requestMuse(java.util.UUID.randomUUID().toString(), text)
                if (answer == null) error = lastDispatchError ?: getString(R.string.ask_no_answer)
            } catch (failure: Exception) {
                error = getString(R.string.ask_failed, safeFailureClass(failure))
            } finally {
                askInFlight.set(false)
            }
            broadcastAskResult(answer, error)
        }
    }

    private fun broadcastAskResult(answer: String?, error: String?) {
        sendBroadcast(Intent(ACTION_ASK_RESULT)
            .setPackage(packageName)
            .putExtra(EXTRA_ASK_ANSWER, answer)
            .putExtra(EXTRA_ASK_ERROR, error))
    }

    private fun runBridge() {
        var stage = "ACCESSIBILITY"
        try {
            // After a force-stop/update Android rebinds the Accessibility service asynchronously;
            // give it a bounded grace period instead of failing the auto-start immediately.
            var accessibilityWaited = 0L
            while (!accessibilityEnabled() && accessibilityWaited < 10_000L) {
                Thread.sleep(500)
                accessibilityWaited += 500
            }
            if (!accessibilityEnabled()) {
                // Fail loudly instead of dying silently: the UI shows this reason in its status line.
                publishStatus(getString(R.string.status_relay_accessibility_missing))
                stopSelf()
                return
            }
            stage = "CONFIG_LOAD"
            val config = configStore.load() ?: throw IllegalStateException("Relay configuration is missing")
            stage = "PHONE_IDENTITY"
            val identity = identityStore.getOrCreate()
            val phoneId = identity.id
            stage = "OPENCLAW_PUBLIC_KEY"
            val openClawPublicKey = RelayCrypto.publicKeyFromPem(config.openClawPublicKeyPem)
            stage = "OPENCLAW_PEER_ID"
            val openClawId = RelayCrypto.endpointId(openClawPublicKey)
            stage = "PEER_CHECK"
            require(openClawId != phoneId) { "Peer identities must differ" }
            stage = "RELAY_CLIENT"
            val client = RelayHttpClient(config.relayUrl, config.relayToken)
            synchronized(this) { this.client = client }
            stage = "NOTIFICATION"
            updateNotification(getString(R.string.notification_active))
            publishStatus(getString(R.string.status_relay_active))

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
                    publishStatus(getString(R.string.status_relay_diagnostic, safeFailureClass(error)))
                    try { Thread.sleep(delayMs) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
                    delayMs = (delayMs * 2).coerceAtMost(30_000L)
                }
            }
        } catch (error: Exception) {
            publishStatus(getString(R.string.status_relay_start_failed, stage, safeFailureClass(error)))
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
            publishStatus(getString(R.string.status_peer_mismatch))
            client.acknowledge(phoneId, listOf(envelope.id))
            return
        }
        val message = runCatching {
            JSONObject(RelayCrypto.open(envelope, openClawPublicKey, identity.publicKey, identity.privateKey))
        }.getOrElse {
            publishStatus(getString(R.string.status_envelope_rejected))
            client.acknowledge(phoneId, listOf(envelope.id))
            return
        }
        val requestId = message.optString("requestId")
        val prompt = message.optString("prompt")
        if (message.optInt("v") != 1 || message.optString("type") != "muse_request" ||
            !UUID.matches(requestId) || prompt.isBlank() || prompt.length > 8_000) {
            publishStatus(getString(R.string.status_request_invalid))
            client.acknowledge(phoneId, listOf(envelope.id))
            return
        }
        if (replay.contains(requestId)) {
            publishStatus(getString(R.string.status_request_replay))
            client.acknowledge(phoneId, listOf(envelope.id))
            return
        }
        // Persist before touching Muse so queue redelivery cannot send the prompt twice after a crash.
        if (!replay.markProcessed(requestId)) {
            publishStatus(getString(R.string.status_request_replay))
            client.acknowledge(phoneId, listOf(envelope.id))
            return
        }
        val answer = requestMuse(requestId, prompt) ?: run {
            client.acknowledge(phoneId, listOf(envelope.id))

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
        publishStatus(getString(R.string.status_answer_returned))
    }

    private fun requestMuse(requestId: String, prompt: String): String? {
        val answer = dispatchAndAwait(requestId, prompt)
        if (answer != null) return answer
        // Auto-launch is reserved for explicit remote prompts that found no Muse
        // window (WRONG_WINDOW covers backgrounded and not-running Muse). Every
        // other failure stays fail-closed; background polling never launches.
        if (!MuseLaunchPolicy.shouldAutoLaunch(lastDispatchError) || stopping.get()) return null
        publishStatus("Muse-Diagnose: WRONG_WINDOW – starte Muse fuer Remote-Prompt.")
        if (!launchMuseForRemotePrompt()) return null
        val deadline = android.os.SystemClock.elapsedRealtime() + MuseLaunchPolicy.LAUNCH_WAIT_MS
        while (!stopping.get()) {
            try {
                Thread.sleep(MuseLaunchPolicy.RETRY_INTERVAL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
            val retry = dispatchAndAwait(requestId, prompt)
            if (retry != null) return retry
            if (!MuseLaunchPolicy.shouldKeepWaiting(lastDispatchError)) return null
            if (android.os.SystemClock.elapsedRealtime() >= deadline) break
        }
        publishStatus("Muse-Diagnose: WRONG_WINDOW.")
        return null
    }

    /**
     * Launch Muse only for an explicit remote prompt. When the screen is off or
     * the keyguard is locked, route through the no-UI MuseLaunchActivity so the
     * screen wakes and the keyguard is dismissed (or the user unlocks) before
     * Muse comes to the foreground; Muse content never shows over the lock screen.
     */
    private fun launchMuseForRemotePrompt(): Boolean {
        val power = getSystemService(PowerManager::class.java)
        val keyguard = getSystemService(KeyguardManager::class.java)
        val intent = if (!power.isInteractive || keyguard.isKeyguardLocked) {
            Intent(this, MuseLaunchActivity::class.java)
        } else {
            packageManager.getLaunchIntentForPackage(MUSE_PACKAGE)
        }
        if (intent == null) {
            publishStatus("Muse-Diagnose: MUSE_LAUNCH_FAILED (NO_LAUNCH_INTENT).")
            return false
        }
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
        } catch (error: Exception) {
            publishStatus("Muse-Diagnose: MUSE_LAUNCH_FAILED (${error.javaClass.simpleName}).")
            false
        }
    }

    private fun dispatchAndAwait(requestId: String, prompt: String): String? = synchronized(museMutex) {
        val latch = CountDownLatch(1)
        activeAnswer = null
        activeError = null
        activeRequestId = requestId
        activeLatch = latch
        lastDispatchError = null
        sendBroadcast(Intent(MuseAccessibilityService.ACTION_SUBMIT_PROMPT)
            .setPackage(packageName)
            .putExtra(MuseAccessibilityService.EXTRA_REQUEST_ID, requestId)
            .putExtra(MuseAccessibilityService.EXTRA_PROMPT, prompt))
        try {
            when {
                !latch.await(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS) -> {
                    lastDispatchError = "UI_TIMEOUT"
                    publishStatus("Muse-Diagnose: UI_TIMEOUT.")
                    null
                }
                activeError != null -> {
                    lastDispatchError = activeError
                    publishStatus("Muse-Diagnose: " + (activeError?.takeIf { it in setOf("INVALID_REQUEST", "BUSY", "WRONG_WINDOW", "COMPOSER_MISSING", "DRAFT_PRESENT", "SET_TEXT_FAILED", "SEND_PARENT_MISSING", "SEND_NOT_UNIQUE", "CLICK_FAILED", "UI_EXCEPTION") } ?: "UI_REJECTED") + ".")
                    null
                }
                else -> activeAnswer?.takeIf { it.isNotBlank() }.also {
                    if (it == null) publishStatus("Muse-Diagnose: UI_EMPTY.")
                }
            }
        } finally {
            activeRequestId = null
            activeAnswer = null
            activeError = null
            activeLatch = null
        }
    }

    private fun deliverPending(client: RelayHttpClient, phoneId: String) {
        val pending = journal.load() ?: return
        client.postEnvelope(pending.responseEnvelope)
        client.acknowledge(phoneId, listOf(pending.requestEnvelopeId))
        replay.markProcessed(pending.requestId)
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
        if (status.startsWith("Muse-Diagnose: ")) android.util.Log.i("MuseBridgeDiag", status)
        sendBroadcast(Intent(ACTION_STATUS).setPackage(packageName).putExtra(EXTRA_STATUS, status))
    }

    override fun onDestroy() {
        stopping.set(true)
        synchronized(this) { client?.cancel() }
        worker.shutdownNow()
        runCatching { unregisterReceiver(accessibilityResults) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
