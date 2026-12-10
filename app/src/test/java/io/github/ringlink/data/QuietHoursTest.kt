package io.github.ringlink.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuietHoursTest {

    @Test
    fun windowCrossingMidnightCoversBothSides() {
        assertTrue(QuietHours.isQuiet(23, 22, 7))
        assertTrue(QuietHours.isQuiet(0, 22, 7))
        assertTrue(QuietHours.isQuiet(3, 22, 7))
    }

    @Test
    fun windowStartsAtFromAndEndsBeforeTo() {
        assertTrue(QuietHours.isQuiet(22, 22, 7))
        assertFalse(QuietHours.isQuiet(7, 22, 7))
        assertFalse(QuietHours.isQuiet(21, 22, 7))
        assertFalse(QuietHours.isQuiet(12, 22, 7))
    }

    @Test
    fun dayWindowBehavesTheSameWay() {
        assertTrue(QuietHours.isQuiet(13, 13, 15))
        assertTrue(QuietHours.isQuiet(14, 13, 15))
        assertFalse(QuietHours.isQuiet(15, 13, 15))
        assertFalse(QuietHours.isQuiet(3, 13, 15))
    }

    @Test
    fun emptyWindowIsNeverQuiet() {
        (0..23).forEach { assertFalse(QuietHours.isQuiet(it, 8, 8)) }
    }
}
