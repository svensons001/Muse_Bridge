package org.openclaw.musebridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * Translucent ask sheet opened from the home-screen pill. Sends one prompt through the
 * existing relay service (same accessibility path as remote requests) and shows the answer inline.
 */
class AskActivity : AppCompatActivity() {
    companion object {
        private const val ANSWER_TIMEOUT_MS = 120_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var timeout: Runnable? = null
    private var awaiting = false

    private val results = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != RelayBridgeService.ACTION_ASK_RESULT) return
            finishAwait(
                intent.getStringExtra(RelayBridgeService.EXTRA_ASK_ANSWER),
                intent.getStringExtra(RelayBridgeService.EXTRA_ASK_ERROR),
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.ask_activity)
        registerReceiver(results, IntentFilter(RelayBridgeService.ACTION_ASK_RESULT), Context.RECEIVER_NOT_EXPORTED)

        val input = findViewById<EditText>(R.id.askInput)
        input.requestFocus()
        handler.postDelayed({
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }, 150)
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submit()
                true
            } else {
                false
            }
        }
        findViewById<ImageButton>(R.id.askSend).setOnClickListener { submit() }
        findViewById<ImageButton>(R.id.askClose).setOnClickListener { finish() }
    }

    private fun submit() {
        if (awaiting) return
        val prompt = findViewById<EditText>(R.id.askInput).text.toString().trim()
        if (prompt.isEmpty()) {
            showMessage(getString(R.string.ask_empty))
            return
        }
        awaiting = true
        findViewById<ProgressBar>(R.id.askProgress).visibility = ProgressBar.VISIBLE
        findViewById<TextView>(R.id.askAnswer).visibility = TextView.GONE
        val intent = Intent(this, RelayBridgeService::class.java)
            .setAction(RelayBridgeService.ACTION_ASK)
            .putExtra(RelayBridgeService.EXTRA_ASK_PROMPT, prompt)
        ContextCompat.startForegroundService(this, intent)
        timeout = Runnable {
            finishAwait(null, getString(R.string.ask_timeout))
        }.also { handler.postDelayed(it, ANSWER_TIMEOUT_MS) }
    }

    private fun finishAwait(answer: String?, error: String?) {
        awaiting = false
        timeout?.let { handler.removeCallbacks(it) }
        timeout = null
        findViewById<ProgressBar>(R.id.askProgress).visibility = ProgressBar.GONE
        showMessage(answer?.takeIf { it.isNotBlank() } ?: error ?: getString(R.string.ask_no_answer))
    }

    private fun showMessage(text: String) {
        val view = findViewById<TextView>(R.id.askAnswer)
        view.text = text
        view.visibility = TextView.VISIBLE
    }

    override fun onDestroy() {
        timeout?.let { handler.removeCallbacks(it) }
        runCatching { unregisterReceiver(results) }
        super.onDestroy()
    }
}
