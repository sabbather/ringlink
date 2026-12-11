package io.github.ringlink.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tło „Mierz w tle" ma działać także wtedy, gdy etykieta założenia zgasła po kwadransie na
 * chłodnej dłoni. Udany pomiar sam potwierdza palec, więc etykieta nie może blokować próby.
 */
class AutoHrRulesTest {

    @Test fun `a connected ring off its charger may be measured`() {
        assertTrue(AutoHrRules.eligible(connected = true, onCharger = false))
    }

    @Test fun `a charging ring is skipped`() {
        assertFalse(AutoHrRules.eligible(connected = true, onCharger = true))
    }

    @Test fun `a disconnected ring is skipped`() {
        assertFalse(AutoHrRules.eligible(connected = false, onCharger = false))
    }

    @Test fun `the ring that looks worn is measured first`() {
        val candidates = listOf("A", "B")
        assertEquals("B", AutoHrRules.preferred(candidates) { it == "B" })
        assertEquals("A", AutoHrRules.preferred(candidates) { false })
        assertNull(AutoHrRules.preferred(emptyList<String>()) { true })
    }

    @Test fun `the first miss retries soon, repeated misses back off`() {
        assertEquals(60_000L, autoHrRetryDelayMs(1))
        assertEquals(5 * 60_000L, autoHrRetryDelayMs(2))
        assertEquals(5 * 60_000L, autoHrRetryDelayMs(5))
    }
}
