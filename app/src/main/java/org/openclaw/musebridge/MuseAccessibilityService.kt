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

/** Reads only Muse's latest-answer container; remote prompts require an explicit running bridge. */
class MuseAccessibilityService : AccessibilityService() {
    companion object {
        const val ACTION_READ_LATEST = "org.openclaw.musebridge.MUSE_READ_LATEST"
        const val ACTION_SUBMIT_PROMPT = "org.openclaw.musebridge.MUSE_SUBMIT_PROMPT"
        const val ACTION_RESULT = "org.openclaw.musebridge.MUSE_RESULT"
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
    private var activeRemoteRequestId: String? = null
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
        // Observe only package transitions; do not retain or forward event text.
        if (event?.packageName?.toString() != MUSE_PACKAGE) return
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
        val root = rootInActiveWindow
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
            publishRemoteResult(requestId, error = "Ungültige Muse-Anfrage.")
            return
        }
        if (activeRemoteRequestId != null) {
            publishRemoteResult(requestId, error = "Eine Muse-Anfrage läuft bereits.")
            return
        }
        val root = rootInActiveWindow
        if (root == null || root.packageName?.toString() != MUSE_PACKAGE) {
            root?.recycle()
            publishRemoteResult(requestId, error = "Muse muss im Vordergrund geöffnet sein.")
            return
        }

        var composer: AccessibilityNodeInfo? = null
        var sendButton: AccessibilityNodeInfo? = null
        var sendParent: AccessibilityNodeInfo? = null
        var stagedText = false
        try {
            val before = latestAnswer(root)
            composer = findNodeByViewId(root, "hatch-message-input", 0)
                ?: throw IllegalStateException("Muse-Eingabefeld ist nicht zugänglich.")
            if (!composer.text.isNullOrBlank()) throw IllegalStateException("Muse-Eingabe enthält bereits einen Entwurf.")
            val setText = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, prompt)
            }
            if (!composer.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setText)) {
                throw IllegalStateException("Muse-Eingabefeld konnte nicht gesetzt werden.")
            }
            stagedText = true
            sendParent = composer.parent ?: throw IllegalStateException("Muse-Senden-Schaltfläche nicht gefunden.")
            val candidates = mutableListOf<AccessibilityNodeInfo>()
            collectSendButtons(sendParent, 0, candidates)
            if (candidates.size != 1) {
                candidates.forEach { it.recycle() }
                clearComposer(composer)
                throw IllegalStateException("Muse-Senden-Schaltfläche nicht eindeutig erkennbar.")
            }
            sendButton = candidates.single()
            val clicked = sendButton.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (!clicked) {
                clearComposer(composer)
                throw IllegalStateException("Muse-Anfrage konnte nicht gesendet werden.")
            }

            baselineAnswer = before
            candidateAnswer = null
            stableAnswerReads = 0
            answerStartedAt = System.currentTimeMillis()
            activeRemoteRequestId = requestId
            handler.postDelayed(::pollForAnswer, 1_000L)
        } catch (error: Exception) {
            if (stagedText && activeRemoteRequestId == null) composer?.let(::clearComposer)
            publishRemoteResult(requestId, error = error.message ?: "Muse-Aktion fehlgeschlagen.")
        } finally {
            sendButton?.recycle()
            sendParent?.recycle()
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
        val root = rootInActiveWindow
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
        baselineAnswer = null
        candidateAnswer = null
        stableAnswerReads = 0
        publishRemoteResult(requestId, answer, error)
    }

    private fun clearComposer(composer: AccessibilityNodeInfo) {
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "") }
        composer.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun collectSendButtons(node: AccessibilityNodeInfo, depth: Int, out: MutableList<AccessibilityNodeInfo>) {
        if (depth > 8) return
        val label = (node.contentDescription?.toString() ?: node.text?.toString()).orEmpty().trim().lowercase()
        if (node.isClickable && node.isEnabled && label in sendLabels) {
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
