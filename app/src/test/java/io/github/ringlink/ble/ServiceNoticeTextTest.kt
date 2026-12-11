package io.github.ringlink.ble

import io.github.ringlink.data.WearState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ServiceNoticeTextTest {

    /** Angielskie wzorce napisów — te same, co w values/strings_widget.xml. */
    private val words = ServiceNoticeText.Words(
        noRings = "No ring configured", allConnected = "Rings connected", ringUnreachable = "Ring unreachable",
        unreachable = "%s unreachable", offline = "offline", charging = "charging", connected = "connected",
        worn = "worn", offFinger = "off finger", openApp = "Open RingLink to add a ring",
    )

    private val worn = ServiceNoticeText.Ring("RingConn Gen3-FC42", connected = true, battery = 38, onCharger = false, wear = WearState.WORN)

    @Test
    fun sameReadingsGiveTheSameText() {
        // Powiadomienie idzie do systemu tylko, gdy tekst się zmienia — dwa odczyty
        // z tą samą baterią muszą dawać ten sam tekst.
        assertEquals(ServiceNoticeText.of(listOf(worn), words), ServiceNoticeText.of(listOf(worn.copy()), words))
    }

    @Test
    fun wornRingIsDescribedByChargeAndPlace() {
        val (title, detail) = ServiceNoticeText.of(listOf(worn), words)
        assertEquals("Rings connected", title)
        assertEquals("FC42 38% worn", detail)
    }

    @Test
    fun batteryChangeChangesTheText() {
        val before = ServiceNoticeText.of(listOf(worn), words)
        val after = ServiceNoticeText.of(listOf(worn.copy(battery = 37)), words)
        assertNotEquals(before, after)
    }

    @Test
    fun disconnectedRingSaysOfflineAndChargingSaysCharging() {
        val offline = worn.copy(connected = false)
        assertEquals("Ring unreachable" to "FC42 38% offline", ServiceNoticeText.of(listOf(offline), words))
        assertEquals("FC42 38% charging", ServiceNoticeText.of(listOf(worn.copy(onCharger = true)), words).second)
    }

    @Test
    fun oneOfTwoRingsUnreachableNamesIt() {
        val other = worn.copy(name = "RingConn Gen2-CEF0", connected = false)
        assertEquals("CEF0 unreachable" to "FC42 38% worn · CEF0 38% offline", ServiceNoticeText.of(listOf(worn, other), words))
    }

    @Test
    fun noRingsSaysSo() {
        assertEquals("No ring configured" to "Open RingLink to add a ring", ServiceNoticeText.of(emptyList(), words))
    }

    @Test
    fun ringWithoutAReadingIsOnlyConnected() {
        // Bateria i stan ładowania nieznane: nic więcej nie jest twierdzone.
        val unknown = ServiceNoticeText.Ring("RingConn Gen3-FC42", connected = true, battery = null, onCharger = false, wear = WearState.UNKNOWN)
        assertEquals("FC42 connected", ServiceNoticeText.of(listOf(unknown), words).second)
    }

    @Test
    fun noWearEvidenceSaysConnectedRatherThanOffTheFinger() {
        // Po restarcie usługi, przed pierwszym pomiarem tętna, nie wiadomo, gdzie jest pierścień.
        // Wcześniej powiadomienie mówiło wtedy „zdjęty", choć pierścień był na palcu.
        val unsure = worn.copy(wear = WearState.UNKNOWN)
        assertEquals("FC42 38% connected", ServiceNoticeText.of(listOf(unsure), words).second)
        val off = worn.copy(wear = WearState.OFF)
        assertEquals("FC42 38% off finger", ServiceNoticeText.of(listOf(off), words).second)
    }

    @Test
    fun wordsDecideTheLanguage() {
        // Te same odczyty, inne słowa: logika nie zna żadnego języka.
        val polish = words.copy(allConnected = "Pierścienie połączone", worn = "na palcu")
        assertEquals("Pierścienie połączone" to "FC42 38% na palcu", ServiceNoticeText.of(listOf(worn), polish))
    }
}
