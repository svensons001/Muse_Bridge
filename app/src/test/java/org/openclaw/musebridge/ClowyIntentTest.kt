package org.openclaw.musebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClowyIntentTest {
    @Test
    fun forwardsNaturalRelayRequests() {
        assertEquals(
            "sag mal Clowy die soll das Backup prüfen",
            ClowyIntent.extractInstruction("sag mal Clowy die soll das Backup prüfen"),
        )
        assertEquals(
            "Sag Clowy bitte Bescheid, dass ich später komme",
            ClowyIntent.extractInstruction("Sag Clowy bitte Bescheid, dass ich später komme"),
        )
        assertEquals(
            "frag Clowy ob der Relay läuft",
            ClowyIntent.extractInstruction("frag Clowy ob der Relay läuft"),
        )
        assertEquals(
            "richte Clowy aus: Meeting um 15 Uhr",
            ClowyIntent.extractInstruction("richte Clowy aus: Meeting um 15 Uhr"),
        )
    }

    @Test
    fun ignoresCasualMentionsWithoutRelayVerb() {
        assertNull(ClowyIntent.extractInstruction("Wer ist Clowy?"))
        assertNull(ClowyIntent.extractInstruction("Clowy ist mein Assistent"))
        assertNull(ClowyIntent.extractInstruction("erzähl mir was über Clowy"))
    }

    @Test
    fun ignoresMessagesWithoutClowy() {
        assertNull(ClowyIntent.extractInstruction("sag mal Hallo"))
        assertNull(ClowyIntent.extractInstruction("mach ein Bild für Nachtstrom"))
    }

    @Test
    fun requiresWordBoundaries() {
        assertNull(ClowyIntent.extractInstruction("sag mal Clowysomething soll laufen"))
        assertNull(ClowyIntent.extractInstruction("versage Clowy nichts"))
    }

    @Test
    fun rejectsEmptyAndOversized() {
        assertNull(ClowyIntent.extractInstruction("   "))
        assertNull(ClowyIntent.extractInstruction("sag Clowy " + "x".repeat(8000)))
    }
}
