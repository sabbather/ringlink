package io.github.ringlink.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RingTileTextTest {

    private val now = 1_793_000_000_000L

    /** Polskie wzorce napisów — te same, co w values-pl/strings*.xml. */
    private val words = RingTileWords(
        noContact = "brak kontaktu · %s", noReading = "brak odczytu", charged = "naładowany",
        charging = "ładuje się", connected = "połączony", worn = "na palcu", offFinger = "zdjęty",
        chargingCase = "etui %s%%", casePlugged = " · podłączone", caseWas = "etui było %1\$s%% · %2\$s",
        hrWithAge = "%1\$d bpm · %2\$s",
        agoNow = "teraz", agoMinutes = "%s min temu", agoHours = "%s godz. temu", agoDays = "%s dni temu",
    )

    private fun tile(
        battery: Int? = 80,
        connected: Boolean = true,
        charging: Boolean = false,
        wearKnown: Boolean = true,
        worn: Boolean = false,
        seen: Long? = now - 30_000,
        docked: Boolean = false,
        case: Int? = null,
        plugged: Boolean = false,
        caseSeen: Long? = null,
    ) = RingTile("F749", battery, connected, charging, wearKnown, worn, seen, docked, case, plugged, caseSeen)

    @Test fun `a heard ring says what it is doing`() {
        assertEquals("na palcu", RingTileText.status(tile(worn = true), now, words))
        assertEquals("zdjęty", RingTileText.status(tile(), now, words))
        assertEquals("ładuje się", RingTileText.status(tile(charging = true, battery = 64), now, words))
        assertEquals("naładowany", RingTileText.status(tile(charging = true, battery = 100), now, words))
    }

    /** The words come from resources, so the same tile reads in another language without changes. */
    @Test fun `the same tile reads in the language of the given words`() {
        val english = words.copy(worn = "on finger", noContact = "no contact · %s", agoHours = "%s h ago")
        assertEquals("on finger", RingTileText.status(tile(worn = true), now, english))
        assertEquals(
            "no contact · 2 h ago",
            RingTileText.status(tile(connected = false, seen = now - 2 * 3_600_000), now, english),
        )
    }

    /** Freshly connected, nothing to judge by yet: no guessing "off finger". */
    @Test fun `without a reading this run, wear is not guessed`() {
        assertEquals("połączony", RingTileText.status(tile(wearKnown = false), now, words))
    }

    /** Old news is not shown as current: a silent ring says since when. */
    @Test fun `a ring not heard for a while says so`() {
        assertEquals("brak kontaktu · 2 godz. temu", RingTileText.status(tile(seen = now - 2 * 3_600_000, worn = true), now, words))
        assertEquals("brak kontaktu · teraz", RingTileText.status(tile(connected = false, seen = now - 10_000), now, words))
        assertEquals("brak odczytu", RingTileText.status(tile(seen = null), now, words))
    }

    @Test fun `the case is live only while its ring is heard sitting in it`() {
        assertEquals(
            "etui 64% · podłączone",
            RingTileText.case(tile(charging = true, docked = true, case = 64, plugged = true, caseSeen = now - 20_000), now, words),
        )
        assertEquals("etui było 64% · 3 godz. temu", RingTileText.case(tile(case = 64, caseSeen = now - 3 * 3_600_000), now, words))
        assertNull(RingTileText.case(tile(), now, words))
    }

    /** Just out of the case and on a finger: the case is now a memory, however recent. */
    @Test fun `a ring just taken out of its case shows the case as it was`() {
        assertEquals("etui było 64% · 3 min temu", RingTileText.case(tile(worn = true, case = 64, caseSeen = now - 3 * 60_000), now, words))
    }

    @Test fun `battery tone flags low and charging, and leaves old readings neutral`() {
        assertEquals(BatteryTone.LOW, RingTileText.tone(tile(battery = 12), 15, now))
        assertEquals(BatteryTone.CHARGING, RingTileText.tone(tile(battery = 12, charging = true), 15, now))
        assertEquals(BatteryTone.UNKNOWN, RingTileText.tone(tile(battery = 80, seen = now - 3_600_000), 15, now))
        assertEquals(BatteryTone.LOW, RingTileText.tone(tile(battery = 5, seen = now - 3_600_000), 15, now))
    }

    @Test fun `heart rate shows with its age, and stays hidden without one`() {
        assertEquals("62 bpm", RingTileText.hr(tile().copy(hr = 62, hrAt = null), now, words))
        assertEquals("62 bpm · 5 min temu", RingTileText.hr(tile().copy(hr = 62, hrAt = now - 5 * 60_000), now, words))
        assertNull(RingTileText.hr(tile(), now, words))
    }

    @Test fun `the newest heart rate wins, whatever its source`() {
        val live = 68 to now - 3 * 3_600_000
        val stored = 82 to now - 2 * 3_600_000
        val epoch = 76 to now - 5 * 60_000
        assertEquals(epoch, RingTileText.newestHr(listOf(live, stored, epoch)))
        assertEquals(stored, RingTileText.newestHr(listOf(live, stored, null)))
        assertEquals(live, RingTileText.newestHr(listOf(live, null, null)))
        assertNull(RingTileText.newestHr(listOf(null, null, null)))
    }

    /** Without HR in the signature, "7 min temu" froze while the number kept ageing. */
    @Test fun `the widget signature follows the heart rate value and its age`() {
        val base = tile().copy(hr = 73, hrAt = now)
        val older = base.copy(hrAt = now - 5 * 60_000)
        val different = base.copy(hr = 80)
        assertNotEquals(
            RingTileText.signature(base, 15, now, words),
            RingTileText.signature(older, 15, now, words),
        )
        assertNotEquals(
            RingTileText.signature(base, 15, now, words),
            RingTileText.signature(different, 15, now, words),
        )
        assertEquals(
            RingTileText.signature(base, 15, now, words),
            RingTileText.signature(base, 15, now, words),
        )
    }

    /** A heard ring turns silent by time alone; the widget must redraw at that moment. */
    @Test fun `the next change is when a heard ring goes quiet`() {
        val seen = now - 4 * 60_000
        assertEquals(seen + RingTileText.STALE_MS + 1_000, RingTileText.nextChange(listOf(tile(seen = seen)), now))
    }

    @Test fun `a silent ring is redrawn as its age moves on, but not every minute`() {
        val next = RingTileText.nextChange(listOf(tile(seen = now - 20 * 60_000)), now)!!
        assertEquals(now + RingTileText.AGO_STEP_MS, next)
        val hours = RingTileText.nextChange(listOf(tile(seen = now - (3 * 3_600_000 + 10 * 60_000))), now)!!
        assertEquals(now + 50 * 60_000, hours)
    }
}
