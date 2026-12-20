package org.openclaw.musebridge

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat

/** Reads one visible Muse answer after an explicit local request. */
class MuseAccessibilityService : AccessibilityService() {
    companion object {
        const val REMOTE_AUTOMATION_AVAILABLE = false
        const val ACTION_READ_LATEST = "org.openclaw.musebridge.MUSE_READ_LATEST"
        const val ACTION_SUBMIT_PROMPT = "org.openclaw.musebridge.MUSE_SUBMIT_PROMPT"
        const val ACTION_RESULT = "org.openclaw.musebridge.MUSE_RESULT"
        const val ACTION_CLOWY_FORWARDED = "org.openclaw.musebridge.CLOWY_FORWARDED"
        const val ACTION_REMOTE_RESULT = "org.openclaw.musebridge.MUSE_REMOTE_RESULT"
        const val EXTRA_TEXT = "text"
        const val EXTRA_ERROR = "error"
        const val EXTRA_REQUEST_ID = "requestId"
        const val EXTRA_PROMPT = "prompt"
        private const val MUSE_PACKAGE = "com.facebook.aura"
        private const val MAX_ANSWER_CHARS = 8_000
        private const val READ_TIMEOUT_MS = 30_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val clowyOutbox by lazy { ClowyOutbox(this) }
    private var pendingClowyCheck: Runnable? = null
    private var manualReadPending = false
    private val expireRead = Runnable {
        if (manualReadPending) {
            manualReadPending = false
            publishError("Muse wurde nicht rechtzeitig geöffnet.")
        }
    }

    private val requestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_READ_LATEST -> {
                    manualReadPending = true
                    handler.removeCallbacks(expireRead)
                    handler.postDelayed(expireRead, READ_TIMEOUT_MS)
                    readLatestAnswer()
                }
                ACTION_SUBMIT_PROMPT -> publishRemoteResult(
                    intent.getStringExtra(EXTRA_REQUEST_ID).orEmpty(),
                    error = "Muse-Fernsteuerung ist bis zur sicheren Antwortzuordnung deaktiviert.",
                )
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val filter = IntentFilter().apply {
            addAction(ACTION_READ_LATEST)
            addAction(ACTION_SUBMIT_PROMPT)
        }
        ContextCompat.registerReceiver(this, requestReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.packageName?.toString() != MUSE_PACKAGE) return
        if (manualReadPending) readLatestAnswer()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        ) {
            scheduleClowyCheck()
        }
    }

    /**
     * Natural relay flow: when Sven tells Muse "sag mal Clowy ...", forward the
     * instruction through the encrypted reverse channel. Debounced, deduplicated,
     * fail-closed; only explicit Clowy relay intents are ever sent. Independent of
     * the (disabled) remote prompt automation.
     */
    private fun scheduleClowyCheck() {
        pendingClowyCheck?.let(handler::removeCallbacks)
        val check = Runnable { checkForClowyRequest() }
        pendingClowyCheck = check
        handler.postDelayed(check, 800L)
    }

    private fun checkForClowyRequest() {
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != MUSE_PACKAGE) {
            root.recycle()
            return
        }
        try {
            val userText = latestUserMessage(root) ?: return
            val instruction = ClowyIntent.extractInstruction(userText) ?: return
            val hash = sha256Hex(instruction)
            val prefs = getSharedPreferences("clowy_forwarded", MODE_PRIVATE)
            val recent = runCatching { org.json.JSONArray(prefs.getString("recent", "[]")) }
                .getOrDefault(org.json.JSONArray())
            for (i in 0 until recent.length()) {
                if (recent.optString(i) == hash) return
            }
            // Mark before sending: at-most-once delivery; unmark on failure so a
            // later content change can retry.
            recent.put(hash)
            while (recent.length() > 64) recent.remove(0)
            prefs.edit().putString("recent", recent.toString()).apply()
            clowyOutbox.send("Sven via Muse: " + instruction) { result ->
                result.onSuccess {
                    android.util.Log.i("MuseBridgeDiag", "Clowy intent forwarded (" + instruction.length + " chars)")
                    sendBroadcast(Intent(ACTION_CLOWY_FORWARDED).setPackage(packageName).putExtra(EXTRA_TEXT, instruction))
                }.onFailure { error ->
                    val rollback = runCatching { org.json.JSONArray(prefs.getString("recent", "[]")) }
                        .getOrDefault(org.json.JSONArray())
                    val kept = org.json.JSONArray()
                    for (i in 0 until rollback.length()) {
                        if (rollback.optString(i) != hash) kept.put(rollback.optString(i))
                    }
                    prefs.edit().putString("recent", kept.toString()).apply()
                    android.util.Log.w("MuseBridgeDiag", "Clowy forward failed: " + error.message)
                }
            }
        } catch (error: Exception) {
            android.util.Log.w("MuseBridgeDiag", "Clowy check failed: " + error.message)
        } finally {
            root.recycle()
        }
    }

    private fun latestUserMessage(root: AccessibilityNodeInfo): String? {
        var last: AccessibilityNodeInfo? = null
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 20) return
            if (node.viewIdResourceName?.substringAfterLast('/') == "hatch-message-user") {
                last?.recycle()
                last = AccessibilityNodeInfo.obtain(node)
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                visit(child, depth + 1)
                child.recycle()
            }
        }
        visit(root, 0)
        val node = last ?: return null
        return try { visibleText(node).takeIf(String::isNotBlank) } finally { node.recycle() }
    }

    private fun sha256Hex(text: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    override fun onInterrupt() {
        manualReadPending = false
        handler.removeCallbacks(expireRead)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(requestReceiver) }
        super.onDestroy()
    }

    private fun readLatestAnswer() {
        val root = rootInActiveWindow
        if (root == null || root.packageName?.toString() != MUSE_PACKAGE) {
            root?.recycle()
            return
        }
        manualReadPending = false
        handler.removeCallbacks(expireRead)
        try {
            val answers = mutableListOf<AccessibilityNodeInfo>()
            collectLatestAnswers(root, 0, answers)
            val text = try { answers.singleOrNull()?.let(::visibleText) } finally { answers.forEach { it.recycle() } }
            if (text.isNullOrBlank()) publishError("Keine lesbare aktuelle Muse-Antwort gefunden.")
            else sendBroadcast(Intent(ACTION_RESULT).setPackage(packageName).putExtra(EXTRA_TEXT, text.take(MAX_ANSWER_CHARS)))
        } finally {
            root.recycle()
        }
    }

    private fun collectLatestAnswers(node: AccessibilityNodeInfo, depth: Int, out: MutableList<AccessibilityNodeInfo>) {
        if (depth > 20 || !node.isVisibleToUser) return
        if (node.viewIdResourceName?.substringAfterLast('/') == "hatch-message-assistant-latest") {
            out.add(AccessibilityNodeInfo.obtain(node))
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectLatestAnswers(child, depth + 1, out)
            child.recycle()
        }
    }

    private fun visibleText(node: AccessibilityNodeInfo): String {
        val out = StringBuilder()
        fun visit(current: AccessibilityNodeInfo, depth: Int) {
            if (depth > 12 || out.length >= MAX_ANSWER_CHARS || !current.isVisibleToUser) return
            current.text?.toString()?.takeIf(String::isNotBlank)?.let { value ->
                if (out.isNotEmpty()) out.append('\n')
                out.append(value.take(MAX_ANSWER_CHARS - out.length))
            }
            for (i in 0 until current.childCount) {
                val child = current.getChild(i) ?: continue
                visit(child, depth + 1)
                child.recycle()
            }
        }
        visit(node, 0)
        return out.toString().trim()
    }

    private fun publishError(message: String) {
        sendBroadcast(Intent(ACTION_RESULT).setPackage(packageName).putExtra(EXTRA_ERROR, message))
    }

    private fun publishRemoteResult(requestId: String, answer: String? = null, error: String? = null) {
        sendBroadcast(Intent(ACTION_REMOTE_RESULT).setPackage(packageName)
            .putExtra(EXTRA_REQUEST_ID, requestId)
            .putExtra(EXTRA_TEXT, answer)
            .putExtra(EXTRA_ERROR, error))
    }
}
