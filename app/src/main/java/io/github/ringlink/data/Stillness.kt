package io.github.ringlink.data

/**
 * Dno ruchu: ile licznik epoki pokazuje wtedy, gdy ręka leży nieruchomo.
 *
 * Nie jest to zero i zależy od firmware — FR05.010/.012 raportują 1 na okno 30 s (suma 5),
 * FR05.013 raportuje 19 (suma 95). Dlatego próg bezruchu liczymy z danych: 10. percentyl
 * plus margines, zamiast wpisywać stałą, która na innym firmware gubi całą noc.
 */
object Stillness {
    const val PERCENTILE = 10
    const val MARGIN = 10

    fun max(motions: List<Int>): Int? {
        if (motions.isEmpty()) return null
        val sorted = motions.sorted()
        val floor = sorted[(sorted.size * PERCENTILE / 100).coerceAtMost(sorted.size - 1)]
        return floor + MARGIN
    }
}
