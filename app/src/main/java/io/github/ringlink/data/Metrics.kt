package io.github.ringlink.data

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * Metryka, którą można pokazać na wykresach i w tabelach. Jej nazwa należy do ekranu
 * (ui/MetricScreen.nameRes), żeby była w języku telefonu; tu tylko jednostka.
 */
enum class Metric(val unit: String) {
    HR(" bpm"),
    HRV(" ms"),
    SPO2("%"),
    RR("/min"),
    MOTION(""),
    STRESS(""),
}

/** Jedna wartość metryki o danym czasie. */
data class MetricPoint(val t: Long, val v: Float)

/** Koszyk (godzina lub dzień): mediana + zakres, żeby szum nie przykrył trendu. */
data class MetricBucket(
    val startMs: Long,
    val median: Float,
    val min: Float,
    val max: Float,
    val count: Int,
)

/** Podsumowanie okna — to, co w apce producenta jest „statystyką". */
data class MetricSummary(
    val count: Int,
    val min: Float,
    val max: Float,
    val median: Float,
    val p10: Float,
    val p90: Float,
) {
    val span: Float get() = max - min
}

/**
 * Agregacje metryk z epok — czysta logika, bez Androida (testowalna na JVM).
 *
 * Epoki przychodzą z synku (pełna historia), więc te same dane obsługują 24 h, 7 dni
 * i 30 dni — tak jak zakładka kroków.
 */
object Metrics {

    fun valueOf(e: EpochEntity, metric: Metric): Float? = when (metric) {
        Metric.HR -> e.heartRate?.toFloat()
        Metric.HRV -> e.hrvRmssd?.toFloat()
        Metric.SPO2 -> e.spo2?.toFloat()
        Metric.RR -> e.respiratoryRate?.toFloat()
        Metric.MOTION -> e.motionSum.toFloat()
        Metric.STRESS -> null // liczony osobno: potrzebuje median całego okna
    }

    fun points(
        epochs: List<EpochEntity>,
        metric: Metric,
        anchor: Long,
    ): List<MetricPoint> = epochs.mapNotNull { e ->
        valueOf(e, metric)?.let { MetricPoint((e.counter + anchor) * 1000L, it) }
    }.sortedBy { it.t }

    /** Stres: potrzebuje median własnego okna, więc liczymy po zebraniu epok. */
    fun stressPoints(epochs: List<EpochEntity>, anchor: Long): List<MetricPoint> {
        val hrs = epochs.mapNotNull { it.heartRate }
        val hrv = epochs.mapNotNull { it.hrvRmssd }
        if (hrs.isEmpty() || hrv.isEmpty()) return emptyList()
        val hrMed = median(hrs.map { it.toFloat() })
        val hrvMed = median(hrv.map { it.toFloat() })
        return epochs.mapNotNull { e ->
            val score = stressScore(e.heartRate, e.hrvRmssd, hrMed, hrvMed) ?: return@mapNotNull null
            MetricPoint((e.counter + anchor) * 1000L, score.toFloat())
        }.sortedBy { it.t }
    }

    /**
     * Wskaźnik stresu 0–100 (proxy z HRV i tętna, nie pomiar producenta).
     * HRV poniżej własnej mediany i tętno powyżej ⇒ wyżej.
     */
    fun stressScore(hr: Int?, rmssd: Int?, hrMedian: Float, rmssdMedian: Float): Int? {
        if (rmssd == null || rmssdMedian <= 0f) return null
        val hrv = ((rmssd - rmssdMedian) / (rmssdMedian * 0.25f)).coerceIn(-1f, 1f)
        val hrc = hr?.let { ((it - hrMedian) / (hrMedian * 0.12f)).coerceIn(-1f, 1f) } ?: 0f
        return (50f - 30f * hrv + 30f * hrc).coerceIn(0f, 100f).roundToInt()
    }

    fun hourly(points: List<MetricPoint>, zone: ZoneId, hours: Int): List<MetricBucket> {
        val now = LocalDateTime.now(zone)
        return (hours - 1 downTo 0).mapNotNull { back ->
            val from = now.minusHours(back.toLong()).withMinute(0).withSecond(0).withNano(0)
            val startMs = from.atZone(zone).toInstant().toEpochMilli()
            val endMs = from.plusHours(1).atZone(zone).toInstant().toEpochMilli()
            bucket(points.filter { it.t in startMs until endMs }, startMs)
        }
    }

    fun daily(points: List<MetricPoint>, zone: ZoneId, days: Int): List<MetricBucket> {
        val today = LocalDate.now(zone)
        return (days - 1 downTo 0).mapNotNull { back ->
            val day = today.minusDays(back.toLong())
            val startMs = day.atStartOfDay(zone).toInstant().toEpochMilli()
            val endMs = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            bucket(points.filter { it.t in startMs until endMs }, startMs)
        }
    }

    fun summary(points: List<MetricPoint>): MetricSummary? {
        if (points.isEmpty()) return null
        val v = points.map { it.v }.sorted()
        fun at(p: Int) = v[((v.size - 1) * p / 100f).roundToInt().coerceIn(0, v.size - 1)]
        return MetricSummary(
            count = v.size,
            min = v.first(),
            max = v.last(),
            median = at(50),
            p10 = at(10),
            p90 = at(90),
        )
    }

    /** Rozkład do histogramu: wartości w koszykach o zadanej szerokości. */
    fun histogram(points: List<MetricPoint>, width: Float): List<MetricBucket> {
        if (points.isEmpty()) return emptyList()
        return points.groupBy { (it.v / width).toInt() }
            .toSortedMap()
            .map { (k, rows) ->
                val values = rows.map { it.v }.sorted()
                MetricBucket(
                    startMs = k * width.toLong(),
                    median = values[values.size / 2],
                    min = values.first(),
                    max = values.last(),
                    count = values.size,
                )
            }
    }

    fun median(values: List<Float>): Float {
        if (values.isEmpty()) return 0f
        val s = values.sorted()
        return s[s.size / 2]
    }

    private fun bucket(points: List<MetricPoint>, startMs: Long): MetricBucket? {
        if (points.isEmpty()) return null
        val v = points.map { it.v }.sorted()
        return MetricBucket(startMs, v[v.size / 2], v.first(), v.last(), v.size)
    }
}
