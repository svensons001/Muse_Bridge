package org.openclaw.musebridge

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.Manifest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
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
    companion object {
        private const val RELAY_NOTIFICATION_PERMISSION_REQUEST = 4218
        private const val HOME_SHORTCUT_ID = "muse-bridge-home"
        private const val HOME_SHORTCUT_PREFS = "launcher_shortcut"
        private const val HOME_SHORTCUT_PROMPTED = "first_launch_prompted"
        internal const val AUTO_START_PREFS = "relay_autostart"
        internal const val AUTO_START_KEY = "auto_start"
        private const val ONBOARDING_PREFS = "onboarding"
        private const val ONBOARDING_DONE = "background_choice_done"
    }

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
            setStatus("An Clowy weitergeleitet: ${text.take(120)}")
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
        findViewById<com.google.android.material.button.MaterialButton>(R.id.addHomeScreenShortcut).setOnClickListener {
            requestHomeScreenShortcut(firstLaunch = false)
        }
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
                val old = configStore.load()
                val tokenField = findViewById<EditText>(R.id.relayToken).text.toString()
                val config = RelayPhoneConfig(
                    relayUrl = findViewById<EditText>(R.id.relayUrl).text.toString().trim(),
                    relayToken = tokenField.ifBlank { old?.relayToken ?: "" },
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
            autoStartPrefs().edit().putBoolean(AUTO_START_KEY, false).apply()
            findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.autoStartRelay).isChecked = false
            setStatus("Relay wurde gestoppt.")
        }

        val autoStartSwitch = findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.autoStartRelay)
        autoStartSwitch.isChecked = autoStartPrefs().getBoolean(AUTO_START_KEY, false)
        autoStartSwitch.setOnCheckedChangeListener(autoStartListener)

        registerReceiver(museResults, IntentFilter(MuseAccessibilityService.ACTION_RESULT), Context.RECEIVER_NOT_EXPORTED)
        registerReceiver(clowyForwards, IntentFilter(MuseAccessibilityService.ACTION_CLOWY_FORWARDED), Context.RECEIVER_NOT_EXPORTED)
        requestHomeScreenShortcut(firstLaunch = true)
        registerReceiver(relayStatuses, IntentFilter(RelayBridgeService.ACTION_STATUS), Context.RECEIVER_NOT_EXPORTED)
        if (autoStartPrefs().getBoolean(AUTO_START_KEY, false)) startRelayBridge()
        showOnboardingIfNeeded()
    }

    private val autoStartListener = android.widget.CompoundButton.OnCheckedChangeListener { _, checked ->
        autoStartPrefs().edit().putBoolean(AUTO_START_KEY, checked).apply()
        if (checked) {
            startRelayBridge()
            requestIgnoreBatteryOptimizations()
        } else {
            stopService(Intent(this, RelayBridgeService::class.java))
            setStatus("Relay wurde gestoppt und Auto-Start deaktiviert.")
        }
    }

    /** One-time first-start choice: keep polling in the background or only while the app is open. */
    private fun showOnboardingIfNeeded() {
        val prefs = getSharedPreferences(ONBOARDING_PREFS, MODE_PRIVATE)
        if (prefs.getBoolean(ONBOARDING_DONE, false)) return
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Im Hintergrund weiterlaufen?")
            .setMessage(
                "Die App kann den Relay-Dienst dauerhaft im Hintergrund halten (mit sichtbarer Benachrichtigung), " +
                    "damit Anfragen auch bei geschlossener App ankommen. Dafür wird die Akku-Optimierung für die App aufgehoben.\n\n" +
                    "Alternativ läuft der Dienst nur, solange die App geöffnet ist.\n\n" +
                    "Hinweis: Bei manchen Herstellern (Xiaomi, Samsung, Huawei) muss zusätzlich der Autostart " +
                    "in den Hersteller-Einstellungen erlaubt werden."
            )
            .setCancelable(false)
            .setPositiveButton("Im Hintergrund weiterlaufen (empfohlen)") { _, _ -> applyBackgroundChoice(prefs, true) }
            .setNegativeButton("Nur wenn ich die App öffne") { _, _ -> applyBackgroundChoice(prefs, false) }
            .show()
    }

    private fun applyBackgroundChoice(prefs: SharedPreferences, background: Boolean) {
        prefs.edit().putBoolean(ONBOARDING_DONE, true).apply()
        autoStartPrefs().edit().putBoolean(AUTO_START_KEY, background).apply()
        val autoStartSwitch = findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.autoStartRelay)
        autoStartSwitch.setOnCheckedChangeListener(null)
        autoStartSwitch.isChecked = background
        autoStartSwitch.setOnCheckedChangeListener(autoStartListener)
        if (background) {
            requestIgnoreBatteryOptimizations()
            startRelayIfConfigured()
        } else {
            setStatus("Relay läuft nur, solange Muse Bridge geöffnet ist.")
        }
    }

    /** Starts the foreground service only when a relay configuration already exists. */
    private fun startRelayIfConfigured() {
        val configured = runCatching { configStore.load() }.getOrNull() != null
        if (!configured) {
            setStatus("Noch keine Relay-Konfiguration gespeichert – der Dienst startet nach dem Speichern.")
            return
        }
        startRelayBridge()
    }

    private fun autoStartPrefs() = getSharedPreferences(AUTO_START_PREFS, MODE_PRIVATE)

    /** Asks once for the battery-optimization exemption so the relay survives idle/doze. */
    private fun requestIgnoreBatteryOptimizations() {
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (power.isIgnoringBatteryOptimizations(packageName)) return
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName"),
        )
        runCatching { startActivity(intent) }
            .onFailure { setStatus("Akku-Ausnahme konnte nicht geöffnet werden. Setze sie manuell in den App-Einstellungen.") }
    }

    private fun requestHomeScreenShortcut(firstLaunch: Boolean) {
        val manager = getSystemService(ShortcutManager::class.java) ?: return
        if (manager.pinnedShortcuts.any { it.id == HOME_SHORTCUT_ID }) return

        val prefs = getSharedPreferences(HOME_SHORTCUT_PREFS, MODE_PRIVATE)
        if (firstLaunch && prefs.getBoolean(HOME_SHORTCUT_PROMPTED, false)) return
        if (!manager.isRequestPinShortcutSupported) {
            setStatus("Der Launcher unterstützt keine direkte Homescreen-Verknüpfung. Du findest Muse Bridge in der App-Übersicht.")
            if (firstLaunch) prefs.edit().putBoolean(HOME_SHORTCUT_PROMPTED, true).apply()
            return
        }

        val shortcut = ShortcutInfo.Builder(this, HOME_SHORTCUT_ID)
            .setShortLabel(getString(R.string.app_name))
            .setLongLabel(getString(R.string.shortcut_open_chat))
            .setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
            .setIntent(Intent(Intent.ACTION_MAIN).setClass(this, MainActivity::class.java))
            .build()
        val requested = runCatching { manager.requestPinShortcut(shortcut, null) }.getOrDefault(false)
        if (firstLaunch) prefs.edit().putBoolean(HOME_SHORTCUT_PROMPTED, true).apply()
        setStatus(
            if (requested) "Bitte bestätige im Launcher, Muse Bridge zum Startbildschirm hinzuzufügen."
            else "Homescreen-Verknüpfung konnte nicht angefragt werden. Nutze den Knopf erneut oder öffne Muse Bridge aus der App-Übersicht."
        )
    }

    private fun sendMessageToClowy() {
        val text = findViewById<EditText>(R.id.messageToClowy).text.toString().trim()
        if (text.isEmpty()) {
            setStatus("Bitte erst eine Nachricht eingeben.")
            return
        }
        setStatus("Nachricht wird verschlüsselt an Clowy gesendet …")
        ClowyOutbox(this).send(text) { result ->
            runOnUiThread {
                result.onSuccess {
                    findViewById<EditText>(R.id.messageToClowy).text.clear()
                    setStatus("Nachricht an Clowy gesendet. Clowy wird geweckt und antwortet im Haupt-Chat.")
                }.onFailure { setStatus("Senden fehlgeschlagen: ${it.message}") }
            }
        }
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
