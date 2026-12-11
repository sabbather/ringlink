package io.github.ringlink.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Obciążenie ma być liczbą względną wobec własnej normy, liczona tylko z dobrego spoczynku —
 * wcześniej „stres" sumował HRV i tętno w arbitralnej skali 0–100, na bazie 12 h, bez filtra
 * pewności i ruchu.
 */
class AutonomicLoadTest {

    private fun e(
        at: Long = 0,
        hr: Int? = 60,
        rmssd: Int? = 40,
        confidence: Int = 10,
        motion: Int = 95,
    ) = LoadEpoch(at = at, heartRate = hr, rmssd = rmssd, confidence = confidence, motion = motion)

    @Test fun `stillness comes from the data, not a firmware constant`() {
        val epochs = List(10) { e(motion = 95) } + listOf(e(motion = 900), e(motion = 150))
        assertEquals(105, AutonomicLoad.stillMax(epochs))
        assertNull(AutonomicLoad.stillMax(emptyList()))
    }

    @Test fun `a norm needs enough trustworthy rest`() {
        assertNull(AutonomicLoad.baseline(List(AutonomicLoad.MIN_SAMPLES - 1) { e() }))
        assertNotNull(AutonomicLoad.baseline(List(AutonomicLoad.MIN_SAMPLES) { e() }))
    }

    @Test fun `the norm ignores doubtful readings and movement`() {
        val epochs = List(30) { e(rmssd = 40, confidence = 10, motion = 95) } +
            List(30) { e(rmssd = 5, confidence = 1, motion = 95) } +
            List(30) { e(rmssd = 200, confidence = 10, motion = 900) }
        val b = AutonomicLoad.baseline(epochs)!!
        assertEquals(40.0, b.hrvMedian, 0.0)
        assertEquals(30, b.samples)
        assertEquals(60.0, b.hrMedian!!, 0.0)
    }

    @Test fun `load is own median over the reading`() {
        val baseline = AutonomicLoad.baseline(List(30) { e(rmssd = 40) })!!
        val quiet = AutonomicLoad.samples(listOf(e(rmssd = 50)), baseline).single()
        val loaded = AutonomicLoad.samples(listOf(e(rmssd = 30)), baseline).single()
        assertEquals(0.8, quiet.load, 1e-9)
        assertEquals(40.0 / 30.0, loaded.load, 1e-9)
        assertTrue(loaded.load > 1.0)
    }

    @Test fun `heart rate is a separate ratio`() {
        val baseline = AutonomicLoad.baseline(List(30) { e(hr = 60, rmssd = 40) })!!
        val s = AutonomicLoad.samples(listOf(e(hr = 66, rmssd = 40)), baseline).single()
        assertEquals(1.1, s.hrRatio!!, 1e-9)
    }

    @Test fun `a missing pulse interval gives no score`() {
        val baseline = AutonomicLoad.baseline(List(30) { e(rmssd = 40) })!!
        val samples = AutonomicLoad.samples(listOf(e(rmssd = null), e(rmssd = 30, confidence = 0)), baseline)
        assertTrue(samples.isEmpty())
    }
}
