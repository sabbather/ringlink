package io.github.ringlink.protocol

import io.github.ringlink.health.SleepDetector
import io.github.ringlink.health.SleepPeriod
import io.github.ringlink.health.SleepInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Built from a real night measured on a Gen 3: still awake around 90 bpm with the hand moving, then
 * motion pinned at the hardware floor of 5 while the rate falls to ~75, then a spike to 106 bpm and
 * 276 motion on getting up.
 */
class SleepDetectorTest {

    private fun epochs(vararg spans: Triple<Int, Int, Int>): List<SleepInput> {
        var counter = 210_000_000L
        val out = ArrayList<SleepInput>()
        for ((count, hr, motion) in spans) {
            repeat(count) {
                out += SleepInput(counter, hr, motion)
                counter += 150
            }
        }
        return out
    }

    @Test fun `finds a night and excludes the restless evening around it`() {
        val night = epochs(
            Triple(40, 90, 60),    // evening: settled but moving
            Triple(110, 76, 5),    // asleep: still, rate down
            Triple(40, 100, 250),  // morning: up and about
        )
        val periods = SleepDetector.detect(night)
        assertEquals(1, periods.size)
        val hours = periods.first().seconds / 3600.0
        assertTrue("expected roughly the 4.6 h asleep stretch, got $hours h", hours in 4.0..5.0)
    }

    /** Sitting perfectly still with a normal heart rate is not sleep. */
    @Test fun `stillness alone is not enough`() {
        val sofa = epochs(
            Triple(60, 92, 5),
            Triple(60, 92, 5),
        )
        assertTrue(SleepDetector.detect(sofa).isEmpty())
    }

    /** A brief stirring should not split one night into two. */
    @Test fun `a short waking does not split the night`() {
        val night = epochs(
            Triple(40, 90, 60),
            Triple(60, 76, 5),
            Triple(4, 95, 120),    // ten minutes awake
            Triple(60, 76, 5),
            Triple(40, 100, 250),
        )
        assertEquals(1, SleepDetector.detect(night).size)
    }

    @Test fun `too little data yields nothing rather than a guess`() {
        assertTrue(SleepDetector.detect(epochs(Triple(5, 70, 5))).isEmpty())
    }

    /** Wieczorny odpoczynek i noc przedziela dłuższa przerwa — to dwie sesje, nie 11 godzin snu. */
    @Test fun `an evening rest is not glued to the night`() {
        val eveningAndNight = epochs(
            Triple(40, 90, 120),   // wieczór: rusza się
            Triple(53, 72, 5),     // odpoczynek na kanapie: bezruch, tętno w dół (2,2 h)
            Triple(17, 75, 160),   // przerwa: wstaje, rusza się (42 min)
            Triple(110, 55, 5),    // noc: bezruch, tętno wyraźnie niżej
            Triple(40, 100, 250),  // ranek
        )
        val periods = SleepDetector.detect(eveningAndNight)
        assertEquals(2, periods.size)
        // Noc liczona od ponownego zaśnięcia, bez wieczornego odpoczynku.
        val night = periods.last()
        val hours = night.seconds / 3600.0
        assertTrue("expected roughly 4.6 h of night, got $hours h", hours in 4.2..5.0)
    }
}

/**
 * Detection has to stay affordable at the longest window the UI offers.
 *
 * The first version recomputed the wearer's baseline for every reading by rescanning and re-sorting
 * a whole day's worth around it. That is quadratic: a month of data came to roughly 300 million
 * operations with a sort inside each, which froze the History screen. This pins the cost down.
 */
class SleepDetectorPerformanceTest {

    @Test fun `a month of readings is processed quickly`() {
        var counter = 210_000_000L
        val month = ArrayList<SleepInput>(30 * 24 * 24)
        repeat(30) { day ->
            repeat(24 * 24) { slot ->
                val night = slot < 6 * 24
                month += SleepInput(
                    counter = counter,
                    heartRate = if (night) 72 else 95,
                    motion = if (night) 5 else 120,
                )
                counter += 150
            }
        }
        assertEquals(30 * 24 * 24, month.size)

        val start = System.nanoTime()
        val nights = SleepDetector.detect(month)
        val millis = (System.nanoTime() - start) / 1_000_000

        assertTrue("expected a night per day, got ${nights.size}", nights.size >= 25)
        assertTrue("detection took ${millis}ms — it used to be quadratic", millis < 2_000)
    }

    // --- noc a drzemka -------------------------------------------------------------------------------

    /** Licznik 0 = północ dnia, w którym zaczynają się poniższe sesje. */
    private val midnight = LocalDateTime.of(2026, 12, 10, 0, 0).atZone(ZoneId.systemDefault()).toEpochSecond()

    private fun session(startHour: Int, startMinute: Int, minutes: Long): SleepPeriod {
        val start = (startHour * 60L + startMinute) * 60
        return SleepPeriod(start, start + minutes * 60)
    }

    @Test fun `an afternoon nap is not a night`() {
        assertFalse(SleepDetector.isNight(session(14, 0, 171), midnight))
    }

    @Test fun `a short evening doze is not a night`() {
        assertFalse(SleepDetector.isNight(session(19, 14, 171), midnight))
    }

    @Test fun `an evening rest that touches the night is still not a night`() {
        // 19:14–22:47 ma ponad 3 h, ale jej środek wypada przed 22:00.
        assertFalse(SleepDetector.isNight(session(19, 14, 213), midnight))
        // Późny wieczór z połową snu po północy to już noc.
        assertTrue(SleepDetector.isNight(session(20, 0, 240), midnight))
    }

    @Test fun `a night across midnight is a night`() {
        assertTrue(SleepDetector.isNight(session(23, 23, 476), midnight))
        assertTrue(SleepDetector.isNight(session(22, 45, 477), midnight))
    }

    @Test fun `a night that ends late in the morning is still a night`() {
        assertTrue(SleepDetector.isNight(session(5, 30, 240), midnight))
    }
}
