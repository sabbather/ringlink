package io.github.ringlink.widget

/**
 * Wskaźnik stresu — **proxy z HRV i tętna**, nie pomiar producenta.
 *
 * Pierścień nie nadaje „stresu": apka producenta liczy go ze swoich modeli na tych samych
 * sygnałach (HR, HRV), które mamy. Tu jest jawna, prosta heurystyka: stres rośnie, gdy HRV
 * spada poniżej własnej mediany i tętno rośnie powyżej niej. Skala 0–100 (0 = spokój).
 *
 * Mediana liczona z okna (np. 12 h) — czyli porównujemy do siebie, nie do populacji.
 */
object Stress {

    fun score(hr: Int?, rmssd: Int?, hrMedian: Double, rmssdMedian: Double): Int? {
        if (rmssd == null || rmssdMedian <= 0.0) return null
        // +1 = HRV wyraźnie nad medianą (regeneracja), −1 = wyraźnie pod (obciążenie).
        val hrv = ((rmssd - rmssdMedian) / (rmssdMedian * 0.25)).coerceIn(-1.0, 1.0)
        val hrc = hr?.let { ((it - hrMedian) / (hrMedian * 0.12)).coerceIn(-1.0, 1.0) } ?: 0.0
        val value = 50.0 - 30.0 * hrv + 30.0 * hrc
        return value.coerceIn(0.0, 100.0).toInt()
    }

    fun median(values: List<Int>): Double {
        if (values.isEmpty()) return 0.0
        val s = values.sorted()
        return s[s.size / 2].toDouble()
    }
}
