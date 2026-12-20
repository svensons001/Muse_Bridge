package org.openclaw.musebridge

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.Manifest
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

class MainActivity : AppCompatActivity() {
    companion object { private const val RELAY_NOTIFICATION_PERMISSION_REQUEST = 4218 }

    private val relayStatuses = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent?.getStringExtra(RelayBridgeService.EXTRA_STATUS)?.let(::setStatus)
        }
    }

    private val museResults = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val answer = intent?.getStringExtra(MuseAccessibilityService.EXTRA_TEXT)
            val error = intent?.getStringExtra(MuseAccessibilityService.EXTRA_ERROR)
            findViewById<TextView>(R.id.museBridgeStatus).text = if (answer != null) "Muse-Antwort lokal gelesen." else error ?: "Muse-Ergebnis leer."
            if (answer != null) findViewById<TextView>(R.id.museAnswer).text = answer
        }
    }

    private val clowyForwards = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val text = intent?.getStringExtra(MuseAccessibilityService.EXTRA_TEXT).orEmpty()
            setStatus("An Clowy weitergeleitet: " + text.take(120))
        }
    }

    private val identityStore by lazy { RelayIdentityStore(applicationContext) }
    private val configStore by lazy { RelayPhoneConfigStore(applicationContext) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_muse_bridge)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        val root = findViewById<View>(R.id.museBridgeRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(view.paddingLeft, safe.top + 24, view.paddingRight, safe.bottom + 24)
            insets
        }
        ViewCompat.requestApplyInsets(root)
        findViewById<com.google.android.material.button.MaterialButton>(R.id.enableMuseAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.openMuse).setOnClickListener {
            packageManager.getLaunchIntentForPackage("com.facebook.aura")?.let { startActivity(it) }
                ?: findViewById<TextView>(R.id.museBridgeStatus).setText("Muse-App ist nicht installiert.")
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.readMuseAnswer).setOnClickListener {
            findViewById<TextView>(R.id.museBridgeStatus).text = "Muse-Antwort wird nach deiner Aktion gelesen …"
            sendBroadcast(Intent(MuseAccessibilityService.ACTION_READ_LATEST).setPackage(packageName))
            packageManager.getLaunchIntentForPackage("com.facebook.aura")?.let { startActivity(it) }
        }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.createRelayIdentity).setOnClickListener {
            runCatching { identityStore.getOrCreate() }
                .onSuccess { identity ->
                    findViewById<TextView>(R.id.relayIdentityId).text = "Geräte-ID: ${identity.id}"
                    findViewById<EditText>(R.id.phonePublicKey).setText(identity.publicKeyPem())
                    setStatus("Handy-Identität bereit. Den öffentlichen Schlüssel kannst du für das Pairing weitergeben.")
                }
                .onFailure { setStatus("Identität konnte nicht geladen werden: ${it.message}") }
        }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.copyPhonePublicKey).setOnClickListener {
            val text = findViewById<EditText>(R.id.phonePublicKey).text.toString().trim()
            if (text.isBlank()) {
                setStatus("Erzeuge zuerst die Handy-Identität.")
            } else {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Muse Bridge public key", text))
                setStatus("Öffentlicher Handy-Schlüssel in die Zwischenablage kopiert.")
            }
        }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.saveRelayConfig).setOnClickListener {
            runCatching {
                val identity = identityStore.getOrCreate()
                val tokenField = findViewById<EditText>(R.id.relayToken).text.toString()
                val config = RelayPhoneConfig(
                    relayUrl = findViewById<EditText>(R.id.relayUrl).text.toString().trim(),
                    relayToken = tokenField.ifBlank { configStore.load()?.relayToken ?: "" },
                    openClawPublicKeyPem = findViewById<EditText>(R.id.openClawPublicKey).text.toString().trim(),
                )
                configStore.save(config)
                findViewById<TextView>(R.id.relayIdentityId).text = "Geräte-ID: ${identity.id}"
            }.onSuccess {
                findViewById<EditText>(R.id.relayToken).text.clear()
                setStatus("Relay-Konfiguration verschlüsselt auf dem Gerät gespeichert. Noch keine Verbindung aktiv.")
            }.onFailure { setStatus("Konfiguration nicht gespeichert: ${it.message}") }
        }

        runCatching { configStore.load() }.onSuccess { config ->
            if (config != null) {
                findViewById<EditText>(R.id.relayUrl).setText(config.relayUrl)
                findViewById<EditText>(R.id.openClawPublicKey).setText(config.openClawPublicKeyPem)
                findViewById<EditText>(R.id.relayToken).hint = "Token gespeichert (verdeckt); leer lassen zum Beibehalten"
                runCatching { identityStore.getOrCreate() }.onSuccess {
                    findViewById<TextView>(R.id.relayIdentityId).text = "Geräte-ID: ${it.id}"
                }
            }
        }.onFailure { setStatus("Gespeicherte Relay-Konfiguration ist nicht lesbar; bitte neu einrichten.") }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.startRelayBridge).setOnClickListener {
            startRelayBridge()
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.sendToClowy).setOnClickListener {
            sendMessageToClowy()
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.stopRelayBridge).setOnClickListener {
            stopService(Intent(this, RelayBridgeService::class.java))
            setStatus("Relay wurde gestoppt.")
        }

        ContextCompat.registerReceiver(this, museResults, IntentFilter(MuseAccessibilityService.ACTION_RESULT), ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.registerReceiver(this, relayStatuses, IntentFilter(RelayBridgeService.ACTION_STATUS), ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.registerReceiver(this, clowyForwards, IntentFilter(MuseAccessibilityService.ACTION_CLOWY_FORWARDED), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun sendMessageToClowy() {
        val text = findViewById<EditText>(R.id.messageToClowy).text.toString().trim()
        if (text.isEmpty()) {
            setStatus("Bitte erst eine Nachricht eingeben.")
            return
        }
        if (text.length > 8000) {
            setStatus("Nachricht zu lang (max. 8000 Zeichen).")
            return
        }
        val config = runCatching { configStore.load() }.getOrNull()
        if (config == null) {
            setStatus("Keine Relay-Konfiguration gespeichert – bitte zuerst einrichten.")
            return
        }
        setStatus("Nachricht wird verschlüsselt an Clowy gesendet …")
        Thread {
            val result = runCatching {
                val identity = identityStore.getOrCreate()
                val recipient = RelayCrypto.publicKeyFromPem(config.openClawPublicKeyPem)
                val messageJson = org.json.JSONObject()
                    .put("v", 1)
                    .put("type", "user_message")
                    .put("messageId", java.util.UUID.randomUUID().toString())
                    .put("text", text)
                    .toString()
                val envelope = RelayCrypto.seal(identity.publicKey, identity.privateKey, recipient, messageJson)
                RelayHttpClient(config.relayUrl, config.relayToken).postEnvelope(envelope)
            }
            runOnUiThread {
                result.onSuccess {
                    findViewById<EditText>(R.id.messageToClowy).text.clear()
                    setStatus("Nachricht an Clowy gesendet. Clowy wird geweckt und antwortet im Haupt-Chat.")
                }.onFailure { setStatus("Senden fehlgeschlagen: ${it.message}") }
            }
        }.start()
    }

    private fun startRelayBridge() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), RELAY_NOTIFICATION_PERMISSION_REQUEST)
            setStatus("Benachrichtigungsfreigabe wird benötigt, damit der laufende Relay-Dienst sichtbar bleibt.")
            return
        }
        ContextCompat.startForegroundService(this, Intent(this, RelayBridgeService::class.java))
        setStatus("Relay-Dienst startet; Konfiguration und Muse-Zugriff werden geprüft.")
    }

    @Deprecated("Use platform permission flow for this minSdk-compatible Activity")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != RELAY_NOTIFICATION_PERMISSION_REQUEST) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRelayBridge()
        else setStatus("Relay-Dienst nicht gestartet: Benachrichtigungsfreigabe wurde nicht erteilt.")
    }

    private fun setStatus(text: String) {
        findViewById<TextView>(R.id.museBridgeStatus).text = text
    }

    override fun onDestroy() {
        unregisterReceiver(museResults)
        unregisterReceiver(clowyForwards)
        unregisterReceiver(relayStatuses)
        super.onDestroy()
    }
}
