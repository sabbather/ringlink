package io.github.ringlink.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import io.github.ringlink.R
import io.github.ringlink.data.Coverage
import io.github.ringlink.data.DeviceStateEntity
import io.github.ringlink.data.EpochEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HistoryScreen(vm: MainViewModel, modifier: Modifier = Modifier) {
    val rows by vm.visibleHistory.collectAsState()
    val rings by vm.ringsInWindow.collectAsState()
    val selectedRing by vm.selectedRing.collectAsState()
    val states by vm.deviceStates.collectAsState()
    val summary by vm.summary.collectAsState()
    // Pomiary tętna z auto-pomiaru dopełniają epoki tak samo jak na zakładce Tętno.
    val liveHr by vm.liveHr.collectAsState()

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {

        WindowChips(vm)

        if (rings.size > 1) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = selectedRing == null,
                    onClick = { vm.selectRing(null) },
                    label = { Text(stringResource(R.string.history_all_rings)) },
                )
                rings.forEach { ring ->
                    FilterChip(
                        selected = selectedRing == ring.address,
                        onClick = { vm.selectRing(ring.address) },
                        label = { Text(ring.shortName) },
                    )
                }
            }
        }

        SourcesCard(vm)

        if (rows.isEmpty()) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text(stringResource(R.string.history_no_data_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.history_no_data_note), style = MaterialTheme.typography.bodySmall)
                }
            }
            return@Column
        }

        summary?.let { s ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.history_summary), style = MaterialTheme.typography.titleMedium)
                    Text(pluralStringResource(R.plurals.history_records, s.samples, s.samples))
                    s.avgHeartRate?.let {
                        Text(stringResource(R.string.history_hr_line, it.toInt().toString(), (s.minHeartRate ?: 0).toString(), (s.maxHeartRate ?: 0).toString()))
                    }
                    s.avgHrv?.let { Text(stringResource(R.string.history_hrv_line, it.toInt().toString())) }
                    s.avgSpo2?.let {
                        Text(stringResource(R.string.history_spo2_line, it.toInt().toString(), (s.minSpo2 ?: 0).toString()))
                    }
                    s.avgRespiratoryRate?.let {
                        Text(stringResource(R.string.history_rr_line, "%.1f".format(it)))
                    }
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Sparkline(
                    title = stringResource(R.string.history_chart_hr),
                    points = rows.points(vm) { it.heartRate?.toFloat() } +
                        liveHr.map { Point(it.at / 1000, it.hr.toFloat(), source = it.ringId) },
                    unit = "bpm",
                    color = ChartColors.heartRate,
                )
                Sparkline(
                    title = stringResource(R.string.history_chart_spo2),
                    points = rows.points(vm) { it.spo2?.toFloat() },
                    unit = "%",
                    color = ChartColors.spo2,
                )
                Sparkline(
                    title = stringResource(R.string.history_chart_hrv),
                    points = rows.points(vm) { it.hrvRmssd?.toFloat() },
                    unit = "ms",
                    color = ChartColors.hrv,
                )
                Sparkline(
                    title = stringResource(R.string.history_chart_rr),
                    points = rows.points(vm) { it.respiratoryRate?.toFloat() },
                    unit = "/min",
                    color = ChartColors.respiratory,
                )
            }
        }

        NightsCard(vm)

        if (states.isNotEmpty()) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.history_skin_temp), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.history_skin_temp_note), style = MaterialTheme.typography.bodySmall)
                    DailyTemperature(states)
                    Text(stringResource(R.string.history_skin_temp_low), style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        Text(stringResource(R.string.history_traces_note), style = MaterialTheme.typography.bodySmall)
    }
}

/** Wybór okna (24 h, 7 dni, 30 dni) — wspólny dla zakładek Historia i metryk. */
@Composable
internal fun WindowChips(vm: MainViewModel) {
    val window by vm.selectedWindow.collectAsState()
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HistoryWindow.entries.forEach { w ->
            FilterChip(
                selected = w == window,
                onClick = { vm.selectWindow(w) },
                label = { Text(stringResource(w.nameRes)) },
            )
        }
    }
}

/**
 * Which ring recorded which stretch of the window.
 *
 * Both rings write records all the time, worn or not, so the honest answer is the one the pulse
 * gives: a ring is the source only where it measured one. Drawn on the window's own time axis, one
 * strip per ring, with the most recent stretches spelled out underneath.
 */
