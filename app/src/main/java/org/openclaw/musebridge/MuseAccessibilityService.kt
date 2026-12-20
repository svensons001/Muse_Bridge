package org.openclaw.musebridge

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** Reads only Muse's latest-answer container; remote prompts require an explicit running bridge. */
class MuseAccessibilityService : AccessibilityService() {
    companion object {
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
        private const val MAX_PROMPT_CHARS = 8_000
        private const val ANSWER_TIMEOUT_MS = 90_000L
        private val requestIdPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
        private val sendLabels = setOf("send", "send message", "send prompt", "submit", "senden", "nachricht senden", "absenden")
    }

    private val handler = Handler(Looper.getMainLooper())
    private val clowyOutbox by lazy { ClowyOutbox(this) }
    private var pendingClowyCheck: Runnable? = null
    private var activeRemoteRequestId: String? = null
    private var lastBridgeDraft: String? = null
    private var baselineAnswer: String? = null
    private var candidateAnswer: String? = null
    private var stableAnswerReads = 0
    private var answerStartedAt = 0L

    private val requestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_READ_LATEST -> readLatestAnswer()
                ACTION_SUBMIT_PROMPT -> submitRemotePrompt(
                    intent.getStringExtra(EXTRA_REQUEST_ID).orEmpty(),
                    intent.getStringExtra(EXTRA_PROMPT).orEmpty(),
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
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(requestReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(requestReceiver, filter)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Observe only Muse package transitions; never retain or forward event text.
        if (event?.packageName?.toString() != MUSE_PACKAGE) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        ) {
            scheduleClowyCheck()
        }
    }

    /**
     * Natural relay flow: when Sven tells Muse "sag mal Clowy ...", forward the
     * instruction through the encrypted reverse channel. Debounced, deduplicated,
     * fail-closed; only explicit Clowy relay intents are ever sent.
     */
    private fun scheduleClowyCheck() {
        pendingClowyCheck?.let(handler::removeCallbacks)
        val check = Runnable { checkForClowyRequest() }
        pendingClowyCheck = check
        handler.postDelayed(check, 800L)
    }

    private fun checkForClowyRequest() {
        if (activeRemoteRequestId != null) return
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
            clowyOutbox.send("Sven via Muse: $instruction") { result ->
                result.onSuccess {
                    android.util.Log.i("MuseBridgeDiag", "Clowy intent forwarded (${instruction.length} chars)")
                    sendBroadcast(Intent(ACTION_CLOWY_FORWARDED).setPackage(packageName).putExtra(EXTRA_TEXT, instruction))
                }.onFailure { error ->
                    val rollback = runCatching { org.json.JSONArray(prefs.getString("recent", "[]")) }
                        .getOrDefault(org.json.JSONArray())
                    val kept = org.json.JSONArray()
                    for (i in 0 until rollback.length()) {
                        if (rollback.optString(i) != hash) kept.put(rollback.optString(i))
                    }
                    prefs.edit().putString("recent", kept.toString()).apply()
                    android.util.Log.w("MuseBridgeDiag", "Clowy forward failed: ${error.message}")
                }
            }
        } catch (error: Exception) {
            android.util.Log.w("MuseBridgeDiag", "Clowy check failed: ${error.message}")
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


    /** Muse window root even while the IME owns the active window (keyboard open). */
    private fun museRoot(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        if (active != null && active.packageName?.toString() == MUSE_PACKAGE) return active
        active?.recycle()
        for (window in windows) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = window.root ?: continue
            if (root.packageName?.toString() == MUSE_PACKAGE) return root
            root.recycle()
        }
        return null
    }

    private fun sha256Hex(text: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    override fun onInterrupt() {
        finishRemoteRequest(error = "Muse-Automation wurde unterbrochen.")
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(requestReceiver) }
        super.onDestroy()
    }

