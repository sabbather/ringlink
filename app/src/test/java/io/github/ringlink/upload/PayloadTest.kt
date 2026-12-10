package io.github.ringlink.upload

import io.github.ringlink.data.DeviceStateEntity
import io.github.ringlink.data.EpochEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PayloadTest {

    @Test
    fun buildsEpochsWithCounterAndDerivedTs() {
        val epochs = listOf(
            EpochEntity(
                ringId = "AA:BB", counter = 1_577_809_000L, channel = 0,
                layout = "SLEEP_VITALS", heartRate = 60, hrvRmssd = 40,
                confidence = 3, respiratoryRate = 15.5, spo2 = 97, motionSum = 5,
            ),
        )
        val json = Payload.build("AA:BB", epochs, emptyList(), epochAnchor = 1_577_808_000L)
        assertEquals("AA:BB", json.getString("ring_id"))

        val e = json.getJSONArray("epochs").getJSONObject(0)
        assertEquals(1_577_809_000L, e.getLong("counter"))
        assertEquals((1_577_809_000L + 1_577_808_000L) * 1000L, e.getLong("ts"))
        assertEquals(0, e.getInt("channel"))
        assertEquals("SLEEP_VITALS", e.getString("layout"))
        assertEquals(60, e.getInt("hr"))
        assertEquals(40, e.getInt("rmssd"))
        assertEquals(3, e.getInt("confidence"))
        assertEquals(15.5, e.getDouble("respiratory_rate"), 0.0)
        assertEquals(97, e.getInt("spo2"))
        assertEquals(5, e.getInt("motion_sum"))
        assertFalse(e.has("raw"))
    }

    @Test
    fun omitsEmptySections() {
        val json = Payload.build("AA:BB", emptyList(), emptyList(), epochAnchor = 0L)
        assertEquals("AA:BB", json.getString("ring_id"))
        assertFalse(json.has("epochs"))
        assertFalse(json.has("descriptors"))
    }

    @Test
    fun buildsDescriptors() {
        val states = listOf(
            DeviceStateEntity(
                ringId = "AA:BB", recordedAt = 1_700_000_000_000L, batteryPercent = 80,
                steps = 100, skinTempA = 34.2, skinTempB = 34.5, batteryMillivolts = 3900,
                onCharger = false, state = 0, caseBattery = 90, caseCharging = true, rssi = -50,
            ),
        )
        val json = Payload.build("AA:BB", emptyList(), states, epochAnchor = 0L)
        val d = json.getJSONArray("descriptors").getJSONObject(0)
        assertEquals(1_700_000_000_000L, d.getLong("ts"))
        assertEquals(80, d.getInt("battery"))
        assertFalse(d.getBoolean("charging"))
        assertEquals(100, d.getInt("steps"))
        assertEquals(34.2, d.getDouble("skin_temp_1"), 0.0)
        assertEquals(3900, d.getInt("battery_mv"))
        assertEquals(90, d.getInt("case_charge"))
        assertTrue(d.getBoolean("case_plugged"))
        assertEquals(-50, d.getInt("rssi"))
    }

    @Test
    fun coffeeCarriesItsIdSoARetryIsNotANewCoffee() {
        val json = org.json.JSONObject(coffeeBody(ts = 1_700_000_000_000L, doseMg = 80, clientId = "kawa-1"))
        assertEquals(1_700_000_000_000L, json.getLong("ts"))
        assertEquals(80, json.getInt("dose_mg"))
        assertEquals("kawa-1", json.getString("client_id"))
    }

    @Test
    fun coffeeWithoutAnIdKeepsTheOldShape() {
        val json = org.json.JSONObject(coffeeBody(ts = 1L, doseMg = null, clientId = ""))
        assertEquals(1L, json.getLong("ts"))
        assertFalse(json.has("dose_mg"))
        assertFalse(json.has("client_id"))
    }
}
