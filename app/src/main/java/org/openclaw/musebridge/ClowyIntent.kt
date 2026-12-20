package org.openclaw.musebridge

/**
 * Detects when Sven asks Muse to relay something to Clowy, e.g.
 * "sag mal Clowy, die soll ...". Fail-closed: both the addressee and an
 * explicit relay verb must be present; casual mentions are not forwarded.
 * Pure Kotlin so it runs in JVM unit tests.
 */
object ClowyIntent {
    private val addressee = Regex("\\bclowy\\b", RegexOption.IGNORE_CASE)
    private val relayVerb = Regex(
        "\\b(sag|sage|sag mal|richte|ausrichten|bestell|frag|leite|weiterleiten|bescheid|weitersagen)\\b",
        RegexOption.IGNORE_CASE,
    )

    /** Returns the instruction text when it is addressed to Clowy with a relay intent, else null. */
    fun extractInstruction(userText: String): String? {
        val text = userText.trim()
        if (text.isEmpty() || text.length > 8000) return null
        if (!addressee.containsMatchIn(text)) return null
        if (!relayVerb.containsMatchIn(text)) return null
        return text
    }
}
