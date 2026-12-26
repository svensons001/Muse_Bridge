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
            updateAccessibilityWarning()
        }
    }

    private val museResults = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val answer = intent?.getStringExtra(MuseAccessibilityService.EXTRA_TEXT)
            val error = intent?.getStringExtra(MuseAccessibilityService.EXTRA_ERROR)
            findViewById<TextView>(R.id.museBridgeStatus).text = if (answer != null) getString(R.string.status_muse_answer_read) else error ?: getString(R.string.status_muse_result_empty)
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
        findViewById<com.google.android.material.button.MaterialButton>(R.id.openAccessibilitySettings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.openMuse).setOnClickListener {
            packageManager.getLaunchIntentForPackage("com.facebook.aura")?.let { startActivity(it) }
                ?: findViewById<TextView>(R.id.museBridgeStatus).setText(R.string.status_muse_missing)
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.readMuseAnswer).setOnClickListener {
            findViewById<TextView>(R.id.museBridgeStatus).text = getString(R.string.status_reading_answer)
            sendBroadcast(Intent(MuseAccessibilityService.ACTION_READ_LATEST).setPackage(packageName))
        }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.createRelayIdentity).setOnClickListener {
            runCatching { identityStore.getOrCreate() }
                .onSuccess { identity ->
                    findViewById<TextView>(R.id.relayIdentityId).text = getString(R.string.status_device_id, identity.id)
                    findViewById<EditText>(R.id.phonePublicKey).setText(identity.publicKeyPem())
                    setStatus(getString(R.string.status_identity_ready))
                }
                .onFailure { setStatus(getString(R.string.status_identity_failed, it.message ?: "unknown")) }
        }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.copyPhonePublicKey).setOnClickListener {
            val text = findViewById<EditText>(R.id.phonePublicKey).text.toString().trim()
            if (text.isBlank()) {
                setStatus(getString(R.string.status_identity_missing))
            } else {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Muse Bridge public key", text))
                setStatus(getString(R.string.status_public_key_copied))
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
                findViewById<TextView>(R.id.relayIdentityId).text = getString(R.string.status_device_id, identity.id)
            }.onSuccess {
                findViewById<EditText>(R.id.relayToken).text.clear()
                setStatus(getString(R.string.status_config_saved))
            }.onFailure { setStatus(getString(R.string.status_config_save_failed, it.message ?: "unknown")) }
        }

        runCatching { configStore.load() }.onSuccess { config ->
            if (config != null) {
                findViewById<EditText>(R.id.relayUrl).setText(config.relayUrl)
                findViewById<EditText>(R.id.openClawPublicKey).setText(config.openClawPublicKeyPem)
                findViewById<EditText>(R.id.relayToken).hint = "Token gespeichert (verdeckt); leer lassen zum Beibehalten"
                runCatching { identityStore.getOrCreate() }.onSuccess {
                    findViewById<TextView>(R.id.relayIdentityId).text = getString(R.string.status_device_id, it.id)
                }
            }
        }.onFailure { setStatus(getString(R.string.status_config_unreadable)) }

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
            setStatus(getString(R.string.status_relay_stopped))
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
            setStatus(getString(R.string.status_relay_stopped_autostart))
        }
    }

    /** One-time first-start choice: keep polling in the background or only while the app is open. */
    private fun showOnboardingIfNeeded() {
        val prefs = getSharedPreferences(ONBOARDING_PREFS, MODE_PRIVATE)
        if (prefs.getBoolean(ONBOARDING_DONE, false)) return
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_background_title)
            .setMessage(R.string.dialog_background_message)
            .setCancelable(false)
            .setPositiveButton(R.string.dialog_background_positive) { _, _ -> applyBackgroundChoice(prefs, true) }
            .setNegativeButton(R.string.dialog_background_negative) { _, _ -> applyBackgroundChoice(prefs, false) }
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
            setStatus(getString(R.string.status_foreground_only))
        }
    }

    /** Starts the foreground service only when a relay configuration already exists. */
    private fun startRelayIfConfigured() {
        val configured = runCatching { configStore.load() }.getOrNull() != null
        if (!configured) {
            setStatus(getString(R.string.status_no_config))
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
            .onFailure { setStatus(getString(R.string.status_battery_dialog_failed)) }
    }

    private fun requestHomeScreenShortcut(firstLaunch: Boolean) {
        val manager = getSystemService(ShortcutManager::class.java) ?: return
        if (manager.pinnedShortcuts.any { it.id == HOME_SHORTCUT_ID }) return

        val prefs = getSharedPreferences(HOME_SHORTCUT_PREFS, MODE_PRIVATE)
        if (firstLaunch && prefs.getBoolean(HOME_SHORTCUT_PROMPTED, false)) return
        if (!manager.isRequestPinShortcutSupported) {
            setStatus(getString(R.string.status_launcher_no_shortcut))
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
            if (requested) getString(R.string.status_shortcut_requested)
            else getString(R.string.status_shortcut_failed)
        )
    }

    private fun sendMessageToClowy() {
        val text = findViewById<EditText>(R.id.messageToClowy).text.toString().trim()
        if (text.isEmpty()) {
            setStatus(getString(R.string.status_message_empty))
            return
        }
        setStatus(getString(R.string.status_sending))
        ClowyOutbox(this).send(text) { result ->
            runOnUiThread {
                result.onSuccess {
                    findViewById<EditText>(R.id.messageToClowy).text.clear()
                    setStatus(getString(R.string.status_message_sent))
                }.onFailure { setStatus(getString(R.string.status_send_failed, it.message ?: "unknown")) }
            }
        }
    }

    private fun startRelayBridge() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), RELAY_NOTIFICATION_PERMISSION_REQUEST)
            setStatus(getString(R.string.status_notification_permission))
            return
        }
        ContextCompat.startForegroundService(this, Intent(this, RelayBridgeService::class.java))
        setStatus(getString(R.string.status_relay_starting))
    }

    @Deprecated("Use platform permission flow for this minSdk-compatible Activity")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != RELAY_NOTIFICATION_PERMISSION_REQUEST) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRelayBridge()
        else setStatus(getString(R.string.status_relay_not_started_permission))
    }

    private fun setStatus(text: String) {
        findViewById<TextView>(R.id.museBridgeStatus).text = text
    }

    override fun onResume() {
        super.onResume()
        updateAccessibilityWarning()
    }

    /** The relay cannot work without the accessibility service, so keep it visible. */
    private fun updateAccessibilityWarning() {
        val banner = findViewById<View>(R.id.accessibilityWarning)
        banner.visibility = if (museAccessibilityEnabled()) View.GONE else View.VISIBLE
    }

    private fun museAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val expected = "$packageName/${MuseAccessibilityService::class.java.name}"
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    override fun onDestroy() {
        unregisterReceiver(museResults)
        unregisterReceiver(clowyForwards)
        unregisterReceiver(relayStatuses)
        super.onDestroy()
    }
}
