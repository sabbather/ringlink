package io.github.ringlink.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.ringlink.R
import io.github.ringlink.data.EpochEntity
import io.github.ringlink.data.Spo2Rules
import io.github.ringlink.data.Stillness
import io.github.ringlink.data.Metric
import io.github.ringlink.data.MetricBucket
import io.github.ringlink.data.MetricPoint
import io.github.ringlink.data.Metrics
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Zakładka jednej metryki — ta sama głębia co Kroki: wybór okna, podsumowanie, wykres, tabela
 * godzin lub dni, rozkład. Wszystko liczone z epok z synku (pełna historia), więc działa offline.
 */
@Composable
fun MetricScreen(
    vm: MainViewModel,
    metric: Metric,
    modifier: Modifier = Modifier,
) {
    val rows by vm.visibleHistory.collectAsState()
    val window by vm.selectedWindow.collectAsState()
    val anchor = vm.epochAnchor()
    val zone = remember { ZoneId.systemDefault() }
    // Tętno: epoki + pomiary z auto-pomiaru (w bazie telefonu), bo epoki przychodzą dopiero
    // przy synchronizacji — bez nich wykres ma dziurę od ostatniego synca do teraz.
    val liveHr by vm.liveHr.collectAsState()
    // SpO₂: odrzucamy epoki o niskiej pewności i w ruchu, jak w widżecie — inaczej wykres
    // pokazuje dołki, których nie było (87% przy confidence 2 i ruchu 175 to artefakt).
    val spo2Rows = remember(rows) {
        if (rows.isEmpty()) rows else {
            val still = Stillness.max(rows.map { it.motionSum }) ?: return@remember rows
            rows.filter { Spo2Rules.usable(it.confidence, it.motionSum, still) }
        }
    }
    val points = remember(rows, spo2Rows, metric, anchor, liveHr) {
        val source = if (metric == Metric.SPO2) spo2Rows else rows
        val fromEpochs = Metrics.points(source, metric, anchor)
        if (metric != Metric.HR) fromEpochs
        else (fromEpochs + liveHr.map { MetricPoint(it.at, it.hr.toFloat()) }).sortedBy { it.t }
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

        // Okno (24 h, 7 dni, 30 dni) wybiera się tu, a nie dopiero na zakładce Historia.
        WindowChips(vm)

        SectionCard(stringResource(R.string.metric_summary_title, stringResource(metric.nameRes()))) {
            if (summary == null) {
                Text(stringResource(R.string.metric_no_data))
                return@SectionCard
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Stat(stringResource(R.string.metric_min), summary.min, metric.unit)
                Stat(stringResource(R.string.metric_median), summary.median, metric.unit)
                Stat(stringResource(R.string.metric_max), summary.max, metric.unit)
            }
            Text(
                stringResource(
                    R.string.metric_percentiles,
                    summary.p10.toInt().toString(), summary.p90.toInt().toString(), metric.unit,
                    summary.count.toString(),
                ),
                style = MaterialTheme.typography.bodySmall,
            )
        }

        SectionCard(
            stringResource(
                when (window) {
                    HistoryWindow.DAY -> R.string.metric_chart_day
                    HistoryWindow.MONTH -> R.string.metric_chart_month
                    else -> R.string.metric_chart_week
                },
            ),
        ) {
            if (bars.isEmpty()) {
                Text(stringResource(R.string.metric_no_data_short))
                return@SectionCard
            }
            Sparkline(
                title = stringResource(metric.nameRes()),
                points = bars.map {
                    Point(it.startMs / 1000, it.median, source = null)
                },
                unit = metric.unit,
                color = colorFor(metric),
                gapSeconds = if (window == HistoryWindow.DAY) 3 * 3600 else 36 * 3600,
            )
        }

        SectionCard(stringResource(R.string.metric_table)) {
            if (bars.isEmpty()) {
                Text(stringResource(R.string.metric_no_data_short))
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
                        "${b.median.toInt()}${metric.unit}  (${b.min.toInt()}–${b.max.toInt()}, ${b.count}×)",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        if (window == HistoryWindow.MONTH && summary != null) {
            SectionCard(stringResource(R.string.metric_distribution)) {
                val width = if (metric == Metric.SPO2) 2f else if (metric == Metric.HRV) 10f else 5f
                val hist = Metrics.histogram(points, width)
                if (hist.isEmpty()) {
                    Text(stringResource(R.string.metric_no_data_short))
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

/** Nazwa metryki w języku telefonu. */
@StringRes
internal fun Metric.nameRes(): Int = when (this) {
    Metric.HR -> R.string.metric_name_hr
    Metric.HRV -> R.string.metric_name_hrv
    Metric.SPO2 -> R.string.metric_name_spo2
    Metric.RR -> R.string.metric_name_rr
    Metric.MOTION -> R.string.metric_name_motion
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
    Metric.MOTION -> Color(0xFF546E7A)
}
