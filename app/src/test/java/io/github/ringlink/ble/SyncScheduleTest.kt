package io.github.ringlink.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** Nocne odczyty historii: 03:00 i 06:00, ale nie tuż po zwykłym synccie. */
class SyncScheduleTest {

    private val warsaw = ZoneId.of("Europe/Warsaw")
    private val hour = 3_600_000L

    private fun at(day: Int, h: Int, minute: Int = 0): Long =
        LocalDateTime.of(2026, 12, day, h, minute).atZone(warsaw).toInstant().toEpochMilli()

    @Test
    fun `the first night read waits for the next three or six`() {
        assertEquals(5 * hour, delayToNextHour(at(10, 22), 3, warsaw))
        assertEquals(2 * hour, delayToNextHour(at(11, 4), 6, warsaw))
        assertEquals(20 * hour, delayToNextHour(at(11, 7), 3, warsaw))
    }

    @Test
    fun `a time that just passed waits a whole day`() {
        assertEquals(24 * hour, delayToNextHour(at(11, 3), 3, warsaw))
        assertEquals(24 * hour - 60_000L, delayToNextHour(at(11, 3, 1), 3, warsaw))
    }

    @Test
    fun `a night read right after a sync is skipped`() {
        assertFalse(nightSyncNeeded(at(11, 3), at(11, 3) - 29 * 60_000L))
        assertTrue(nightSyncNeeded(at(11, 3), at(11, 3) - 31 * 60_000L))
    }
}
