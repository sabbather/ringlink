package io.github.ringlink.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetThrottleTest {

    @Test
    fun firstDrawIsImmediate() {
        assertEquals(0L, WidgetThrottle.waitBeforeRedraw(null, 1_000))
    }

    @Test
    fun redrawsAreAtMostEveryFiveSeconds() {
        // Próbki live co ~2 s: druga czeka do pełnych 5 s od poprzedniego rysowania.
        assertEquals(3_000L, WidgetThrottle.waitBeforeRedraw(lastDrawnAt = 10_000, now = 12_000))
        assertEquals(1L, WidgetThrottle.waitBeforeRedraw(lastDrawnAt = 10_000, now = 14_999))
        assertEquals(0L, WidgetThrottle.waitBeforeRedraw(lastDrawnAt = 10_000, now = 15_000))
        assertEquals(0L, WidgetThrottle.waitBeforeRedraw(lastDrawnAt = 10_000, now = 60_000))
    }

    @Test
    fun screenOffCheckIsFarRarerThanALiveSample() {
        assertTrue(WidgetThrottle.SCREEN_OFF_RETRY_MS >= 5 * 60_000L)
    }
}
