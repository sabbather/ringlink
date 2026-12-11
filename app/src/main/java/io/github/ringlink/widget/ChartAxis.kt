package io.github.ringlink.widget

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/**
 * Obliczenia osi wykresu — czysta logika bez Androida, do testów na JVM.
 */
object ChartAxis {

    /**
     * „Ładne" znaczniki osi Y: wielokrotności 1, 2, 2,5 albo 5 razy potęga dziesięciu, najwyżej
     * [maxTicks]. Dzięki temu oś pokazuje 40 · 60 · 80 · 100 zamiast skrajnych 39 i 97.
     */
    fun niceTicks(min: Float, max: Float, maxTicks: Int = 4): List<Float> {
        var lo = min
        var hi = max
        if (hi - lo < 1f) { hi += 0.5f; lo -= 0.5f }
        // Pierwszy krok, dla którego znaczników nie jest za dużo. Próbowane po kolei, bo samo
        // podwojenie kroku (20 → 40) zostawiłoby pusty pas u góry: 0 · 40 · 80 · 120 zamiast 0 · 30 · 60 · 90.
        val base = niceStep((hi - lo) / (maxTicks - 1).coerceAtLeast(1))
        val step = listOf(base, base * 1.5f, base * 2f, base * 2.5f, base * 4f, base * 5f, base * 10f)
            .first { ticks(lo, hi, it).size <= maxTicks }
        return ticks(lo, hi, step)
    }

    private fun ticks(lo: Float, hi: Float, step: Float): List<Float> {
        val first = floor(lo / step) * step
        val last = ceil(hi / step) * step
        val out = ArrayList<Float>()
        var v = first
        while (v <= last + step / 1_000f) {
            out += v
            v += step
        }
        return out
    }

    private fun niceStep(raw: Float): Float {
        val magnitude = 10f.pow(floor(log10(raw.coerceAtLeast(0.001f))))
        val fraction = raw / magnitude
        val nice = when {
            fraction <= 1f -> 1f
            fraction <= 2f -> 2f
            fraction <= 2.5f -> 2.5f
            fraction <= 5f -> 5f
            else -> 10f
        }
        return nice * magnitude
    }

    /**
     * Początki pełnych godzin (unix ms) w przedziale [from, to], liczone w strefie o przesunięciu
     * [offsetMs]. To na nich stoją pionowe linie i podpisy godzin.
     */
    fun hourStarts(from: Long, to: Long, offsetMs: Int): List<Long> {
        val hour = 3_600_000L
        val first = ceil((from - offsetMs).toDouble() / hour).toLong() * hour + offsetMs
        val out = ArrayList<Long>()
        var t = first
        while (t <= to) {
            out += t
            t += hour
        }
        return out
    }

    /**
     * Która godzina dostaje podpis: co [every]-sza, żeby podpisy się nie stykały.
     * `hourPx` to odległość między liniami godzin w pikselach.
     */
    fun labelEvery(hours: Int, hourPx: Float): Int {
        var every = 1
        while (hours / every > 1 && hourPx * every < MIN_HOUR_LABEL_PX) every += 1
        return every
    }

    /** Podpis godziny wymaga tyle miejsca, żeby dwie cyfry nie dotykały sąsiednich. */
    const val MIN_HOUR_LABEL_PX = 44f

    /**
     * Dzieli posortowane czasy [times] na odcinki gęstych danych: nowy odcinek zaczyna się, gdy
     * przerwa od poprzedniego punktu przekracza [denseMs]. Zwraca zakresy indeksów.
     */
    fun denseRuns(times: List<Long>, denseMs: Long): List<IntRange> {
        if (times.isEmpty()) return emptyList()
        val out = ArrayList<IntRange>()
        var start = 0
        for (i in 1 until times.size) {
            if (times[i] - times[i - 1] > denseMs) {
                out += start until i
                start = i
            }
        }
        out += start until times.size
        return out
    }

    /**
     * Czy lukę o długości [gapMs] wolno przerysować linią przerywaną: musi być większa niż odstęp
     * gęstych danych (czyli naprawdę luką), ale nie większa niż [bridgeMs] — dłuższej nie zmyślamy.
     */
    fun bridgeWanted(gapMs: Long, denseMs: Long, bridgeMs: Long): Boolean =
        gapMs > denseMs && gapMs <= bridgeMs

    /**
     * Odcinki bez danych w oknie [from, to]: przed pierwszym punktem, między punktami odległymi
     * bardziej niż [gapMs] i po ostatnim. Służą do delikatnego tła „brak danych” — nie do
     * wymyślania przebiegu między pomiarami.
     */
    fun missingSpans(from: Long, to: Long, times: List<Long>, gapMs: Long): List<LongArray> {
        if (to <= from) return emptyList()
        val inside = times.filter { it in from..to }.sorted()
        if (inside.isEmpty()) return listOf(longArrayOf(from, to))
        val out = ArrayList<LongArray>()
        var cursor = from
        for (t in inside) {
            if (t - cursor > gapMs) out += longArrayOf(cursor, t)
            cursor = maxOf(cursor, t)
        }
        if (to - cursor > gapMs) out += longArrayOf(cursor, to)
        return out
    }

    /**
     * Noce scalone w rozłączne przedziagi i przycięte do okna wykresu. Nakładające się prostokąty
     * rysowane osobno dawałyby jaśniejsze i ciemniejsze pasy tam, gdzie się przecinały.
     */
    fun clipNights(nights: List<ComboChart.Night>, from: Long, to: Long): List<LongArray> {
        val spans = nights.map { maxOf(it.from, from) to minOf(it.to, to) }
            .filter { (a, b) -> b > a }
            .sortedBy { it.first }
        val out = ArrayList<LongArray>()
        for ((a, b) in spans) {
            val last = out.lastOrNull()
            if (last != null && a <= last[1]) last[1] = maxOf(last[1], b) else out += longArrayOf(a, b)
        }
        return out
    }
}
