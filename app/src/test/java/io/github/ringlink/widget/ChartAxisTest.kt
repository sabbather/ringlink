package io.github.ringlink.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class ChartAxisTest {

    private val warsaw = ZoneId.of("Europe/Warsaw")

    private fun at(hour: Int, minute: Int): Long =
        LocalDateTime.of(2026, 12, 10, hour, minute).atZone(warsaw).toInstant().toEpochMilli()

    private val hour = 3_600_000L
    private val warsawOffset = 3_600_000

    @Test
    fun `y ticks are round numbers that cover the data`() {
        // Dawniej skrajne odczyty: 39 i 97.
        assertEquals(listOf(40f, 60f, 80f, 100f), ChartAxis.niceTicks(44f, 93f, 4))
        assertEquals(listOf(85f, 90f, 95f, 100f), ChartAxis.niceTicks(86f, 98f, 4))
        assertEquals(listOf(20f, 40f, 60f, 80f, 100f), ChartAxis.niceTicks(29f, 82f, 5))
        assertEquals(listOf(0f, 25f, 50f, 75f, 100f), ChartAxis.niceTicks(0f, 88f, 5))
    }

    @Test
    fun `ticks never exceed the number that fits`() {
        for (max in 2..5) {
            val ticks = ChartAxis.niceTicks(0f, 100f, max)
            assertTrue("$max: $ticks", ticks.size <= max)
            assertTrue(ticks.first() <= 0f && ticks.last() >= 100f)
        }
    }

    @Test
    fun `a flat series still gets a scale around it`() {
        val ticks = ChartAxis.niceTicks(50f, 50f)
        assertTrue(ticks.first() < 50f && ticks.last() > 50f)
    }

    @Test
    fun `hour lines stand on full hours of the local clock`() {
        val from = at(19, 5)
        val hours = ChartAxis.hourStarts(from, from + 12 * hour, warsawOffset)
        // Okno 19:05–07:05: linie od 20:00 do 7:00, żadna na 19:05.
        assertEquals((0 until 12).map { k -> at(20, 0) + k * hour }, hours)
        assertTrue(hours.all { (it + warsawOffset) % hour == 0L })
    }

    @Test
    fun `hour labels thin out when the lines are close together`() {
        assertEquals(1, ChartAxis.labelEvery(12, 66f))
        assertEquals(2, ChartAxis.labelEvery(24, 30f))
        assertEquals(4, ChartAxis.labelEvery(72, 14f))
    }

    @Test
    fun `nights are merged and clipped to the window`() {
        // Wieczór 10 XII i następna noc (5:30 kończy się już 11 XII).
        val day = 24 * hour
        val nights = listOf(
            ComboChart.Night(at(20, 0), at(2, 0) + day),        // zaczyna się przed oknem
            ComboChart.Night(at(22, 0), at(6, 0) + day),        // zaczyna się przed oknem i nakłada się na pozostałe
            ComboChart.Night(at(5, 0) + day, at(7, 30) + day),  // nakłada się na poprzednią
        )
        val spans = ChartAxis.clipNights(nights, at(23, 0), at(8, 0) + day)
        // Jedna noc: 23:00–7:30, bez jaśniejszego pasa od nakładania się.
        assertEquals(1, spans.size)
        assertEquals(at(23, 0), spans[0][0])
        assertEquals(at(7, 30) + day, spans[0][1])
    }

    @Test
    fun `dense runs split only where the gap is wider than the threshold`() {
        val t = at(20, 0)
        val minute = 60_000L
        // 0, 15, 46, 61 min: przerwy 15 i 15 min zostają w odcinku, 31 min rozdziela.
        val times = listOf(t, t + 15 * minute, t + 46 * minute, t + 61 * minute)
        assertEquals(listOf(0..1, 2..3), ChartAxis.denseRuns(times, 30 * minute))
        // Dokładnie 30 min to jeszcze gęste dane, nie luka.
        assertEquals(listOf(0..1), ChartAxis.denseRuns(listOf(t, t + 30 * minute), 30 * minute))
        assertTrue(ChartAxis.denseRuns(emptyList(), 30 * minute).isEmpty())
    }

    @Test
    fun `missing spans cover leading, inner and trailing holes`() {
        val t = at(20, 0)
        val minute = 60_000L
        val times = listOf(t + 60 * minute, t + 90 * minute, t + 180 * minute)
        val spans = ChartAxis.missingSpans(t, t + 240 * minute, times, 30 * minute)
        assertEquals(listOf(t to t + 60 * minute, t + 90 * minute to t + 180 * minute, t + 180 * minute to t + 240 * minute), spans.map { it[0] to it[1] })
        // Dokładnie 30 min to jeszcze dane, nie luka.
        assertEquals(
            emptyList<LongArray>(),
            ChartAxis.missingSpans(t, t + 30 * minute, listOf(t, t + 30 * minute), 30 * minute),
        )
        // Bez punktów całe okno jest „brakiem danych”.
        assertEquals(listOf(t to t + 240 * minute), ChartAxis.missingSpans(t, t + 240 * minute, emptyList(), 30 * minute).map { it[0] to it[1] })
        assertTrue(ChartAxis.missingSpans(t, t, times, 30 * minute).isEmpty())
    }

    @Test
    fun `only short gaps get a dashed bridge`() {
        val dense = 30 * 60_000L
        val bridge = 3 * 3_600_000L
        // Godzina to za krótko na lukę, 2 h to luka do przerysowania, 3 h jeszcze wolno.
        assertFalse(ChartAxis.bridgeWanted(30 * 60_000L, dense, bridge))
        assertTrue(ChartAxis.bridgeWanted(2 * 3_600_000L, dense, bridge))
        assertTrue(ChartAxis.bridgeWanted(3 * 3_600_000L, dense, bridge))
        // Dłuższej przerwy nie zmyślamy linią.
        assertFalse(ChartAxis.bridgeWanted(3 * 3_600_000L + 1, dense, bridge))
    }
}