@Composable
private fun SourcesCard(vm: MainViewModel) {
    val spans by vm.coverage.collectAsState()
    if (spans.isEmpty()) return
    val ringIds = spans.map { it.ringId }.distinct().sorted()
    val colorOf = { id: String -> ChartColors.rings[ringIds.indexOf(id) % ChartColors.rings.size] }
    val (from, to) = vm.windowBounds()
    val totals = Coverage.totals(spans)
    val format = remember { SimpleDateFormat("EEE d MMM HH:mm", Locale.getDefault()) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.history_sources_title), style = MaterialTheme.typography.titleMedium)

            ringIds.forEach { id ->
                val ring = vm.ringOf(id)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(ring.shortName, Modifier.width(56.dp), style = MaterialTheme.typography.bodyMedium)
                    Canvas(
                        Modifier
                            .weight(1f)
                            .height(14.dp),
                    ) {
                        val span = (to - from).coerceAtLeast(1).toFloat()
                        drawRect(color = Color.Gray.copy(alpha = 0.15f), size = size)
                        spans.filter { it.ringId == id }.forEach { s ->
                            val start = vm.timeOf(s.startCounter).coerceIn(from, to)
                            val end = vm.timeOf(s.endCounter).coerceIn(from, to)
                            if (end <= start) return@forEach
                            val x0 = (start - from) / span * size.width
                            val x1 = (end - from) / span * size.width
                            drawRect(
                                color = colorOf(id),
                                topLeft = Offset(x0, 0f),
                                size = Size((x1 - x0).coerceAtLeast(1.5f), size.height),
                            )
                        }
                    }
                    Text(
                        stringResource(R.string.history_hours, ((totals[id] ?: 0L) / 3600).toString()),
                        Modifier.width(52.dp).padding(start = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            spans.sortedByDescending { it.startCounter }.take(RECENT_SPANS).forEach { s ->
                val ring = vm.ringOf(s.ringId)
                Text(
                    stringResource(
                        R.string.history_span_line,
                        format.format(Date(vm.timeOf(s.startCounter) * 1000)),
                        format.format(Date(vm.timeOf(s.endCounter) * 1000)),
                        ring.shortName,
                        "%.1f".format(s.seconds / 3600.0),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colorOf(s.ringId),
                )
            }

            Text(stringResource(R.string.history_source_note), style = MaterialTheme.typography.bodySmall)
        }
    }
}

private const val RECENT_SPANS = 6

/**
 * Detected nights, with the vitals measured during each.
 *
 * Labelled as an estimate throughout, because it is one: the ring reports no sleep of its own, so
 * these are inferred from stillness and a drop below the wearer's own awake heart rate.
 */
@Composable
private fun NightsCard(vm: MainViewModel) {
    val nights by vm.nights.collectAsState()
    val clock = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val day = remember { SimpleDateFormat("EEE d MMM", Locale.getDefault()) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.history_nights_title), style = MaterialTheme.typography.titleMedium)
            if (nights.isEmpty()) {
                Text(stringResource(R.string.history_nights_none), style = MaterialTheme.typography.bodySmall)
                return@Column
            }
            val average = nights.sumOf { it.hours } / nights.size
            Text(
                stringResource(
                    R.string.history_nights_avg,
                    "%.1f".format(average),
                    pluralStringResource(R.plurals.nights_count, nights.size, nights.size),
                ),
            )
            nights.forEach { night ->
                val start = Date(night.startUnix * 1000)
                val end = Date(night.endUnix * 1000)
                Column {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            "${day.format(start)}  ·  ${vm.ringOf(night.ringId).shortName}",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            stringResource(
                                R.string.history_night_hours,
                                "%.1f".format(night.hours), clock.format(start), clock.format(end),
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    val detail = listOfNotNull(
                        night.lowestHeartRate?.let { stringResource(R.string.history_night_low, it.toString()) },
                        night.averageHeartRate?.let { stringResource(R.string.history_night_avg, it.toString()) },
                        night.averageSpo2?.let { stringResource(R.string.history_night_spo2, it.toString()) },
                        night.averageHrv?.let { stringResource(R.string.history_night_hrv, it.toString()) },
                    ).joinToString(" · ")
                    if (detail.isNotEmpty()) {
                        Text(detail, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Text(stringResource(R.string.history_no_stages), style = MaterialTheme.typography.bodySmall)
        }
    }
}

/**
 * Per-day skin temperature: the range, and a median that a single off-finger reading cannot skew.
 *
 * A table rather than a chart because the underlying sampling is clustered, not continuous — this
 * is the honest shape of the data, and it is the shape you actually watch a temperature in.
 */
@Composable
private fun DailyTemperature(states: List<DeviceStateEntity>) {
    val worn = states.filter { it.skinTempA in 20.0..42.0 }
    if (worn.isEmpty()) {
        Text(stringResource(R.string.history_temp_none), style = MaterialTheme.typography.bodySmall)
        return
    }
    val format = remember { SimpleDateFormat("EEE d MMM", Locale.getDefault()) }
    worn.groupBy { format.format(Date(it.recordedAt)) }
        .entries
        .sortedByDescending { it.value.first().recordedAt }
        .forEach { (day, rows) ->
            val values = rows.map { it.skinTempA }.sorted()
            val median = values[values.size / 2]
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(day, style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(
                        R.string.history_temp_line,
                        "%.1f".format(values.first()), "%.1f".format(values.last()), "%.1f".format(median),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
}

/** Project stored rows onto a chart series, dropping epochs where the field was not measured. */
private inline fun List<EpochEntity>.points(
    vm: MainViewModel,
    select: (EpochEntity) -> Float?,
): List<Point> = mapNotNull { row ->
    select(row)?.let { Point(vm.timeOf(row.counter), it, source = row.ringId) }
}
