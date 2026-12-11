package io.github.ringlink.ui

import io.github.ringlink.data.WearState
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Wiersz listy pierścieni nie może twierdzić „zdjęty", gdy nic tego nie potwierdza. Tak było na
 * telefonie: pierścień na chłodnym, nieruchomym palcu czyta się jak leżący na biurku, a wiersz
 * pokazywał „34% · zdjęty · 28,0 °C" obok „Połączono".
 */
class RingWhereTextTest {

    private val words = RingWhereText.Words(
        noConnection = "no connection",
        charging = "charging",
        connected = "connected",
        worn = "on finger",
        offFinger = "off finger",
    )

    @Test fun `without evidence the row only says connected`() {
        assertEquals(
            "connected",
            RingWhereText.of(connected = true, onCharger = false, wear = WearState.UNKNOWN, words = words),
        )
    }

    @Test fun `the same words in Polish do not claim the ring was taken off`() {
        val pl = words.copy(noConnection = "brak połączenia", connected = "połączony", offFinger = "zdjęty")
        assertEquals(
            "połączony",
            RingWhereText.of(connected = true, onCharger = false, wear = WearState.UNKNOWN, words = pl),
        )
    }

    @Test fun `evidence decides between on and off the finger`() {
        assertEquals("on finger", RingWhereText.of(true, false, WearState.WORN, words))
        assertEquals("off finger", RingWhereText.of(true, false, WearState.OFF, words))
    }

    @Test fun `no link and the charger outrank wear`() {
        assertEquals("no connection", RingWhereText.of(false, false, WearState.WORN, words))
        assertEquals("charging", RingWhereText.of(true, true, WearState.OFF, words))
    }
}
