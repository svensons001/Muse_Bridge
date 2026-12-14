package org.openclaw.musebridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplayMarkersTest {
    @Test
    fun retainsOldRequestsUntilTheEntireValidityWindowHasPassed() {
        val values = mutableMapOf<String, Long>()
        assertTrue(ReplayMarkers.add(values, "original", 1_000))
        repeat(300) { assertTrue(ReplayMarkers.add(values, "request-$it", 1_001)) }
        assertFalse(ReplayMarkers.add(values, "original", 1_000 + ReplayMarkers.RETENTION_MS - 1))
        assertTrue(ReplayMarkers.add(values, "original", 1_000 + ReplayMarkers.RETENTION_MS))
    }

    @Test
    fun capacityDoesNotEvictLiveMarkers() {
        val values = mutableMapOf<String, Long>()
        repeat(4096) { assertTrue(ReplayMarkers.add(values, "request-$it", 1_000)) }
        assertThrows(IllegalStateException::class.java) { ReplayMarkers.add(values, "overflow", 1_000) }
        assertFalse(ReplayMarkers.add(values, "request-0", 1_000))
        assertTrue(ReplayMarkers.add(values, "overflow", 1_000 + ReplayMarkers.RETENTION_MS))
    }
}
