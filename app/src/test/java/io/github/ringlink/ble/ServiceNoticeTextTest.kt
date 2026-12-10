package io.github.ringlink.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ServiceNoticeTextTest {

    private val worn = ServiceNoticeText.Ring("RingConn Gen3-FC42", connected = true, battery = 38, onCharger = false, worn = true)

    @Test
    fun sameReadingsGiveTheSameText() {
        // Powiadomienie idzie do systemu tylko, gdy tekst się zmienia — dwa odczyty
        // z tą samą baterią muszą dawać ten sam tekst.
        assertEquals(ServiceNoticeText.of(listOf(worn)), ServiceNoticeText.of(listOf(worn.copy())))
    }

    @Test
    fun wornRingIsDescribedByChargeAndPlace() {
        val (title, detail) = ServiceNoticeText.of(listOf(worn))
        assertEquals("Rings connected", title)
        assertEquals("FC42 38% worn", detail)
    }

    @Test
    fun batteryChangeChangesTheText() {
        val before = ServiceNoticeText.of(listOf(worn))
        val after = ServiceNoticeText.of(listOf(worn.copy(battery = 37)))
        assertNotEquals(before, after)
    }

    @Test
    fun disconnectedRingSaysOfflineAndChargingSaysCharging() {
        val offline = worn.copy(connected = false)
        assertEquals("Ring unreachable" to "FC42 38% offline", ServiceNoticeText.of(listOf(offline)))
        assertEquals("FC42 38% charging", ServiceNoticeText.of(listOf(worn.copy(onCharger = true))).second)
    }

    @Test
    fun noRingsSaysSo() {
        assertEquals("No ring configured" to "Open RingLink to add a ring", ServiceNoticeText.of(emptyList()))
    }

    @Test
    fun ringWithoutAReadingIsOnlyConnected() {
        // Bateria i stan ładowania nieznane: nic więcej nie jest twierdzone.
        val unknown = ServiceNoticeText.Ring("RingConn Gen3-FC42", connected = true, battery = null, onCharger = false, worn = false)
        assertEquals("FC42 connected", ServiceNoticeText.of(listOf(unknown)).second)
    }
}
