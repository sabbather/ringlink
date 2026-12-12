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

/** Median load of one time slot; [at] is the slot's centre, so a bar sits where it happened. */
data class LoadBucket(val at: Long, val load: Double, val samples: Int)

/** Median load of the last week, and of the week before it — for a trend arrow. */
data class LoadWeek(val median: Double, val previous: Double?)

/** One calendar day's median load; null when nothing was measured that day. */
data class LoadDay(val start: Long, val end: Long, val median: Double?)

enum class LoadTrend { UP, DOWN, FLAT }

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

    private const val MAX_RMSSD = 250

    /** A silence threshold derived from the data, so firmware with a different floor still works. */
    fun stillMax(epochs: List<LoadEpoch>): Int? = Stillness.max(epochs.map { it.motion })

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

    /**
     * Median load per slot from [from] on, aligned to [bucketMs]. A slot with no readings is
     * absent, never zero: the ring reports nothing on a table and that is not "low load".
     */
    fun buckets(samples: List<LoadSample>, from: Long, bucketMs: Long): List<LoadBucket> {
        if (samples.isEmpty() || bucketMs <= 0) return emptyList()
        return samples.asSequence()
            .filter { it.at >= from }
            .groupBy { (it.at - from) / bucketMs }
            .toSortedMap()
            .map { (slot, rows) ->
                LoadBucket(
                    at = from + slot * bucketMs + bucketMs / 2,
                    load = median(rows.map { it.load }),
                    samples = rows.size,
                )
            }
    }

    /** Mean of the slots that have data; empty slots are skipped rather than counted as zero. */
    fun dayAverage(buckets: List<LoadBucket>): Double? =
        buckets.takeIf { it.isNotEmpty() }?.map { it.load }?.average()

    /** Median of the last [days] days, plus the same for the days before, when there are any. */
    fun week(samples: List<LoadSample>, now: Long, days: Int = 7): LoadWeek? {
        val span = days * 86_400_000L
        val current = samples.filter { it.at in (now - span) until now }
        if (current.isEmpty()) return null
        val earlier = samples.filter { it.at in (now - 2 * span) until (now - span) }
        return LoadWeek(
            median = median(current.map { it.load }),
            previous = earlier.takeIf { it.isNotEmpty() }?.let { median(it.map { row -> row.load }) },
        )
    }

    /**
     * Median per calendar day, for the mini-bars on the tile. [spans] are explicit day bounds,
     * so daylight-saving days do not drift; a day without readings is null, not zero.
     */
    fun days(samples: List<LoadSample>, spans: List<Pair<Long, Long>>): List<LoadDay> =
        spans.map { (start, end) ->
            val rows = samples.filter { it.at in start until end }
            LoadDay(
                start = start,
                end = end,
                median = rows.takeIf { it.isNotEmpty() }?.let { median(it.map { row -> row.load }) },
            )
        }

    /** Five per cent is the noise band; smaller moves are not called a trend. */
    fun trend(current: Double, previous: Double?): LoadTrend? {
        if (previous == null || previous <= 0.0) return null
        val change = current / previous
        return when {
            change > 1.05 -> LoadTrend.UP
            change < 0.95 -> LoadTrend.DOWN
            else -> LoadTrend.FLAT
        }
    }

    /** Upper median, so an even count needs no interpolation between two different readings. */
    fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        return values.sorted()[values.size / 2]
    }
}
