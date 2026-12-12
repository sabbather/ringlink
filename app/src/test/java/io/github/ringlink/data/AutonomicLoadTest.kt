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

    private fun sample(at: Long, load: Double) = LoadSample(at, load, null, 40, 60)

    @Test fun `bars group by two hours and skip empty slots`() {
        val h = 3_600_000L
        val samples = listOf(
            sample(10 * 60_000L, 1.0),
            sample(70 * 60_000L, 0.6),
            sample(90 * 60_000L, 1.4),
            sample(2 * h + 10 * 60_000L, 0.8),
        )
        val buckets = AutonomicLoad.buckets(samples, from = 0L, bucketMs = 2 * h)
        assertEquals(2, buckets.size)
        assertEquals(1.0, buckets[0].load, 1e-9)
        assertEquals(3, buckets[0].samples)
        assertEquals(h, buckets[0].at)
        assertEquals(3 * h, buckets[1].at)
        // Brak koszyka między 02:00 a 04:00 nie jest zerem — po prostu go nie ma.
        assertEquals(2, AutonomicLoad.buckets(samples, 0L, 2 * h).size)
    }

    @Test fun `the day average ignores empty slots`() {
        val buckets = listOf(
            LoadBucket(at = 1, load = 1.2, samples = 3),
            LoadBucket(at = 2, load = 0.8, samples = 2),
        )
        assertEquals(1.0, AutonomicLoad.dayAverage(buckets)!!, 1e-9)
        assertNull(AutonomicLoad.dayAverage(emptyList()))
    }

    @Test fun `the week compares against the week before`() {
        val day = 86_400_000L
        val now = 100 * day
        val samples = listOf(
            sample(now - day, 1.2),
            sample(now - 2 * day, 1.0),
            sample(now - 3 * day, 0.8),
            sample(now - 8 * day, 0.8),
            sample(now - 9 * day, 0.6),
            sample(now - 10 * day, 0.4),
        )
        val week = AutonomicLoad.week(samples, now)!!
        assertEquals(1.0, week.median, 1e-9)
        assertEquals(0.6, week.previous!!, 1e-9)
        assertEquals(LoadTrend.UP, AutonomicLoad.trend(week.median, week.previous))
        assertNull(AutonomicLoad.week(emptyList(), now))
    }

    @Test fun `a small weekly move is not called a trend`() {
        assertEquals(LoadTrend.FLAT, AutonomicLoad.trend(1.02, 1.0))
        assertEquals(LoadTrend.DOWN, AutonomicLoad.trend(0.9, 1.0))
        assertNull(AutonomicLoad.trend(1.0, null))
        assertNull(AutonomicLoad.trend(1.0, 0.0))
    }

    @Test fun `days keep gaps as null and use explicit boundaries`() {
        val day = 86_400_000L
        val samples = listOf(
            sample(10_000, 1.2),
            sample(day + 20_000, 0.8),
            sample(day + 60_000, 1.0),
        )
        val spans = listOf(0L to day, day to 2 * day, 2 * day to 3 * day)
        val days = AutonomicLoad.days(samples, spans)
        assertEquals(3, days.size)
        assertEquals(1.2, days[0].median!!, 1e-9)
        assertEquals(1.0, days[1].median!!, 1e-9)
        assertNull(days[2].median)
    }
}
