package io.github.ringlink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.github.ringlink.data.EpochEntity
import io.github.ringlink.data.Metric
import io.github.ringlink.data.MetricBucket
import io.github.ringlink.data.Metrics
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Zakładka jednej metryki — ta sama głębia co Kroki: podsumowanie, wykres, tabela godzin
 * lub dni, rozkład. Wszystko liczone z epok z synku (pełna historia), więc działa offline.
 */
@Composable
fun MetricScreen(
    rows: List<EpochEntity>,
    anchor: Long,
    metric: Metric,
    window: HistoryWindow,
    modifier: Modifier = Modifier,
) {
    val zone = remember { ZoneId.systemDefault() }
    val points = remember(rows, metric, anchor) {
        if (metric == Metric.STRESS) Metrics.stressPoints(rows, anchor) else Metrics.points(rows, metric, anchor)
    }
    val summary = remember(points) { Metrics.summary(points) }

    val hours = remember(points) { Metrics.hourly(points, zone, 24) }
    val days = remember(points, window) {
        Metrics.daily(points, zone, if (window == HistoryWindow.MONTH) 30 else 7)
    }
    val bars: List<MetricBucket> = if (window == HistoryWindow.DAY) hours else days
    val labelFmt = remember(window) {
        DateTimeFormatter.ofPattern(if (window == HistoryWindow.DAY) "HH:mm" else "dd.MM")
    }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {

        SectionCard("${metric.label} — podsumowanie") {
            if (summary == null) {
                Text("Brak danych w tym oknie. Dane pojawią się po synku z pierścienia.")
                return@SectionCard
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Stat("min", summary.min, metric.unit)
                Stat("mediana", summary.median, metric.unit)
                Stat("max", summary.max, metric.unit)
            }
            Text(
                "10–90 percentyl: ${summary.p10.toInt()}–${summary.p90.toInt()}${metric.unit} · " +
                    "pomiarów: ${summary.count}",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        SectionCard(
            if (window == HistoryWindow.DAY) "Ostatnie 24 h (mediana godzinowa)"
            else if (window == HistoryWindow.MONTH) "Ostatnie 30 dni (mediana dzienna)"
            else "Ostatnie 7 dni (mediana dzienna)",
        ) {
            if (bars.isEmpty()) {
                Text("Brak danych.")
                return@SectionCard
            }
            Sparkline(
                title = metric.label,
                points = bars.map {
                    Point(it.startMs / 1000, it.median, source = null)
                },
                unit = metric.unit,
                color = colorFor(metric),
                gapSeconds = if (window == HistoryWindow.DAY) 3 * 3600 else 36 * 3600,
            )
        }

        SectionCard("Tabela") {
            if (bars.isEmpty()) {
                Text("Brak danych.")
                return@SectionCard
            }
            bars.asReversed().take(if (window == HistoryWindow.DAY) 24 else 30).forEach { b ->
                val label = when (window) {
                    HistoryWindow.DAY -> Instant.ofEpochMilli(b.startMs).atZone(zone)
                        .toLocalTime().format(labelFmt)
                    else -> Instant.ofEpochMilli(b.startMs).atZone(zone).toLocalDate().format(labelFmt)
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(label, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "${b.median.toInt()}${metric.unit}  " +
                            "(${b.min.toInt()}–${b.max.toInt()}, ${b.count}x)",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        if (window == HistoryWindow.MONTH && summary != null) {
            SectionCard("Rozkład wartości") {
                val width = if (metric == Metric.SPO2) 2f else if (metric == Metric.HRV) 10f else 5f
                val hist = Metrics.histogram(points, width)
                if (hist.isEmpty()) {
                    Text("Brak danych.")
                    return@SectionCard
                }
                val maxCount = hist.maxOf { it.count }
                hist.forEach { b ->
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "${b.startMs}–${b.startMs + width.toLong()}${metric.unit}",
                            Modifier.fillMaxWidth(0.45f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            "█".repeat(((b.count.toFloat() / maxCount) * 18).toInt().coerceAtLeast(1)) +
                                " ${b.count}",
                            style = MaterialTheme.typography.bodySmall,
                            color = colorFor(metric),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Stat(label: String, value: Float, unit: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall)
        Text("${value.toInt()}$unit", style = MaterialTheme.typography.titleMedium)
    }
}

private fun colorFor(metric: Metric): Color = when (metric) {
    Metric.HR -> ChartColors.heartRate
    Metric.HRV -> ChartColors.hrv
    Metric.SPO2 -> ChartColors.spo2
    Metric.RR -> ChartColors.respiratory
    Metric.STRESS -> Color(0xFFAD1457)
    Metric.MOTION -> Color(0xFF546E7A)
}