    private fun readLatestAnswer() {
        val root = museRoot()
        if (root == null || root.packageName?.toString() != MUSE_PACKAGE) {
            publishError("Muse muss im Vordergrund geöffnet sein.")
            root?.recycle()
            return
        }
        try {
            val answer = findLatestAnswer(root, 0)
            val text = answer?.let(::visibleText)
            answer?.recycle()
            if (text.isNullOrBlank()) publishError("Keine lesbare aktuelle Muse-Antwort gefunden.")
            else sendBroadcast(Intent(ACTION_RESULT).setPackage(packageName).putExtra(EXTRA_TEXT, text.take(MAX_ANSWER_CHARS)))
        } finally {
            root.recycle()
        }
    }

    private fun submitRemotePrompt(requestId: String, prompt: String) {
        if (!requestIdPattern.matches(requestId) || prompt.isBlank() || prompt.length > MAX_PROMPT_CHARS) {
            publishRemoteResult(requestId, error = "INVALID_REQUEST")
            return
        }
        if (activeRemoteRequestId != null) {
            publishRemoteResult(requestId, error = "BUSY")
            return
        }
        val root = museRoot()
        if (root == null || root.packageName?.toString() != MUSE_PACKAGE) {
            root?.recycle()
            publishRemoteResult(requestId, error = "WRONG_WINDOW")
            return
        }

        var composer: AccessibilityNodeInfo? = null
        try {
            val before = latestAnswer(root)
            composer = findNodeByViewId(root, "hatch-message-input", 0)
                ?: throw IllegalStateException("COMPOSER_MISSING")
            if (!composer.text.isNullOrBlank()) {
                // Recover only drafts this bridge itself left behind after a failed submit;
                // never touch text the user typed.
                if (composer.text?.toString() == lastBridgeDraft) clearComposer(composer)
                else throw IllegalStateException("DRAFT_PRESENT")
            }
            val setText = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, prompt)
            }
            // Focus first: an unfocused Muse composer can expose duplicate send nodes.
            composer.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (!composer.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setText)) {
                throw IllegalStateException("SET_TEXT_FAILED")
            }
            lastBridgeDraft = prompt
            baselineAnswer = before
            activeRemoteRequestId = requestId
            val start = android.os.SystemClock.elapsedRealtime()
            handler.post { awaitSendButton(requestId, prompt, start) }
        } catch (error: Exception) {
            publishRemoteResult(requestId, error = error.message?.takeIf {
                it in setOf("COMPOSER_MISSING", "DRAFT_PRESENT", "SET_TEXT_FAILED")
            } ?: "UI_EXCEPTION")
        } finally {
            composer?.recycle()
            root.recycle()
        }
    }

    private fun awaitSendButton(requestId: String, prompt: String, start: Long) {
        if (activeRemoteRequestId != requestId) return
        val root = museRoot()
        if (root == null || root.packageName?.toString() != MUSE_PACKAGE) {
            root?.recycle()
            finishRemoteRequest(error = "WRONG_WINDOW")
            return
        }
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        val composer = findNodeByViewId(root, "hatch-message-input", 0)
        try {
            val elapsed = android.os.SystemClock.elapsedRealtime() - start
            val current = composer?.text?.toString()
            if (!current.isNullOrEmpty() && current != prompt) {
                finishRemoteRequest(error = "DRAFT_PRESENT")
                return
            }
            collectSendButtons(root, 0, candidates)
            if (candidates.size > 1 && elapsed < 6_000L) {
                candidates.forEach { it.recycle() }
                candidates.clear()
                handler.postDelayed({ awaitSendButton(requestId, prompt, start) }, 200L)
                return
            }
            if (candidates.size > 1 || elapsed >= 6_000L) {
                if (current == prompt) composer?.let(::clearComposer)
                finishRemoteRequest(error = "SEND_NOT_UNIQUE")
                return
            }
            if (current != prompt || candidates.isEmpty()) {
                handler.postDelayed({ awaitSendButton(requestId, prompt, start) }, 100L)
                return
            }
            android.util.Log.i("MuseBridgeDiag", "Send button ready in ${elapsed}ms")
            if (!candidates.single().performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                if (composer?.refresh() == true && composer.text?.toString() == prompt) clearComposer(composer)
                finishRemoteRequest(error = "CLICK_FAILED")
                return
            }
            candidateAnswer = null
            stableAnswerReads = 0
            answerStartedAt = System.currentTimeMillis()
            handler.postDelayed(::pollForAnswer, 1000L)
        } finally {
            candidates.forEach { it.recycle() }
            composer?.recycle()
            root.recycle()
        }
    }

    private fun pollForAnswer() {
        val requestId = activeRemoteRequestId ?: return
        if (System.currentTimeMillis() - answerStartedAt > ANSWER_TIMEOUT_MS) {
            finishRemoteRequest(error = "Muse-Antwort ist nicht rechtzeitig eingetroffen.")
            return
        }
        val root = museRoot()
        if (root == null || root.packageName?.toString() != MUSE_PACKAGE) {
            root?.recycle()
            finishRemoteRequest(error = "Muse wurde geschlossen oder ist nicht mehr im Vordergrund.")
            return
        }
        val current = try { latestAnswer(root) } finally { root.recycle() }
        if (!current.isNullOrBlank() && current != baselineAnswer) {
            if (candidateAnswer == current) stableAnswerReads++ else {
                candidateAnswer = current
                stableAnswerReads = 1
            }
            if (stableAnswerReads >= 2) {
                finishRemoteRequest(answer = current.take(MAX_ANSWER_CHARS))
                return
            }
        }
        handler.postDelayed(::pollForAnswer, 1_000L)
    }

    private fun finishRemoteRequest(answer: String? = null, error: String? = null) {
        val requestId = activeRemoteRequestId ?: return
        activeRemoteRequestId = null
        if (answer != null) lastBridgeDraft = null
        baselineAnswer = null
        candidateAnswer = null
        stableAnswerReads = 0
        publishRemoteResult(requestId, answer, error)
    }

    private fun clearComposer(composer: AccessibilityNodeInfo) {
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "") }
        repeat(3) {
            composer.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (composer.refresh() && composer.text.isNullOrBlank()) {
                lastBridgeDraft = null
                return
            }
        }
    }

    private fun collectSendButtons(node: AccessibilityNodeInfo, depth: Int, out: MutableList<AccessibilityNodeInfo>) {
        if (depth > 32) return
        val id = node.viewIdResourceName
        if (node.isClickable && node.isEnabled && node.isVisibleToUser &&
            node.className?.toString() == "android.widget.Button" &&
            (id == "hatch-send-button" || id == "$MUSE_PACKAGE:id/hatch-send-button")) {
            out += AccessibilityNodeInfo.obtain(node)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectSendButtons(child, depth + 1, out)
            child.recycle()
        }
    }

    private fun latestAnswer(root: AccessibilityNodeInfo): String? {
        val answer = findLatestAnswer(root, 0) ?: return null
        return try { visibleText(answer).take(MAX_ANSWER_CHARS).takeIf(String::isNotBlank) } finally { answer.recycle() }
    }

    private fun findLatestAnswer(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 20) return null
        if (node.viewIdResourceName?.substringAfterLast('/') == "hatch-message-assistant-latest")
            return AccessibilityNodeInfo.obtain(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findLatestAnswer(child, depth + 1)
            child.recycle()
            if (found != null) return found
        }
        return null
    }

    private fun findNodeByViewId(node: AccessibilityNodeInfo, id: String, depth: Int): AccessibilityNodeInfo? {
        if (depth > 20) return null
        if (node.viewIdResourceName?.substringAfterLast('/') == id) return AccessibilityNodeInfo.obtain(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByViewId(child, id, depth + 1)
            child.recycle()
            if (found != null) return found
        }
        return null
    }

    private fun visibleText(node: AccessibilityNodeInfo): String {
        val out = StringBuilder()
        fun visit(current: AccessibilityNodeInfo, depth: Int) {
            if (depth > 12 || out.length >= MAX_ANSWER_CHARS) return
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
