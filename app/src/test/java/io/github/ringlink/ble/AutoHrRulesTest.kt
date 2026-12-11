package io.github.ringlink.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tło „Mierz w tle" ma działać na chłodnym palcu. Warunek temperatury 30 °C blokował każdy
 * pomiar, bo pierścień na palcu raportuje ~25 °C.
 */
class AutoHrRulesTest {

    @Test fun `a worn ring measures even when the finger is cool`() {
        assertTrue(AutoHrRules.eligible(connected = true, onCharger = false, worn = true))
    }

    @Test fun `a ring off the finger is skipped`() {
        assertFalse(AutoHrRules.eligible(connected = true, onCharger = false, worn = false))
    }

    @Test fun `a charging ring is skipped`() {
        assertFalse(AutoHrRules.eligible(connected = true, onCharger = true, worn = true))
    }

    @Test fun `a disconnected ring is skipped`() {
        assertFalse(AutoHrRules.eligible(connected = false, onCharger = false, worn = true))
    }
}
