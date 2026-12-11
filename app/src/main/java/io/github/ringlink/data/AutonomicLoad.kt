package io.github.ringlink.data

/**
 * One epoch as the autonomic-load rules see it.
 *
 * [confidence] is the ring's own quality byte; in the collected data it runs 0–10. [motion] is the
 * epoch's motion sum, whose resting floor depends on firmware (5 on FR05.010/.012, 95 on .013), so
 * stillness is judged against the data rather than a constant.
 */
data class LoadEpoch(
    val at: Long,
    val heartRate: Int?,
    val rmssd: Int?,
    val confidence: Int,
    val motion: Int,
)

/** What the wearer's own rest looks like over the baseline window. */
data class LoadBaseline(
    val hrvMedian: Double,
    val hrMedian: Double?,
    val samples: Int,
)

/** One scored epoch: [load] at 1.0 is the wearer's own norm, higher means a lower HRV. */
data class LoadSample(
    val at: Long,
    val load: Double,
    val hrRatio: Double?,
    val rmssd: Int,
    val hr: Int?,
)

/**
 * Obciążenie autonomiczne — HRV w spoczynku względem własnej normy.
 *
 * To **proxy, nie pomiar stresu**: pierścień nie ma czujnika kortyzolu ani elektrodermalnego, a
 * „stres” w aplikacjach producentów to zwykle funkcja HRV i tętna. Tutaj jest jawnie:
 *
 *  - baza to mediana RMSSD z **14 dni** spoczynku kończących się 12 h temu, więc bieżąca noc nie
 *    jest porównywana sama ze sobą,
 *  - liczą się tylko epoki spoczynkowe o dobrej pewności (`confidence >= 3`) i przy dnie ruchu,
 *  - wynik to **iloraz** `mediana RMSSD / RMSSD`: 1,0 = norma, 1,3 = HRV o 23% niższa,
 *  - tętno jest pokazywane **osobno** jako drugi stosunek, nie dodawane do wyniku — suma dwóch
 *    sprzężonych sygnałów podwójnie liczyłaby to samo i tworzyła arbitralną skalę 0–100.
 *
 * Wartości są względne wobec samego siebie, więc nie da się ich porównywać między osobami.
 */
object AutonomicLoad {
    /** How many days the baseline spans. */
    const val BASELINE_DAYS = 14L

    /** The scored window kept out of its own baseline. */
    const val BASELINE_END_HOURS = 12L

    /** Below this many resting readings the median is not a norm yet; the indicator stays hidden. */
    const val MIN_SAMPLES = 30

    /** Below this the ring itself doubts the epoch; measured data runs 0–10. */
    const val MIN_CONFIDENCE = 3

    /** Stillness floor: the 10th percentile of motion plus a margin, as in sleep detection. */
    const val STILL_PERCENTILE = 10
    const val STILL_MARGIN = 10

    private const val MAX_RMSSD = 250

    /** A silence threshold derived from the data, so firmware with a different floor still works. */
    fun stillMax(epochs: List<LoadEpoch>): Int? {
        if (epochs.isEmpty()) return null
        val sorted = epochs.map { it.motion }.sorted()
        val floor = sorted[(sorted.size * STILL_PERCENTILE / 100).coerceAtMost(sorted.size - 1)]
        return floor + STILL_MARGIN
    }

    /** The wearer's own resting norm, or null when there is not enough trustworthy rest yet. */
    fun baseline(epochs: List<LoadEpoch>): LoadBaseline? {
        val still = stillMax(epochs) ?: return null
        val usable = epochs.filter { usable(it, still) }
        if (usable.size < MIN_SAMPLES) return null
        val hrv = median(usable.mapNotNull { it.rmssd?.toDouble() })
        if (hrv <= 0.0) return null
        val hrs = usable.mapNotNull { it.heartRate?.toDouble() }
        val hr = if (hrs.size >= MIN_SAMPLES) median(hrs) else null
        return LoadBaseline(hrvMedian = hrv, hrMedian = hr, samples = usable.size)
    }

    /** Score every resting epoch in the window against [baseline]. */
    fun samples(epochs: List<LoadEpoch>, baseline: LoadBaseline): List<LoadSample> {
        val still = stillMax(epochs) ?: return emptyList()
        return epochs.filter { usable(it, still) }.mapNotNull { e ->
            val rmssd = e.rmssd ?: return@mapNotNull null
            if (rmssd <= 0) return@mapNotNull null
            LoadSample(
                at = e.at,
                load = baseline.hrvMedian / rmssd,
                hrRatio = e.heartRate?.let { hr -> baseline.hrMedian?.takeIf { it > 0.0 }?.let { hr / it } },
                rmssd = rmssd,
                hr = e.heartRate,
            )
        }
    }

    /** Trustworthy, still, resting with a pulse interval — what both the norm and the score use. */
    fun usable(e: LoadEpoch, stillMax: Int): Boolean {
        val rmssd = e.rmssd ?: return false
        return rmssd in 1..MAX_RMSSD && e.confidence >= MIN_CONFIDENCE && e.motion <= stillMax
    }

    /** Upper median, so an even count needs no interpolation between two different readings. */
    fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        return values.sorted()[values.size / 2]
    }
}
