package io.github.ringlink.ble

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Po restarcie usługi ekran nie może już twierdzić, że trwa łączenie, gdy pierścień jest
 * połączony. Linia stanu jest wyliczana z faktycznego stanu łącza, a nie z jednorazowego napisu.
 */
class ConnectionStatusTextTest {

    private val words = ConnectionStatusText.Words(
        connected = "Połączono",
        noRing = "Brak połączenia z pierścieniem",
    )

    @Test fun `a connected ring is reported as connected`() {
        assertEquals(
            "Połączono",
            ConnectionStatusText.of(connected = true, hasRings = true, words = words),
        )
    }

    @Test fun `a ring that is down is reported as no connection`() {
        assertEquals(
            "Brak połączenia z pierścieniem",
            ConnectionStatusText.of(connected = false, hasRings = true, words = words),
        )
    }

    @Test fun `without any configured ring there is no connection either`() {
        assertEquals(
            "Brak połączenia z pierścieniem",
            ConnectionStatusText.of(connected = false, hasRings = false, words = words),
        )
    }
}
